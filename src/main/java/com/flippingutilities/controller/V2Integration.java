package com.flippingutilities.controller;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.utilities.Safely;
import com.flippingutilities.v2.runtime.CatalogRecipes;
import com.flippingutilities.v2.runtime.LedgerLiveOverlay;
import com.flippingutilities.v2.runtime.LiveTrades;
import com.flippingutilities.v2.runtime.V2Runtime;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import com.google.gson.Gson;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.GameState;
import net.runelite.client.util.Filepath;

/**
 * Runs 2.0 (W3) inside the plugin: one {@link V2Runtime} over the loaded history folder (regular or hardcore), fed
 * by the 1.x offer pipeline, logins and logouts. Off with the classic sidebar: then nothing of 2.0 runs and 1.x
 * owns every file, as in 1.x.
 * <p>
 * <b>Files.</b> Once an account is upgraded, 2.0 writes its v1 file and 1.x stops saving it ({@link DataHandler#handOver}).
 * 1.x keeps its loaded copy up to date from the same offers (the classic panels and the live overlays read it), and
 * that copy is what gives offers their stable trade ids. Turning 2.0 off mid-session (classic sidebar) pauses the
 * offer pipeline, lets 2.0 write everything, reloads the files it wrote, then replays the paused offers, so 1.x
 * saves nothing older than what 2.0 wrote.
 * <p>
 * Threading: hooks run on the client thread and return at once (the runtime copies and queues).
 */
@Slf4j
final class V2Integration
{
	/** Ticks after login before the GE slots are read for the login reconciliation (they load a little late). */
	static final int LOGIN_SLOTS_DELAY_MS = 3_000;

	private final FlippingPlugin plugin;
	private final List<Consumer<V2Runtime>> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
	private volatile V2Runtime runtime;
	/** W7 sync v2 over the runtime, while the hidden "syncV2" setting is on. */
	private SyncV2Wiring sync;
	/** Account hash of the logged-in account (client thread). */
	private String loggedInId;
	/** Shutdown or a history switch: files go back without a reload (the loaded copies are discarded). */
	private volatile boolean discarding;
	/** Offers held while 2.0 hands files back mid-session (stop, redo); replayed once 1.x reloaded them. */
	private final Object pauseLock = new Object();
	private List<OfferEvent> paused;
	/** The last stop, running on its own thread; a start waits for it (the old runtime still holds the files). */
	private volatile java.util.concurrent.CompletableFuture<Void> stopping = java.util.concurrent.CompletableFuture.completedFuture(null);

	V2Integration(FlippingPlugin plugin)
	{
		this.plugin = plugin;
	}

	V2Runtime runtime()
	{
		return runtime;
	}

	/** Recipes for the engine (catalog in use + the user's own), decisions tagged with recipe id and catalog version. */
	CatalogRecipes recipes()
	{
		return new CatalogRecipes(() -> plugin.getRecipeHandler().getCatalog(), id ->
			plugin.getRecipeHandler().getCustomRecipes().stream().filter(r -> id.equals(r.getId())).findFirst());
	}

	/** Called with the new runtime (or null) whenever it starts or stops. */
	void addListener(Consumer<V2Runtime> l)
	{
		listeners.add(l);
	}

	boolean enabled()
	{
		return !plugin.getConfig().classicSidebar();
	}

	/** After the 1.x data of {@code gameRoot} is loaded (client thread). */
	void start(Filepath gameRoot, String game)
	{
		if (!enabled() || runtime != null)
		{
			return;
		}
		if (!stopping.isDone())
		{
			// the previous runtime is still saving (classic sidebar toggled back quickly): start once it let go
			stopping.whenComplete((v, e) -> plugin.getClientThread().invokeLater(() -> start(gameRoot, game)));
			return;
		}
		try
		{
			discarding = false;
			V2Runtime r = new V2Runtime(new Host(gameRoot, game), plugin.getExecutor(), StoreOptions.defaults());
			runtime = r;
			boolean syncV2 = com.flippingutilities.v2.sync.LatentFeatures.syncV2(plugin.getConfig().syncV2()) && plugin.getOsrsCloud() != null;
			if (syncV2)
			{
				// accounts follow until sync settles who writes them (docs/v2/sync.md)
				r.enableSyncFollow();
			}
			r.start();
			// closing the client without the plugin's shutdown still saves fills and v1 files (review M9)
			r.installExitHook();
			fire(r);
			if (syncV2)
			{
				SyncV2Wiring s = new SyncV2Wiring(plugin, r, game, () -> loggedInId);
				s.start();
				sync = s;
			}
			log.info("2.0 started over {}", gameRoot);
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("2.0 couldn't start over {}; 1.x keeps running", gameRoot, e);
			runtime = null;
		}
	}

