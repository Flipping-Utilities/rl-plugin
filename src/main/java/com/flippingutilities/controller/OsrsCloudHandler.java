package com.flippingutilities.controller;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.sync.SiteApi;
import com.flippingutilities.sync.SiteApiException;
import com.flippingutilities.sync.SiteAuth;
import com.flippingutilities.sync.SiteSession;
import com.flippingutilities.utilities.SlotState;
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

/**
 * Connects the plugin to osrs.cloud: the device login and the Convex live slot push. Network work runs on this
 * handler's own thread (sync v2 ticks there too), never on the client thread, the EDT or RuneLite's shared executor.
 */
@Slf4j
public class OsrsCloudHandler
{
	private final FlippingPlugin plugin;
	private final ScheduledExecutorService executor;
	@Getter
	private final SiteApi api;
	@Getter
	private final SiteAuth auth;
	private final List<Runnable> statusListeners = new CopyOnWriteArrayList<>();

	OsrsCloudHandler(FlippingPlugin plugin, OkHttpClient httpClient, Gson gson, TradePersister rootPersister)
	{
		this.plugin = plugin;
		this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "flipping-utilities-osrscloud");
			t.setDaemon(true);
			return t;
		});
		OkHttpClient client = httpClient.newBuilder()
			.connectTimeout(15, TimeUnit.SECONDS)
			.readTimeout(30, TimeUnit.SECONDS)
			.writeTimeout(30, TimeUnit.SECONDS)
			.build();
		this.api = new SiteApi(client, gson, () -> com.flippingutilities.v2.settings.OsrsCloudHosts.site(plugin.getConfig().siteUrl()),
			() -> com.flippingutilities.v2.settings.OsrsCloudHosts.convex(plugin.getConfig().convexUrl()));
		this.auth = new SiteAuth(api, new SiteAuth.SessionStore()
		{
			@Override
			public SiteSession load()
			{
				return rootPersister.readSpecial(SiteSession.FILE_NAME, SiteSession.class);
			}

			@Override
			public void save(SiteSession session)
			{
				try
				{
					rootPersister.writeToFile(SiteSession.FILE_NAME, session);
				}
				catch (Exception e)
				{
					log.warn("couldn't save the osrs.cloud session", e);
				}
			}
		}, System::currentTimeMillis);
		auth.addListener(this::notifyStatus);
	}

	/** Stops the osrs.cloud thread (a device login in progress is cancelled). Sync v2 stops on its own, before. */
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

	public void addStatusListener(Runnable listener)
	{
		statusListeners.add(listener);
	}

	private void notifyStatus()
	{
		statusListeners.forEach(Runnable::run);
	}

	public boolean isLoggedIn()
	{
		return auth.isLoggedIn();
	}

	public CompletableFuture<Void> startDeviceLogin(Consumer<SiteApi.DeviceCode> onCode)
	{
		return auth.startDeviceLogin(executor, onCode);
	}

	public void cancelDeviceLogin()
	{
		auth.cancelDeviceLogin();
	}

	public void logout()
	{
		executor.execute(() -> auth.logout("Logged out"));
	}

	// ------------------------------------------------------------------ live slots

	/**
	 * Pushes the logged in account's slots to Convex ({@code slots:pushFromPlugin}). Blocking: called from the slot
	 * sender's own thread.
	 */
	public boolean pushSlots(String rsn, String accountId, List<SlotState> slots)
	{
		if (!auth.isLoggedIn() || accountId == null)
		{
			return false;
		}
		Map<String, Object> args = slotArgs(rsn, accountId, plugin.currentGame(), slots);
		try
		{
			auth.withJwt(jwt -> api.convexMutation(jwt, "slots:pushFromPlugin", args));
			return true;
		}
		catch (SiteApiException e)
		{
			log.debug("couldn't push slots to osrs.cloud: {}", e.getMessage());
			return false;
		}
		catch (Exception e)
		{
			log.debug("couldn't push slots to osrs.cloud", e);
			return false;
		}
	}

	/**
	 * Arguments of {@code slots:pushFromPlugin}. Unknown optional values are omitted (Convex optional fields
	 * reject null).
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
