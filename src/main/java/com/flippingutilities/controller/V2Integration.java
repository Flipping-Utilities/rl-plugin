package com.flippingutilities.controller;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.utilities.Safely;
import com.flippingutilities.v2.runtime.CatalogRecipes;
import com.flippingutilities.v2.runtime.LedgerLiveOverlay;
import com.flippingutilities.v2.runtime.LiveTrades;
import com.flippingutilities.v2.runtime.PendingRecorder;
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
 * by the 1.x offer pipeline, logins and logouts. Always on: the classic sidebar is a view only.
 * <p>
 * <b>Files.</b> 2.0 records every account; the 1.x files are frozen at the upgrade and 1.x never writes one
 * ({@link DataHandler}). 1.x keeps its loaded copy changing in memory from the same offers (the classic panels and
 * the live overlays read it), and that copy is what gives offers their stable trade ids. 2.0 writes a 1.x file only
 * on request (the escape hatch, {@link V2Runtime#writeV1Copy}).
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
	private final BuyLimitSizes limitSizes;
	/**
	 * When 2.0 couldn't start: this session's offers wait in {@code accounts/.pending} for its next start (1.x no longer
	 * writes its file, so nothing else would keep them).
	 */
	private volatile PendingRecorder pendingOnly;
	/** Sync v2 over the runtime (it idles while signed out or "Sync trades" is off). */
	private SyncV2Wiring sync;
	/** Account hash of the logged-in account (client thread). */
	private String loggedInId;
	/** The last stop, running on its own thread; a start waits for it (the old runtime still holds the files). */
	private volatile java.util.concurrent.CompletableFuture<Void> stopping = java.util.concurrent.CompletableFuture.completedFuture(null);

	V2Integration(FlippingPlugin plugin)
	{
		this.plugin = plugin;
		this.limitSizes = new BuyLimitSizes(id ->
		{
			net.runelite.client.game.ItemStats stats = plugin.getItemManager().getItemStats(id);
			return stats == null ? 0 : stats.getGeLimit();
		}, task -> plugin.getClientThread().invokeLater(task), () -> plugin.getLiveLoop().ledgerChanged());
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

	/** After the 1.x data of {@code gameRoot} is loaded (client thread). */
	void start(Filepath gameRoot, String game)
	{
		if (runtime != null)
		{
			return;
		}
		if (!stopping.isDone())
		{
			// the previous runtime is still saving (a history switch): start once it let go
			stopping.whenComplete((v, e) -> plugin.getClientThread().invokeLater(() -> start(gameRoot, game)));
			return;
		}
		PendingRecorder kept = pendingOnly;
		if (kept != null)
		{
			// another try (a history switch): what was kept is folded by the runtime that starts now
			pendingOnly = null;
			kept.close();
		}
		try
		{
			V2Runtime r = new V2Runtime(new Host(gameRoot, game), plugin.getExecutor(), StoreOptions.defaults());
			runtime = r;
			com.flippingutilities.osrscloud.OsrsCloudSession cloud = plugin.getOsrsCloud();
			if (SyncV2Wiring.enabled(cloud, plugin.getConfig()::syncTrades))
			{
				// accounts follow until sync settles who writes them (docs/v2/sync.md); signed out, they write here, and
				// follow from a sign-in on
				r.enableSyncFollow();
			}
			r.start();
			// closing the client without the plugin's shutdown still saves fills (review M9)
			r.installExitHook();
			fire(r);
			if (cloud != null)
			{
				SyncV2Wiring s = new SyncV2Wiring(cloud, plugin.getHttpClient(),
					() -> com.flippingutilities.v2.settings.OsrsCloudHosts.site(plugin.getConfig().siteUrl()),
					() -> plugin.getConfig().syncTrades(), r, game, () -> loggedInId);
				s.start();
				sync = s;
			}
			log.info("2.0 started over {}", gameRoot);
		}
		catch (IOException | RuntimeException e)
		{
			log.error("2.0 couldn't start over {}: this session's offers are kept in accounts/.pending and recorded at "
				+ "its next start", gameRoot, e);
			runtime = null;
			pendingOnly = new PendingRecorder(gameRoot);
		}
	}

	/** The sync over the runtime being stopped; the stop thread closes it. */
	private SyncV2Wiring takeSync()
	{
		SyncV2Wiring s = sync;
		sync = null;
		return s;
	}

	/** The last push and lease release, before the runtime closes (blocking: call it on a stop thread). */
	private static void stopSync(SyncV2Wiring s)
	{
		if (s != null)
		{
			Safely.run("stopping sync v2", s::close);
		}
	}

	/**
	 * Shutdown or a switch of history folder, without blocking the caller: 2.0 saves and stops on its own thread
	 * (bounded by {@code timeoutMs}). The client's exit waits for the returned future ({@code ClientShutdown.waitFor};
	 * review M9). Calling it again returns the stop in progress.
	 */
	java.util.concurrent.CompletableFuture<Void> stopAsync(long timeoutMs)
	{
		V2Runtime r = runtime;
		if (r == null)
		{
			PendingRecorder kept = pendingOnly;
			pendingOnly = null;
			if (kept != null)
			{
				java.util.concurrent.CompletableFuture<Void> f = new java.util.concurrent.CompletableFuture<>();
				stopping = f;
				startStopThread(() ->
				{
					try
					{
						kept.close();
					}
					finally
					{
						f.complete(null);
					}
				});
			}
			return stopping;
		}
		SyncV2Wiring s = takeSync();
		runtime = null;
		fire(null);
		java.util.concurrent.CompletableFuture<Void> f = new java.util.concurrent.CompletableFuture<>();
		stopping = f;
		startStopThread(() ->
		{
			try
			{
				stopSync(s);
				Safely.run("stopping 2.0", () -> r.close(timeoutMs));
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

	// ------------------------------------------------------------------ live hooks (client thread)

	void onLogin(String accountId, String displayName)
	{
		V2Runtime r = runtime;
		if (r == null && accountId != null && pendingOnly != null)
		{
			loginWithoutRuntime(accountId, pendingOnly);
			return;
		}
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

	/** 2.0 couldn't start: the login slots and offers are kept for its next start, and the user is told. */
	private void loginWithoutRuntime(String accountId, PendingRecorder kept)
	{
		loggedInId = accountId;
		long at = System.currentTimeMillis();
		Safely.run("warning that 2.0 didn't start", () -> plugin.getLiveLoop().chat(
			"<col=ff0000>Flipping Utilities couldn't start its trade history this session (see the RuneLite log). "
				+ "Your offers are kept and recorded at the next start; restarting RuneLite may fix it.</col>"));
		plugin.getExecutor().schedule(() -> plugin.getClientThread().invokeLater(() ->
		{
			if (pendingOnly != kept || plugin.getClient().getGameState() != GameState.LOGGED_IN
				|| !accountId.equals(FlippingPlugin.accountIdOf(plugin.getClient().getAccountHash())))
			{
				return;
			}
			kept.loginSlots(accountId, LiveTrades.slots(plugin.getClient().getGrandExchangeOffers()), at);
		}), LOGIN_SLOTS_DELAY_MS, TimeUnit.MILLISECONDS);
	}

	/** A screened 1.x offer, after 1.x gave it its trade id. */
	void observe(OfferEvent stored)
	{
		V2Runtime r = runtime;
		String accountId = loggedInId;
		PendingRecorder kept = pendingOnly;
		if (r == null && kept != null && accountId != null && LiveTrades.usable(stored))
		{
			long at = stored.getTime().toEpochMilli();
			kept.observe(accountId, LiveTrades.toRecord(stored, accountId), stored.isBeforeLogin() ? 0 : at, at,
				LiveTrades.quality(stored));
			return;
		}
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
	 * The logged-in account changed its name: 2.0 moves its (frozen) v1 file to the new name when it holds one (1.x
	 * only moves its loaded copy, {@link DataHandler#renameAccount}).
	 */
	void onRename(String accountId, String oldName, String newName)
	{
		V2Runtime r = runtime;
		if (r == null)
		{
			return;
		}
		r.renamed(accountId, oldName, newName).whenComplete((moved, e) ->
		{
			if (e != null)
			{
				log.warn("2.0 couldn't move {}.json to {}.json", oldName, newName, e);
			}
		});
	}

	private void fire(V2Runtime r)
	{
		// the live surfaces (slot overlay, chips, HUD, Trade tab) read the ledger for upgraded accounts
		if (r != null)
		{
			plugin.getLiveLoop().setOverlay(new LedgerLiveOverlay(r::snapshot, r::upgradedHashOf, r::recentBuys, limitSizes::of));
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

	/** The plugin side of the runtime: 1.x fields for the escape hatch, recipes, metrics, Gson. */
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
			// objects (a set or list changed mid-write fails the write)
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