	/** The sync over the runtime being stopped; the stop thread closes it. */
	private SyncV2Wiring takeSync()
	{
		SyncV2Wiring s = sync;
		sync = null;
		return s;
	}

	/**
	 * The last push and lease release, before the runtime closes (blocking: call it on a stop thread). The v1 files are
	 * written first: the network (a slow push, releases timing out) never delays or skips the 1.x mirror at exit.
	 */
	private static void stopSync(SyncV2Wiring s, V2Runtime r, long timeoutMs)
	{
		if (s != null)
		{
			Safely.run("saving the v1 files before the sync stop", () -> r.saveV1BeforeStop(timeoutMs));
			Safely.run("stopping sync v2", s::close);
		}
	}

	/**
	 * Shutdown or a switch of history folder, without blocking the caller: 2.0 saves and stops on its own thread
	 * (bounded by {@code timeoutMs}), then the files go back to 1.x without a reload. The client's exit waits for the
	 * returned future ({@code ClientShutdown.waitFor}; review M9). Calling it again returns the stop in progress.
	 */
	java.util.concurrent.CompletableFuture<Void> stopAsync(long timeoutMs)
	{
		return stopAsync(timeoutMs, true);
	}

	/**
	 * {@code giveBackAfter}: the files go back to 1.x once 2.0 stopped. A history switch passes false and gives them
	 * back itself at once, before loading the other folder (a give-back after that would drop its unsaved marks).
	 */
	java.util.concurrent.CompletableFuture<Void> stopAsync(long timeoutMs, boolean giveBackAfter)
	{
		V2Runtime r = runtime;
		if (r == null)
		{
			return stopping;
		}
		SyncV2Wiring s = takeSync();
		discarding = true;
		runtime = null;
		fire(null);
		// the files go back to this session's 1.x data, even if the plugin restarted meanwhile (a new DataHandler)
		DataHandler data = plugin.getDataHandler();
		java.util.concurrent.CompletableFuture<Void> f = new java.util.concurrent.CompletableFuture<>();
		stopping = f;
		startStopThread(() ->
		{
			try
			{
				stopSync(s, r, timeoutMs);
				Safely.run("stopping 2.0", () -> r.close(timeoutMs));
				if (giveBackAfter && data != null)
				{
					Safely.run("giving the files back to 1.x", data::giveBackAll);
				}
			}
			finally
			{
				f.complete(null);
			}
		});
		return f;
	}

	/**
	 * Stopping 2.0 takes up to minutes (the last writes, the sync's push), so it runs on a thread of its own: never on
	 * the client thread, the EDT, RuneLite's shared scheduler, or the plugin's IO thread (saves would queue behind it).
	 */
	private static void startStopThread(Runnable stop)
	{
		Thread t = new Thread(stop, "flipping-v2-stop");
		t.setDaemon(true);
		t.start();
	}

	/**
	 * The classic sidebar was turned on mid-session: offers pause, 2.0 writes and stops (off the client thread), the
	 * files it wrote are read back (on the stop thread) and put in place on the client thread, then the paused offers
	 * go through 1.x. A start waiting for this stop runs after all of it.
	 */
	void stopKeepingSession()
	{
		V2Runtime r = runtime;
		if (r == null)
		{
			return;
		}
		SyncV2Wiring s = takeSync();
		pause();
		discarding = true;
		runtime = null;
		fire(null);
		DataHandler data = plugin.getDataHandler();
		com.flippingutilities.db.TradePersister persister = plugin.tradePersister;
		java.util.concurrent.CompletableFuture<Void> f = new java.util.concurrent.CompletableFuture<>();
		stopping = f;
		startStopThread(() ->
		{
			java.util.Map<String, AccountData> read = new java.util.LinkedHashMap<>();
			try
			{
				stopSync(s, r, 2 * 60_000);
				Safely.run("stopping 2.0", r::close);
				// parsed here, not on the client thread: a big history takes seconds
				for (String name : data.ownedBy2())
				{
					Safely.run("reading " + name + " after 2.0 stopped", () -> read.put(name, data.readAccount(persister, name)));
				}
			}
			finally
			{
				plugin.getClientThread().invokeLater(() ->
				{
					try
					{
						if (plugin.tradePersister == persister)
						{
							read.forEach((name, account) ->
								Safely.run("reloading " + name + " after 2.0 stopped", () -> data.installAccount(name, account)));
						}
						data.giveBackAll();
						Safely.run("feeding the live loop", plugin.getLiveLoop()::reloadAll);
						Safely.run("rebuilding the classic panels", plugin::rebuildClassicPanelsLater);
						resume();
					}
					finally
					{
						f.complete(null);
					}
				});
			}
		});
	}

