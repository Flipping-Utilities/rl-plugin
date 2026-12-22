package com.flippingutilities.controller;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.flips.FlipAlgorithm;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.sync.SiteApi;
import com.flippingutilities.sync.SiteApiException;
import com.flippingutilities.sync.SiteAuth;
import com.flippingutilities.sync.SiteSession;
import com.flippingutilities.sync.SyncCursor;
import com.flippingutilities.sync.SyncEngine;
import com.flippingutilities.sync.SyncHost;
import com.flippingutilities.sync.SyncStatus;
import com.flippingutilities.utilities.SlotState;
import com.google.gson.Gson;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.game.ItemStats;
import okhttp3.OkHttpClient;

import javax.swing.SwingUtilities;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Connects the plugin to osrs.cloud: the device login, the trade sync (every 30 s while logged in, and at logout
 * and shutdown) and the Convex live slot push. Network work runs on this handler's own thread, never on the client
 * thread, the EDT or RuneLite's shared executor; history reads and writes are run on the client thread.
 */
@Slf4j
public class OsrsCloudHandler
{
	static final int SYNC_PERIOD_SECONDS = 30;
	private static final long DATA_THREAD_TIMEOUT_SECONDS = 20;

	private final FlippingPlugin plugin;
	private final ScheduledExecutorService executor;
	@Getter
	private final SiteApi api;
	@Getter
	private final SiteAuth auth;
	private final SyncEngine engine;
	private final TradePersister rootPersister;
	private final AtomicBoolean syncQueued = new AtomicBoolean();
	private final List<Runnable> statusListeners = new CopyOnWriteArrayList<>();
	private ScheduledFuture<?> periodicSync;
	/** Last flip algorithm adopted from the site, so the resulting config change isn't sent back. */
	private volatile String adoptedRemoteAlgorithm;

	OsrsCloudHandler(FlippingPlugin plugin, OkHttpClient httpClient, Gson gson, TradePersister rootPersister)
	{
		this.plugin = plugin;
		this.rootPersister = rootPersister;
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
		this.engine = new SyncEngine(auth, api, new PluginSyncHost(), System::currentTimeMillis);
		auth.addListener(this::notifyStatus);
	}

	public void start()
	{
		periodicSync = executor.scheduleWithFixedDelay(() -> {
			if (plugin.getCurrentlyLoggedInAccount() != null)
			{
				runSync(true);
			}
		}, 15, SYNC_PERIOD_SECONDS, TimeUnit.SECONDS);
	}

	/**
	 * Stops the periodic sync and runs a last one (in the background). The returned future completes when it is
	 * done, so client shutdown can wait for it.
	 */
	public Future<?> shutdown()
	{
		if (periodicSync != null)
		{
			periodicSync.cancel(false);
		}
		auth.cancelDeviceLogin();
		Future<?> last;
		try
		{
			last = executor.submit(() -> runSync(false));
		}
		catch (RuntimeException alreadyShutDown)
		{
			last = CompletableFuture.completedFuture(null);
		}
		executor.shutdown();
		return last;
	}

	/**
	 * Runs a task on the sync thread: every {@code periodMs}, or once when 0. Null when the thread is shut down.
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

	public SyncStatus getSyncStatus()
	{
		return engine.getStatus();
	}

	public boolean isLoggedIn()
	{
		return auth.isLoggedIn();
	}

	/** Queues a sync pass unless one is already queued. */
	public void syncSoon()
	{
		if (!syncQueued.compareAndSet(false, true))
		{
			return;
		}
		try
		{
			executor.execute(() -> {
				syncQueued.set(false);
				runSync(false);
			});
		}
		catch (RuntimeException alreadyShutDown)
		{
			syncQueued.set(false);
		}
	}

	/**
	 * One pass. The periodic one waits out the backoff after failures (doubling, with jitter and the site's
	 * Retry-After); passes asked for (logins, logout, config changes, "Sync now", shutdown) run at once. A pass that
	 * stopped at its pull page cap is followed by another one right away.
	 */
	private void runSync(boolean periodic)
	{
		try
		{
			if (periodic)
			{
				engine.syncIfDue();
			}
			else
			{
				engine.syncOnce();
			}
		}
		finally
		{
			notifyStatus();
		}
		if (engine.isBehind())
		{
			syncSoon();
		}
	}

	public void onAccountLogin()
	{
		engine.refreshPrefs();
		syncSoon();
	}

