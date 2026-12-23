package com.flippingutilities.osrscloud;

import com.flippingutilities.utilities.SlotState;
import com.flippingutilities.v2.sync.SyncV2Status;
import com.google.gson.Gson;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The plugin's osrs.cloud connection: the sign-in (device login, the stored session, the JWT), the thread every
 * osrs.cloud call runs on (sync v2 ticks there too), and the live slot push. Sync v2 runs over the 2.0
 * runtime and registers here ({@link #attachSync}), so the UI reads its status and asks for a sync through one object.
 *
 * <p>Network work runs on this session's own thread, never on the client thread, the EDT or RuneLite's shared executor.
 * Listeners ({@link #addStatusListener}) run on that thread or the caller's: the UI bounces them to the EDT.</p>
 */
@Slf4j
public class OsrsCloudSession
{
	static final String THREAD_NAME = "flipping-utilities-osrscloud";

	private final ScheduledExecutorService executor;
	@Getter
	private final SiteApi api;
	@Getter
	private final SiteAuth auth;
	private final Supplier<String> game;
	private final List<Runnable> statusListeners = new CopyOnWriteArrayList<>();
	private volatile SyncControl sync;

	/**
	 * @param game "osrs", "osrs-hc" or "rs3": the game of the loaded history (sent with the live slots)
	 */
	public OsrsCloudSession(OkHttpClient httpClient, Gson gson, Supplier<String> siteUrl, Supplier<String> game,
		SiteAuth.SessionStore store)
	{
		this.game = game;
		this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, THREAD_NAME);
			t.setDaemon(true);
			return t;
		});
		OkHttpClient client = httpClient.newBuilder()
			.connectTimeout(15, TimeUnit.SECONDS)
			.readTimeout(30, TimeUnit.SECONDS)
			.writeTimeout(30, TimeUnit.SECONDS)
			.build();
		this.api = new SiteApi(client, gson, siteUrl);
		this.auth = new SiteAuth(api, store, System::currentTimeMillis);
		auth.addListener(this::notifyStatus);
	}

	/**
	 * Stops the osrs.cloud thread (a device login in progress is cancelled). Sync v2 stops before, on the stop thread
	 * ({@code SyncV2Wiring.close}): its last push doesn't need this thread.
	 */
	public void shutdown()
	{
		auth.cancelDeviceLogin();
		executor.shutdown();
	}

	/**
	 * Runs a task on the osrs.cloud thread: every {@code periodMs}, or once when 0. Null when the thread is shut down.
	 */
	public ScheduledFuture<?> scheduleOnSyncThread(Runnable task, long periodMs)
	{
		try
		{
			return periodMs <= 0 ? executor.schedule(task, 0, TimeUnit.MILLISECONDS)
				: executor.scheduleWithFixedDelay(task, periodMs, periodMs, TimeUnit.MILLISECONDS);
		}
		catch (RuntimeException alreadyShutDown)
		{
			return null;
		}
	}

	// ------------------------------------------------------------------ sign-in

	/** Called when the sign-in changes (signed in, out, user name known) and when sync v2's status changes. */
	public void addStatusListener(Runnable listener)
	{
		statusListeners.add(listener);
	}

	public void removeStatusListener(Runnable listener)
	{
		statusListeners.remove(listener);
	}

	/** Tells the listeners something changed (the sign-in, or sync v2's status). Any thread. */
	public void notifyStatus()
	{
		for (Runnable l : statusListeners)
		{
			try
			{
				l.run();
			}
			catch (RuntimeException e)
			{
				log.warn("osrs.cloud status listener failed", e);
			}
		}
	}

	public boolean isLoggedIn()
	{
		return auth.isLoggedIn();
	}

	/** The site user's display name, or null when signed out or not known yet. */
	public String userName()
	{
		SiteSession s = auth.getSession();
		return s == null || !s.isLoggedIn() ? null : s.getUserName();
	}

	/** Why the last sign-out happened (an expired session...), or null. */
	public String lastLogoutReason()
	{
		return auth.getLastLogoutReason();
	}

	/**
	 * Starts the device login: {@code onCode} gets the code to show (on the osrs.cloud thread); the future completes once
	 * the user approved it on the site. Sync v2 then runs at its next tick.
	 */
	public CompletableFuture<Void> startDeviceLogin(Consumer<SiteApi.DeviceCode> onCode)
	{
		CompletableFuture<Void> login = auth.startDeviceLogin(executor, onCode);
		login.thenRun(this::syncNow);
		return login;
	}

	public void cancelDeviceLogin()
	{
		auth.cancelDeviceLogin();
	}

	/**
	 * Signs out, on the osrs.cloud thread: sync v2 first pushes what waits and releases its leases while the session is
	 * still valid ({@link SyncControl#signingOut}), so another PC takes over at once; then the session is dropped. The
	 * future completes when it is done (never exceptionally).
	 */
	public CompletableFuture<Void> logout()
	{
		CompletableFuture<Void> done = new CompletableFuture<>();
		Runnable task = () -> {
			try
			{
				SyncControl s = sync;
				if (s != null && auth.isLoggedIn())
				{
					try
					{
						s.signingOut();
					}
					catch (RuntimeException e)
					{
						log.debug("sync v2: the last push before signing out failed", e);
					}
				}
				auth.logout("Logged out");
			}
			finally
			{
				done.complete(null);
			}
		};
		try
		{
			executor.execute(task);
		}
		catch (RuntimeException alreadyShutDown)
		{
			auth.logout("Logged out");
			done.complete(null);
		}
		return done;
	}

	// ------------------------------------------------------------------ sync v2

	/** Sync v2 over the running 2.0 runtime registers here while it runs (a history switch replaces it). */
	public void attachSync(SyncControl control)
	{
		sync = control;
		notifyStatus();
	}

	/** Unregisters {@code control} if it is the one attached (a newer one may have replaced it). */
	public void detachSync(SyncControl control)
	{
		if (sync == control)
		{
			sync = null;
			notifyStatus();
		}
	}

	/** Sync v2's last status, or null when it doesn't run (2.0 not started, or stopping). Never blocks. */
	public SyncV2Status syncStatus()
	{
		SyncControl s = sync;
		return s == null ? null : s.status();
	}

	/** Sync at the next tick ("Sync now", a sign-in). Never blocks. */
	public void syncNow()
	{
		SyncControl s = sync;
		if (s != null)
		{
			s.syncNow();
		}
	}

	// ------------------------------------------------------------------ live slots

	/** Whether live slots can be sent now: signed in, on the game the site shows them for (it refuses any other). */
	public boolean takesSlots()
	{
		return auth.isLoggedIn() && "osrs".equals(game.get());
	}

	/**
	 * Whether trades sync is running for the account played here: its lease then tells the site that the game is open, and
	 * that it closed. False while it is off, starting or failing.
	 */
	public boolean syncsTrades()
	{
		SyncV2Status s = syncStatus();
		return s != null && (s.getState() == SyncV2Status.State.WRITER || s.getState() == SyncV2Status.State.FOLLOWER);
	}

	/**
	 * Sends the account's slots to the site. Blocking: called from the slot sender's own thread.
	 *
	 * @param playing whether the account is logged in to the game, or null to say nothing about it (trades sync does)
	 */
	public boolean pushSlots(String rsn, String accountId, List<SlotState> slots, Boolean playing)
	{
		if (!takesSlots() || accountId == null)
		{
			return false;
		}
		Map<String, Object> args = slotArgs(rsn, accountId, game.get(), slots);
		if (playing != null)
		{
			args.put("playing", playing);
		}
		try
		{
			auth.withJwt(jwt -> {
				api.pushSlots(jwt, args);
				return null;
			});
			return true;
		}
		catch (SiteApiException e)
		{
			// the status and the code only: the message may be the body the server answered
			log.debug("couldn't push slots to osrs.cloud: {} {}", e.getStatus(), e.getCode());
			return false;
		}
		catch (Exception e)
		{
			log.debug("couldn't push slots to osrs.cloud", e);
			return false;
		}
	}

	/**
	 * Body of {@code POST /api/sync/v1/slots}, without {@code playing}. Unknown optional values are omitted.
	 */
	public static Map<String, Object> slotArgs(String rsn, String accountId, String game, List<SlotState> slots)
	{
		List<Map<String, Object>> list = new ArrayList<>();
		for (SlotState slot : slots)
		{
			Map<String, Object> m = new HashMap<>();
			m.put("slotUuid", accountId + "-" + slot.getIndex());
			m.put("index", slot.getIndex());
			m.put("isBuyOffer", Boolean.TRUE.equals(slot.getIsBuyOffer()));
			if (slot.getItemId() != null && slot.getItemId() > 0)
			{
				m.put("itemId", slot.getItemId());
			}
			m.put("offerQty", slot.getOfferQty() == null ? 0 : slot.getOfferQty());
			m.put("offerPrice", slot.getOfferPrice() == null ? 0 : slot.getOfferPrice());
			m.put("filledQty", slot.getFilledQty() == null ? 0 : slot.getFilledQty());
			m.put("filledPrice", slot.getFilledPrice() == null ? 0 : slot.getFilledPrice());
			if (slot.getLastFilledTime() != null)
			{
				m.put("lastFilledTimestamp", slot.getLastFilledTime().getTime());
			}
			if (slot.getOfferCreationTime() != null)
			{
				m.put("offerCreationTime", slot.getOfferCreationTime().getTime());
			}
			m.put("state", slot.getState() == null ? "EMPTY" : slot.getState());
			list.add(m);
		}
		Map<String, Object> args = new HashMap<>();
		args.put("runescapeId", accountId);
		args.put("rsn", rsn);
		args.put("game", game);
		args.put("slots", list);
		return args;
	}
}