	/**
	 * "Redo setup" (Data screen): offers pause while the account's file goes back to 1.x and is reloaded (an offer
	 * recorded by 1.x in between would be dropped by the reload).
	 */
	java.util.concurrent.CompletableFuture<Boolean> redo(String hash)
	{
		V2Runtime r = runtime;
		if (r == null)
		{
			return java.util.concurrent.CompletableFuture.completedFuture(false);
		}
		pause();
		return r.redo(hash).whenComplete((done, e) ->
		{
			if (e != null || !Boolean.TRUE.equals(done))
			{
				plugin.getClientThread().invokeLater(this::resume);
			}
		});
	}

	private void pause()
	{
		synchronized (pauseLock)
		{
			if (paused == null)
			{
				paused = new ArrayList<>();
			}
		}
	}

	/** Client thread: the held offers go through the 1.x pipeline, oldest first. */
	private void resume()
	{
		List<OfferEvent> held;
		synchronized (pauseLock)
		{
			held = paused;
			paused = null;
		}
		if (held == null)
		{
			return;
		}
		for (OfferEvent o : held)
		{
			Safely.run("replaying an offer held while 2.0 handed a file back", () -> plugin.replayOfferEvent(o));
		}
	}

	/** True when the offer was held (2.0 is handing files back). Client thread. */
	boolean holdOffer(OfferEvent o)
	{
		synchronized (pauseLock)
		{
			if (paused == null)
			{
				return false;
			}
			paused.add(o);
			return true;
		}
	}

	// ------------------------------------------------------------------ live hooks (client thread)

	void onLogin(String accountId, String displayName)
	{
		V2Runtime r = runtime;
		if (r == null || accountId == null)
		{
			return;
		}
		loggedInId = accountId;
		long at = System.currentTimeMillis();
		r.onLogin(accountId, displayName, at);
		plugin.getExecutor().schedule(() -> plugin.getClientThread().invokeLater(() ->
		{
			if (runtime != r || plugin.getClient().getGameState() != GameState.LOGGED_IN
				|| !accountId.equals(FlippingPlugin.accountIdOf(plugin.getClient().getAccountHash())))
			{
				return;
			}
			List<SlotSnapshot> slots = LiveTrades.slots(plugin.getClient().getGrandExchangeOffers());
			r.onLoginSlots(accountId, slots, at);
		}), LOGIN_SLOTS_DELAY_MS, TimeUnit.MILLISECONDS);
	}

	/** A screened 1.x offer, after 1.x gave it its trade id. */
	void observe(OfferEvent stored)
	{
		V2Runtime r = runtime;
		String accountId = loggedInId;
		if (r == null || accountId == null || !LiveTrades.usable(stored))
		{
			return;
		}
		long at = stored.getTime().toEpochMilli();
		// offline: filled at some point since the last logout (the runtime knows when that was)
		r.observe(accountId, LiveTrades.toRecord(stored, accountId), stored.isBeforeLogin() ? 0 : at, at,
			LiveTrades.quality(stored));
		// new work: sync on the next tick instead of up to 30 s later (sets a flag, never blocks this thread)
		SyncV2Wiring s = sync;
		if (s != null)
		{
			s.requestSync();
		}
	}

	void onLogout()
	{
		V2Runtime r = runtime;
		String accountId = loggedInId;
		loggedInId = null;
		if (r != null && accountId != null)
		{
			r.onLogout(accountId);
		}
	}

	/**
	 * The logged-in account changed its name: 1.x moves the history, and 2.0 its file when it owns it.
	 *
	 * @return true when handled here (2.0 owns the file); false: 1.x renames as before
	 */
	boolean onRename(String accountId, String oldName, String newName)
	{
		V2Runtime r = runtime;
		DataHandler data = plugin.getDataHandler();
		if (r == null || !data.isOwnedBy2(oldName))
		{
			return false;
		}
		if (!data.renameOwnedAccount(oldName, newName))
		{
			return true;
		}
		r.renamed(accountId, oldName, newName).whenComplete((moved, e) ->
		{
			if (e != null)
			{
				log.warn("2.0 couldn't move {}.json to {}.json", oldName, newName, e);
			}
			data.renameDone(oldName, newName, e == null && Boolean.TRUE.equals(moved));
		});
		return true;
	}