	public void onConfigChanged(ConfigChanged event)
	{
		if ("flipAlgorithm".equals(event.getKey()))
		{
			if (event.getNewValue() != null && event.getNewValue().equals(adoptedRemoteAlgorithm))
			{
				adoptedRemoteAlgorithm = null;
				return;
			}
			auth.updateSession(s -> s.setPrefsDirty(true));
			syncSoon();
		}
		else if ("syncTrades".equals(event.getKey()) && plugin.getConfig().syncTrades())
		{
			syncSoon();
		}
	}

	public CompletableFuture<Void> startDeviceLogin(Consumer<SiteApi.DeviceCode> onCode)
	{
		CompletableFuture<Void> login = auth.startDeviceLogin(executor, onCode);
		login.thenRun(() -> {
			engine.refreshPrefs();
			syncSoon();
		});
		return login;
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

	// ------------------------------------------------------------------ host

	private class PluginSyncHost implements SyncHost
	{
		@Override
		public String game()
		{
			return plugin.currentGame();
		}

		@Override
		public long dataGeneration()
		{
			return plugin.getDataGeneration();
		}

		@Override
		public boolean syncEnabled()
		{
			return plugin.getConfig().syncTrades();
		}

		@Override
		public Map<String, AccountData> accounts()
		{
			return plugin.getDataHandler().accountsForSync();
		}

		@Override
		public boolean ownedBy2(String accountName)
		{
			// 1.x never saves an account's file any more (2.0 records every account, the files are frozen): trades
			// pulled into a 1.x copy would be lost, so the 1.x pull holds them back (sync v2 carries them into 2.0)
			return true;
		}

		@Override
		public <T> T onDataThread(Callable<T> op) throws Exception
		{
			if (plugin.getClient().isClientThread())
			{
				return op.call();
			}
			CompletableFuture<T> result = new CompletableFuture<>();
			plugin.getClientThread().invoke(() -> {
				try
				{
					result.complete(op.call());
				}
				catch (Throwable e)
				{
					result.completeExceptionally(e);
				}
			});
			try
			{
				return result.get(DATA_THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
			}
			catch (java.util.concurrent.ExecutionException e)
			{
				Throwable cause = e.getCause();
				if (cause instanceof Exception)
				{
					throw (Exception) cause;
				}
				throw e;
			}
		}

		@Override
		public SyncCursor loadCursor()
		{
			return plugin.tradePersister.readSpecial(SyncCursor.FILE_NAME, SyncCursor.class);
		}

		@Override
		public void saveCursor(SyncCursor cursor)
		{
			try
			{
				plugin.tradePersister.writeToFile(SyncCursor.FILE_NAME, cursor);
			}
			catch (Exception e)
			{
				log.warn("couldn't save the sync cursor", e);
			}
		}

		@Override
		public String itemName(int itemId)
		{
			return plugin.getItemManager().getItemComposition(itemId).getName();
		}

		@Override
		public int geLimit(int itemId)
		{
			ItemStats stats = plugin.getItemManager().getItemStats(itemId);
			return stats != null ? stats.getGeLimit() : 0;
		}

		@Override
		public AccountData createAccount(String displayName)
		{
			plugin.getDataHandler().addAccount(displayName);
			plugin.getDataHandler().markDataAsHavingChanged(displayName);
			SwingUtilities.invokeLater(() -> {
				if (!plugin.getMasterPanel().getViewSelectorItems().contains(displayName))
				{
					plugin.getMasterPanel().getAccountSelector().addItem(displayName);
				}
				if (plugin.getDataHandler().getCurrentAccounts().size() > 1)
				{
					plugin.getMasterPanel().getAccountSelector().setVisible(true);
				}
			});
			return plugin.getDataHandler().viewAccountData(displayName);
		}

		@Override
		public void dataChanged(Set<String> accountNames, boolean historyChanged)
		{
			accountNames.forEach(plugin.getDataHandler()::markDataAsHavingChanged);
			if (historyChanged)
			{
				plugin.setUpdateSinceLastItemAccountWideBuild(true);
				plugin.rebuildViewsLater();
			}
		}

		@Override
		public FlipAlgorithm localFlipAlgorithm()
		{
			return plugin.getFlipAlgorithm();
		}

		@Override
		public Long localHybridCutoverAt()
		{
			return plugin.getHybridCutover() == null ? null : plugin.getHybridCutover().toEpochMilli();
		}

		@Override
		public void applyRemotePrefs(FlipAlgorithm algorithm, Long hybridCutoverAt)
		{
			if (algorithm != plugin.getFlipAlgorithm())
			{
				adoptedRemoteAlgorithm = algorithm.name();
			}
			plugin.applyFlipPrefs(algorithm, hybridCutoverAt);
		}
	}
}
