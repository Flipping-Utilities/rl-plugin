package com.flippingutilities.controller;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.utilities.Safely;
import com.flippingutilities.v2.live.GeEvent;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.live.SessionState;
import com.flippingutilities.v2.runtime.CatalogRecipes;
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
import net.runelite.api.events.GrandExchangeOfferChanged;
import net.runelite.client.util.Filepath;

/**
 * Runs 2.0 (W3) inside the plugin: one {@link V2Runtime} over the loaded history folder (regular or hardcore), fed
 * by the logged-in account's {@link GeOfferTracker} (GE events screened and given trade ids there), logins and
 * logouts. Always on: the classic sidebar is a view only.
 * <p>
 * <b>Files.</b> 2.0 records every account; the 1.x files are frozen at the upgrade and 1.x never writes one
 * ({@link DataHandler}). 1.x keeps its loaded copy changing in memory from the same GE events for what still reads it
 * (the classic panels, the sidebar's 1.x source, sync v1, the escape hatch's session fields); the live surfaces and
 * the ledger don't. 2.0 writes a 1.x file only on request (the escape hatch, {@link V2Runtime#writeV1Copy}).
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

	/** At most this many GE events wait for the tracker (the login burst is 8 to 16). */
	static final int MAX_EARLY_EVENTS = 256;
	/** The tracker's state is saved this long after it changed, and at least this often while logged in. */
	static final long SAVE_AFTER_MS = 2_000;
	static final long SAVE_EVERY_MS = 60_000;

	/** A GE event that came before the tracker was ready, with what was known of it then. */
	private static final class EarlyEvent
	{
		final GeEvent event;
		final boolean beforeLogin;
		/** The account logged in when it came (null: not known yet). */
		final String account;

		EarlyEvent(GeEvent event, boolean beforeLogin, String account)
		{
			this.event = event;
			this.beforeLogin = beforeLogin;
			this.account = account;
		}
	}

	// ---- the logged-in account's GE tracker (client thread)
	private GeOfferTracker tracker;
	/** The account the tracker is for, from the login until the logout (set before the tracker is ready). */
	private String trackerAccount;
	/** Bumped at each login and logout: a session read that completes late is dropped. */
	private int trackerGen;
	private int loginTick = -1;
	/** A start waits for the previous runtime to let go (a history switch). Client thread. */
	private boolean startPending;
	/** A login that came while {@link #startPending}: carried on once 2.0 starts ({accountId, displayName}). */
	private String[] deferredLogin;
	/** Tick of that login (-1: none). */
	private int deferredTick = -1;
	/** The login's GE read, made before the tracker was ready (empty slots), or null. */
	private boolean[] loginEmpties;
	private final List<EarlyEvent> early = new ArrayList<>();
	private long lastSaveAt;
	/** The tracker waits for the upgrade's v1 seed (read by the runtime listener's thread too). */
	private volatile boolean needSeed;
	private boolean seedAsking;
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
		return new CatalogRecipes(() -> plugin.getRecipeService().catalog(), id -> plugin.getRecipeService().custom(id));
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
			startPending = true;
			stopping.whenComplete((v, e) -> plugin.getClientThread().invokeLater(() -> start(gameRoot, game)));
			return;
		}
		startPending = false;
		try
		{
			startNow(gameRoot, game);
		}
		finally
		{
			Safely.run("carrying on the login", this::resumeLogin);
		}
	}

	private void startNow(Filepath gameRoot, String game)
	{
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
		deferredLogin = null;
		if (r == null && accountId != null && pendingOnly == null && startPending)
		{
			// a history switch: 2.0 starts once the previous runtime let go. The tracker and the runtime's login wait
			// for it (an empty tracker would lose session.json's ids and session, then write over it); the offers wait
			// meanwhile, tagged with the account
			trackerGen++;
			tracker = null;
			trackerAccount = accountId;
			loginTick = plugin.getClient().getTickCount();
			deferredTick = loginTick;
			deferredLogin = new String[]{accountId, displayName};
			return;
		}
		if (accountId != null)
		{
			startTracker(accountId, r, deferredTick >= 0 ? deferredTick : plugin.getClient().getTickCount());
		}
		deferredTick = -1;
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

	/**
	 * 2.0 started (or failed to) after a login that waited for it ({@link #onLogin} during a history switch): the
	 * login carries on, if the account is still logged in.
	 */
	private void resumeLogin()
	{
		String[] d = deferredLogin;
		deferredLogin = null;
		if (d == null)
		{
			return;
		}
		if (plugin.getClient().getGameState() != GameState.LOGGED_IN
			|| !d[0].equals(FlippingPlugin.accountIdOf(plugin.getClient().getAccountHash())))
		{
			deferredTick = -1;
			return;
		}
		onLogin(d[0], d[1]);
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

	/**
	 * Every GE event, before the 1.x pipeline sees it. Seasonal worlds aren't tracked. Events before the login
	 * completed (or at its tick: the game replays every slot then) happened while logged out; they wait until the
	 * account's tracker is ready (its session is read on the ledger thread).
	 */
	void onOfferChanged(GrandExchangeOfferChanged event)
	{
		if (event == null || event.getOffer() == null
			|| plugin.getClient().getWorldType().contains(net.runelite.api.WorldType.SEASONAL))
		{
			return;
		}
		int tick = plugin.getClient().getTickCount();
		GeEvent e = GeEvent.of(event.getSlot(), event.getOffer(), tick);
		boolean beforeLogin = beforeLogin(e, trackerAccount != null, loginTick, plugin.getClient().getGameState());
		GeOfferTracker t = tracker;
		if (t == null)
		{
			if (early.size() >= MAX_EARLY_EVENTS)
			{
				early.remove(0); // logged in without a tracker (an ironman): keep the newest only
			}
			early.add(new EarlyEvent(e, beforeLogin, FlippingPlugin.accountIdOf(plugin.getClient().getAccountHash())));
			return;
		}
		track(t, e, beforeLogin);
	}

	/**
	 * The event happened while logged out (or is screened like it): before the login completed or at its tick. A world
	 * hop (or a loading screen) sends every slot empty while the game isn't logged in: those aren't collects
	 * (RuneLite's GrandExchangePlugin drops them too), and the orders the game sends again after it are repeats.
	 */
	static boolean beforeLogin(GeEvent e, boolean loggedIn, int loginTick, GameState state)
	{
		return !loggedIn || e.getTick() == loginTick || (e.isEmpty() && state != GameState.LOGGED_IN);
	}

	private void track(GeOfferTracker t, GeEvent e, boolean beforeLogin)
	{
		GeOfferTracker.Result res;
		try
		{
			res = t.observe(e, beforeLogin);
		}
		catch (RuntimeException x)
		{
			log.warn("the GE tracker failed on an event of slot {}", e.getSlot(), x);
			return;
		}
		if (res == null)
		{
			return;
		}
		if (res.getTrade() != null)
		{
			record(t.account(), res);
		}
		Safely.run("updating the live surfaces", () -> plugin.getLiveLoop().onTracked(res));
	}

	/** One snapshot of an order with fills: recorded by 2.0 (or kept for its next start). */
	private void record(String accountId, GeOfferTracker.Result res)
	{
		V2Runtime r = runtime;
		PendingRecorder kept = pendingOnly;
		if (r == null && kept != null)
		{
			kept.observe(accountId, res.getTrade(), res.getAtMin(), res.getAtMax(), res.getQuality());
			return;
		}
		if (r == null)
		{
			return;
		}
		// offline (atMin 0): filled at some point since the last logout (the runtime knows when that was)
		r.observe(accountId, res.getTrade(), res.getAtMin(), res.getAtMax(), res.getQuality());
		// new work: sync on the next tick instead of up to 30 s later (sets a flag, never blocks this thread)
		SyncV2Wiring s = sync;
		if (s != null)
		{
			s.requestSync();
		}
	}

	/**
	 * The logged-in account's tracker: restored from its {@code session.json} (read on the ledger thread), then the
	 * events that came meanwhile are applied in order.
	 */
	private void startTracker(String accountId, V2Runtime r, int atTick)
	{
		int gen = ++trackerGen;
		tracker = null;
		trackerAccount = accountId;
		loginTick = atTick;
		lastSaveAt = System.currentTimeMillis();
		loginEmpties = null;
		plugin.getExecutor().schedule(() -> plugin.getClientThread().invokeLater(() -> readLoginSlots(gen, accountId)),
			LOGIN_SLOTS_DELAY_MS, TimeUnit.MILLISECONDS);
		if (r == null)
		{
			installTracker(gen, accountId, SessionState.EMPTY, null);
			return;
		}
		r.loadSession(accountId).whenComplete((s, e) -> plugin.getClientThread().invokeLater(() ->
			installTracker(gen, accountId, s == null ? SessionState.EMPTY : s, r)));
	}

	private void installTracker(int gen, String accountId, SessionState restored, V2Runtime r)
	{
		if (gen != trackerGen)
		{
			return; // logged out (or into another account) meanwhile
		}
		GeOfferTracker t = new GeOfferTracker(accountId, restored, System::currentTimeMillis,
			() -> java.util.UUID.randomUUID().toString());
		tracker = t;
		List<EarlyEvent> waiting = new ArrayList<>(early);
		early.clear();
		for (EarlyEvent w : waiting)
		{
			// another account's (one that isn't tracked, like an ironman, then a logout without a login) are dropped
			if (w.account == null || w.account.equals(accountId))
			{
				track(t, w.event, w.beforeLogin);
			}
		}
		boolean[] empties = loginEmpties;
		loginEmpties = null;
		if (empties != null)
		{
			t.loginSlots(empties);
		}
		needSeed = r != null && !t.isSeeded();
		askSeed();
		Safely.run("updating the live surfaces", () -> plugin.getLiveLoop().trackerChanged());
	}

	/**
	 * The GE a few seconds after login: slots emptied while logged out send no event, the tracker drops their orders
	 * (read before the tracker is ready: applied when it is).
	 */
	private void readLoginSlots(int gen, String accountId)
	{
		if (gen != trackerGen || plugin.getClient().getGameState() != GameState.LOGGED_IN
			|| !accountId.equals(FlippingPlugin.accountIdOf(plugin.getClient().getAccountHash())))
		{
			return;
		}
		boolean[] empties = emptySlots(plugin.getClient().getGrandExchangeOffers());
		GeOfferTracker t = tracker;
		if (t == null)
		{
			loginEmpties = empties;
			return;
		}
		if (t.loginSlots(empties))
		{
			Safely.run("updating the live surfaces", () -> plugin.getLiveLoop().trackerChanged());
		}
	}

	/** Which of the 8 slots show no offer; null when the client has no offers to show. */
	static boolean[] emptySlots(net.runelite.api.GrandExchangeOffer[] offers)
	{
		if (offers == null)
		{
			return null;
		}
		boolean[] out = new boolean[8];
		for (int i = 0; i < 8; i++)
		{
			net.runelite.api.GrandExchangeOffer o = i >= offers.length ? null : offers[i];
			out[i] = o == null || o.getState() == net.runelite.api.GrandExchangeOfferState.EMPTY;
		}
		return out;
	}

	/**
	 * The account was upgraded at this login: its v1 session arrives once the upgrade wrote them (asked
	 * again after each runtime change until then).
	 */
	private void askSeed()
	{
		V2Runtime r = runtime;
		GeOfferTracker t = tracker;
		if (!needSeed || seedAsking || r == null || t == null)
		{
			return;
		}
		int gen = trackerGen;
		seedAsking = true;
		r.liveSeed(t.account()).whenComplete((seed, e) -> plugin.getClientThread().invokeLater(() ->
		{
			seedAsking = false;
			if (gen != trackerGen || tracker != t || seed == null)
			{
				return;
			}
			needSeed = false;
			t.seed(seed);
			saveSession(t, System.currentTimeMillis());
			Safely.run("updating the live surfaces", () -> plugin.getLiveLoop().trackerChanged());
		}));
	}

	/** Each game tick: session time, and the tracker's state saved shortly after it changed (or once a minute). */
	void onGameTick()
	{
		GeOfferTracker t = tracker;
		if (t == null)
		{
			return;
		}
		long now = System.currentTimeMillis();
		t.tick(now);
		if ((t.isDirty() && now - lastSaveAt >= SAVE_AFTER_MS) || now - lastSaveAt >= SAVE_EVERY_MS)
		{
			saveSession(t, now);
		}
	}

	private void saveSession(GeOfferTracker t, long now)
	{
		lastSaveAt = now;
		SessionState s = t.takeState();
		V2Runtime r = runtime;
		if (r != null)
		{
			r.saveSession(t.account(), s);
		}
	}

	/** The logged-in account's GE tracker (slots, session), or null. Client thread. */
	GeOfferTracker tracker()
	{
		return tracker;
	}

	/**
	 * "Reset session" of the logged-in account: its session starts now. Client thread.
	 *
	 * @return the session it replaced, to undo with {@link #restoreSession}, or null when no account is logged in
	 */
	SessionUndo resetSession()
	{
		GeOfferTracker t = tracker;
		if (t == null)
		{
			return null;
		}
		long now = System.currentTimeMillis();
		SessionUndo before = new SessionUndo(t.account(), t.sessionStart(), t.sessionMs(now));
		t.resetSession(now);
		saveSession(t, now);
		Safely.run("updating the live surfaces", () -> plugin.getLiveLoop().trackerChanged());
		return before;
	}

	/** Undo of {@link #resetSession}: only while the same account is still logged in (else false). Client thread. */
	boolean restoreSession(SessionUndo before)
	{
		GeOfferTracker t = tracker;
		if (t == null || before == null || !t.account().equals(before.account))
		{
			return false;
		}
		long now = System.currentTimeMillis();
		t.restoreSession(before.start, before.counted, now);
		saveSession(t, now);
		Safely.run("updating the live surfaces", () -> plugin.getLiveLoop().trackerChanged());
		return true;
	}

	/** The session a reset replaced. */
	static final class SessionUndo
	{
		final String account;
		final long start;
		final long counted;

		SessionUndo(String account, long start, long counted)
		{
			this.account = account;
			this.start = start;
			this.counted = counted;
		}
	}

	void onLogout()
	{
		V2Runtime r = runtime;
		String accountId = loggedInId;
		loggedInId = null;
		GeOfferTracker t = tracker;
		tracker = null;
		trackerAccount = null;
		trackerGen++;
		deferredLogin = null;
		deferredTick = -1;
		loginEmpties = null;
		early.clear();
		loginTick = -1;
		needSeed = false;
		if (t != null)
		{
			long now = System.currentTimeMillis();
			t.stop(now);
			// queued before the logout: written with the logout time, in one write
			saveSession(t, now);
		}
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
		// the live surfaces (slot overlay, chips, HUD, Trade tab) read the ledger's published snapshot
		if (r != null)
		{
			plugin.getLiveLoop().setLedger(r::snapshot, r::recentBuys, limitSizes::of);
			plugin.getLiveLoop().setLastPrices(r::lastPrices, r::lastPricesChanges);
			r.addListener(x ->
			{
				plugin.getLiveLoop().ledgerChanged();
				if (needSeed)
				{
					plugin.getClientThread().invokeLater(this::askSeed);
				}
			});
		}
		else
		{
			plugin.getLiveLoop().setLedger(null, null, null);
			plugin.getLiveLoop().setLastPrices(null, null);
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
			return plugin.getRecipeService() == null ? null : plugin.getRecipeService().catalog();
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