	private void fire(V2Runtime r)
	{
		// the live surfaces (slot overlay, chips, HUD, Trade tab) read the ledger for upgraded accounts
		if (r != null)
		{
			plugin.getLiveLoop().setOverlay(new LedgerLiveOverlay(r::snapshot, r::upgradedHashOf));
			r.addListener(x -> plugin.getLiveLoop().ledgerChanged());
		}
		else
		{
			plugin.getLiveLoop().setOverlay(null);
		}
		for (Consumer<V2Runtime> l : listeners)
		{
			Safely.run("notifying a 2.0 listener", () -> l.accept(r));
		}
	}

	/** The plugin side of the runtime: files handed over to 2.0 and back, metrics, Gson. */
	private final class Host implements V2Runtime.Host
	{
		private final Filepath gameRoot;
		private final String game;

		Host(Filepath gameRoot, String game)
		{
			this.gameRoot = gameRoot;
			this.game = game;
		}

		@Override
		public Gson gson()
		{
			return plugin.gson;
		}

		@Override
		public com.flippingutilities.v2.recipes.RecipeCatalog recipeCatalog()
		{
			return plugin.getRecipeHandler() == null ? null : plugin.getRecipeHandler().getCatalog();
		}

		@Override
		public String game()
		{
			return game;
		}

		@Override
		public Filepath gameRoot()
		{
			return gameRoot;
		}

		@Override
		public void handOver(String displayName)
		{
			plugin.getDataHandler().handOver(displayName);
		}

		@Override
		public void giveBack(String displayName, boolean reload)
		{
			DataHandler data = plugin.getDataHandler();
			if (!reload)
			{
				// a failed upgrade: 1.x's copy is the newest
				data.giveBack(displayName, true);
				return;
			}
			if (discarding)
			{
				// stopping: the caller reloads or discards the loaded copies
				return;
			}
			// redo: 2.0 wrote the newest file; 1.x reads it back before it may save again. Parsed on the IO thread (a big
			// history takes seconds), prepared and put in place on the client thread
			com.flippingutilities.db.TradePersister persister = plugin.tradePersister;
			Runnable readBack = () ->
			{
				AccountData read = data.readAccount(persister, displayName);
				plugin.getClientThread().invokeLater(() ->
				{
					if (plugin.tradePersister == persister)
					{
						Safely.run("reloading " + displayName + " for 1.x", () -> data.installAccount(displayName, read));
					}
					data.giveBack(displayName, false);
					Safely.run("feeding the live loop", plugin.getLiveLoop()::reloadAll);
					resume();
				});
			};
			PluginIo io = plugin.io();
			if (io == null || io.isClosed())
			{
				readBack.run();
			}
			else
			{
				io.submit("reading " + displayName + " back for 1.x", readBack);
			}
		}

		@Override
		public void beforeV1Write(String displayName)
		{
			plugin.getDataHandler().expectWriteBy2(displayName);
		}

		@Override
		public void pauseOffers()
		{
			pause();
		}

		@Override
		public void resumeOffers()
		{
			plugin.getClientThread().invokeLater(V2Integration.this::resume);
		}

		@Override
		public void v1Fields(String displayName, AccountData target)
		{
			AccountData live = plugin.getDataHandler().viewAccountData(displayName);
			if (live == null)
			{
				return;
			}
			target.setSessionStartTime(live.getSessionStartTime());
			target.setAccumulatedSessionTimeMillis(live.getAccumulatedSessionTimeMillis());
			target.setLastSessionTimeUpdate(live.getLastSessionTimeUpdate());
			// copies: 2.0 serializes the target on its own thread later, while the client thread keeps changing the live
			// objects (a set or list changed mid-write fails the write, and three failures hand the account back to 1.x)
			if (live.getSlotTimers() != null)
			{
				target.setSlotTimers(copyOf(live.getSlotTimers()));
			}
			if (live.getSync() != null)
			{
				target.setSync(live.getSync().snapshot());
			}
			if (live.getAccountId() != null)
			{
				target.setAccountId(live.getAccountId());
			}
		}

		private List<com.flippingutilities.ui.widgets.SlotActivityTimer> copyOf(List<com.flippingutilities.ui.widgets.SlotActivityTimer> timers)
		{
			Gson gson = plugin.gson;
			List<com.flippingutilities.ui.widgets.SlotActivityTimer> copy = new ArrayList<>(timers.size());
			for (com.flippingutilities.ui.widgets.SlotActivityTimer timer : new ArrayList<>(timers))
			{
				// the persisted fields only (the widget and plugin references are transient), as the file has them
				copy.add(timer == null || gson == null ? timer
					: gson.fromJson(gson.toJsonTree(timer), com.flippingutilities.ui.widgets.SlotActivityTimer.class));
			}
			return copy;
		}

		@Override
		public SelfCheckMetrics metrics()
		{
			return plugin.getSelfCheckMetrics();
		}
	}
}
