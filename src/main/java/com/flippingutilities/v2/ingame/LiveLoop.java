package com.flippingutilities.v2.ingame;

import com.flippingutilities.FlippingConfig;
import com.flippingutilities.model.Option;
import com.flippingutilities.ui.widgets.OfferGraphChartOverlay;
import com.flippingutilities.utilities.InvalidOptionException;
import com.flippingutilities.utilities.WikiDataSource;
import com.flippingutilities.utilities.WikiItemMargins;
import com.flippingutilities.v2.live.BuyWindow;
import com.flippingutilities.v2.live.LiveFormat;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.LiveSnapshotProvider;
import com.flippingutilities.v2.live.Position;
import com.flippingutilities.v2.live.SaleResult;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.live.SnapshotBuilder;
import com.flippingutilities.v2.ledger.LastPrices;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.OldSales;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.live.LedgerLiveProvider;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.live.WikiAveragesFetcher;
import com.google.gson.Gson;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.ScriptID;
import net.runelite.api.events.ScriptPostFired;
import net.runelite.api.events.VarbitChanged;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.GrandExchangeOfferChanged;
import net.runelite.api.events.VarClientIntChanged;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.Notifier;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.chat.QueuedMessage;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.game.ItemManager;
import net.runelite.client.input.KeyListener;
import net.runelite.client.input.KeyManager;
import net.runelite.client.input.MouseManager;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.ui.overlay.tooltip.TooltipManager;
import okhttp3.OkHttpClient;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.awt.event.KeyEvent;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The 2.0 live loop in the game: keeps the {@link LiveSnapshot} fed ({@link LedgerLiveProvider}: the ledger's
 * positions, sales and limits, the {@link GeOfferTracker}'s slots and session) and drives every in-game surface from
 * it: the offer setup strip and hotkeys, the GE slot status, the session HUD, the [Flip] chat lines and
 * notifications, the search line, the chart lines and the floating profit.
 * <p>
 * Threading: hooks run on the client thread and only copy references into the provider; the snapshot is built on the
 * provider's own thread; overlays read the published snapshot (one volatile read, O(1) lookups). Mouse and key
 * listeners run on the AWT thread and only read volatile state, then hand writes to the client thread.
 * <p>
 * Automation boundary: see {@link GeClient}. Nothing here clicks, opens interfaces or submits offers.
 */
@Slf4j
@Singleton
public class LiveLoop
{
	/** What the live loop needs from the plugin (kept small so the plugin wiring stays a few lines). */
	public interface Host
	{
		/** The logged-in account's GE tracker (slots, session), or null while logged out or not tracked. */
		GeOfferTracker tracker();

		/** The offer-setup options (chips, hotkeys). */
		LiveOptions options();

		/** An option was used by hotkey or chip: the sidebar editor highlights it. */
		void onOptionUsed(Option option);

		WikiDataSource wikiSource();

		/** "osrs" or "osrs-hc" (separate histories and markets). */
		String game();

		/** The sidebar's highlighted item, for previewing option values outside the offer screen. */
		int highlightedItemId();

		/** The slot border sprites follow the slot states; called when a state changes. */
		void refreshSlotSprites();

		/** True while the slot quick-look (magnifier) tooltip is showing, so ours stays out of its way. */
		boolean quickLookHovered();
	}

	/** A value clicked on the panel, typed in when the user opens that prompt for that item. */
	@Value
	static class Pending
	{
		int itemId;
		String property;
		long value;
	}

	/** A Re-price tag click: preselects the undercut when that slot is modified. */
	@Value
	static class Reprice
	{
		int slot;
		int itemId;
	}

	@Inject
	private Client client;
	@Inject
	private ClientThread clientThread;
	@Inject
	private OverlayManager overlayManager;
	@Inject
	private MouseManager mouseManager;
	@Inject
	private KeyManager keyManager;
	@Inject
	private TooltipManager tooltipManager;
	@Inject
	private ChatMessageManager chatMessageManager;
	@Inject
	private Notifier notifier;
	@Inject
	private ItemManager itemManager;
	@Inject
	private EventBus eventBus;
	@Inject
	private OkHttpClient httpClient;
	@Inject
	private Gson gson;
	@Inject
	private ScheduledExecutorService executor;
	@Inject
	private FlippingConfig config;
	@Inject
	private OfferGraphChartOverlay chartOverlay;

	private Host host;
	/** Read by the refresh task, the wiki fetcher's callback and the overlays: published by a volatile write. */
	private volatile LedgerLiveProvider provider;
	private String providerGame;
	/** The ledger's published snapshot while 2.0 runs (null: stopped); kept across provider rebuilds. */
	private volatile Supplier<LedgerSnapshot> ledger;
	private volatile Function<String, Map<Integer, List<BuyWindow.Buy>>> recentBuys;
	private volatile IntUnaryOperator limitSize;
	private volatile BiFunction<String, Integer, CompletableFuture<LastPrices>> lastPrices;
	private volatile LongSupplier lastPricesChanges;
	private volatile BiFunction<String, Long, CompletableFuture<OldSales>> oldSales;
	private WikiAveragesFetcher averages;
	private ScheduledFuture<?> refreshTask;
	private OfferSetupStripOverlay stripOverlay;
	private SlotStatusOverlay slotOverlay;
	private SessionHudOverlay hudOverlay;
	private FloatingProfitOverlay floatingOverlay;
	private GeSearchOverlay searchOverlay;
	private final SlotWatcher slotWatcher = new SlotWatcher();
	private final KeyListener hotkeys = new Hotkeys();
	private final LiveSnapshotProvider.Listener feedback = new Feedback();
	/** Listeners added through {@link #snapshots()}: moved to each new provider (a game switch makes a new one). */
	private final List<LiveSnapshotProvider.Listener> outside = new java.util.concurrent.CopyOnWriteArrayList<>();
	/** The live snapshots for the surfaces (the 2.0 sidebar): whichever provider is current. */
	private final LiveSnapshotProvider snapshots = new LiveSnapshotProvider()
	{
		@Override
		public LiveSnapshot current()
		{
			return snapshot();
		}

		@Override
		public void addListener(Listener listener)
		{
			outside.add(listener);
			LedgerLiveProvider p = provider;
			if (p != null)
			{
				p.addListener(listener);
			}
		}

		@Override
		public void removeListener(Listener listener)
		{
			outside.remove(listener);
			LedgerLiveProvider p = provider;
			if (p != null)
			{
				p.removeListener(listener);
			}
		}
	};

	// shared with the AWT thread (mouse/keys): written on the client thread
	private volatile OfferContext context;
	/** W4: the Unresolved guess for a sale with a missing buy, added to its [Flip] line. */
	private volatile MissingBuyHint missingBuyHint = MissingBuyHint.NONE;
	private volatile GeClient.Prompt prompt = GeClient.Prompt.NONE;
	private volatile Pending pendingPrice;
	private volatile Pending pendingQuantity;
	private volatile Reprice reprice;
	private volatile ChipResolver.Settings chipSettings = ChipResolver.Settings.builder().build();
	/** The chatbox colours, read on the client thread each tick for the [Flip] lines built on the provider thread. */
	private volatile Palette chatPalette = Palette.LIGHT;
	/** The tracker's session time, copied each tick for the provider's thread (the tracker is client-thread only). */
	private volatile long sessionMs;
	/** Options set by the profile (WP3), replacing the host's default; null: the host's. */
	private volatile LiveOptions optionsOverride;

	// client thread only
	private List<SnapshotBuilder.SlotInput> lastSlots = Collections.emptyList();
	private final SlotView.State[] lastStates = new SlotView.State[8];
	private int tick;
	private final SlotRefresh slotRefresh = new SlotRefresh();

	// ------------------------------------------------------------------ lifecycle

	public void start(Host host)
	{
		this.host = host;
		createProvider(host.game());
		averages = new WikiAveragesFetcher(httpClient, gson, executor, host::wikiSource,
			() -> client.getGameState() == GameState.LOGGED_IN,
			(h1, h6, h24) -> provider().updateAverages(h1, h6, h24));
		averages.start();
		applySettings();

		stripOverlay = new OfferSetupStripOverlay(this, client, tooltipManager);
		slotOverlay = new SlotStatusOverlay(this, client, tooltipManager);
		hudOverlay = new SessionHudOverlay(this, client);
		floatingOverlay = new FloatingProfitOverlay(client);
		searchOverlay = new GeSearchOverlay(this, client, itemManager);
		overlayManager.add(stripOverlay);
		overlayManager.add(slotOverlay);
		overlayManager.add(hudOverlay);
		overlayManager.add(floatingOverlay);
		overlayManager.add(searchOverlay);
		mouseManager.registerMouseListener(stripOverlay);
		mouseManager.registerMouseListener(slotOverlay);
		keyManager.registerKeyListener(hotkeys);
		eventBus.register(this);
		chartOverlay.setLiveLines(chartLines());
		// keeps session time and valuations current between offer events and wiki ticks
		refreshTask = executor.scheduleAtFixedRate(() -> {
			LedgerLiveProvider p = provider;
			if (p != null)
			{
				p.refresh();
			}
		}, 60, 60, TimeUnit.SECONDS);
	}

	public void stop()
	{
		eventBus.unregister(this);
		keyManager.unregisterKeyListener(hotkeys);
		if (stripOverlay != null)
		{
			mouseManager.unregisterMouseListener(stripOverlay);
			mouseManager.unregisterMouseListener(slotOverlay);
			overlayManager.remove(stripOverlay);
			overlayManager.remove(slotOverlay);
			overlayManager.remove(hudOverlay);
			overlayManager.remove(floatingOverlay);
			overlayManager.remove(searchOverlay);
		}
		chartOverlay.setLiveLines(null);
		if (refreshTask != null)
		{
			refreshTask.cancel(false);
			refreshTask = null;
		}
		if (averages != null)
		{
			averages.stop();
			averages = null;
		}
		if (provider != null)
		{
			provider.shutdown();
			provider = null;
		}
		slotWatcher.reset();
		slotRefresh.reset();
		context = null;
		prompt = GeClient.Prompt.NONE;
		pendingPrice = null;
		pendingQuantity = null;
		reprice = null;
		host = null;
	}

	private void createProvider(String game)
	{
		LedgerLiveProvider old = provider;
		if (old != null)
		{
			// a game switch runs on the client thread: don't wait for the old provider's thread
			old.shutdown(false);
		}
		LedgerLiveProvider p = new LedgerLiveProvider();
		providerGame = game;
		p.addListener(feedback);
		outside.forEach(p::addListener);
		p.setLimits(recentBuys, limitSize);
		p.setLastPrices(lastPrices, lastPricesChanges);
		p.setOldSales(oldSales);
		p.setLedger(ledger);
		provider = p;
	}

	private LedgerLiveProvider provider()
	{
		return provider;
	}

	/**
	 * 2.0 started (its ledger's published snapshot, each account's recent buys and the items' buy limits, see
	 * {@link LedgerLiveProvider#setLimits}) or stopped (nulls). Any thread.
	 */
	public void setLedger(Supplier<LedgerSnapshot> ledger, Function<String, Map<Integer, List<BuyWindow.Buy>>> recentBuys,
		IntUnaryOperator limitSize)
	{
		this.ledger = ledger;
		this.recentBuys = recentBuys;
		this.limitSize = limitSize;
		LedgerLiveProvider p = provider;
		if (p != null)
		{
			p.setLimits(recentBuys, limitSize);
			p.setLedger(ledger);
		}
	}

	/** 2.0's lookup of an item's older last prices (see {@link LedgerLiveProvider#setLastPrices}), or null. Any thread. */
	public void setLastPrices(BiFunction<String, Integer, CompletableFuture<LastPrices>> lookup, LongSupplier changes)
	{
		this.lastPrices = lookup;
		this.lastPricesChanges = changes;
		LedgerLiveProvider p = provider;
		if (p != null)
		{
			p.setLastPrices(lookup, changes);
		}
	}

	/** 2.0's sums of a session's old sales (see {@link LedgerLiveProvider#setOldSales}), or null. Any thread. */
	public void setOldSales(BiFunction<String, Long, CompletableFuture<OldSales>> oldSales)
	{
		this.oldSales = oldSales;
		LedgerLiveProvider p = provider;
		if (p != null)
		{
			p.setOldSales(oldSales);
		}
	}

	/** An overlay shows this item: its last prices are looked up when they aren't known. Any thread. */
	void want(int itemId)
	{
		LedgerLiveProvider p = provider;
		if (p != null)
		{
			p.want(itemId);
		}
	}

	/** The chart's live lines and dots by item, or null when they are turned off. */
	private IntFunction<ChartLines> chartLines()
	{
		if (!config.chartLinesEnabled())
		{
			return null;
		}
		IntFunction<ChartLines> lines = ChartLines.source(this::snapshot);
		return itemId ->
		{
			want(itemId);
			return lines.apply(itemId);
		};
	}

	/** The ledger moved: republish the snapshot. Any thread. */
	public void ledgerChanged()
	{
		LedgerLiveProvider p = provider;
		if (p != null)
		{
			p.ledgerChanged();
		}
	}

	// ------------------------------------------------------------------ hooks (client thread)

	/** The history folder was (re)loaded or switched: the account and its slots are pushed again. */
	public void reloadAll()
	{
		if (host == null)
		{
			return;
		}
		if (!Objects.equals(providerGame, host.game()))
		{
			createProvider(host.game());
			applySettings();
		}
		trackerChanged();
	}

	public void onLogin()
	{
		if (host == null)
		{
			return;
		}
		slotWatcher.reset();
		java.util.Arrays.fill(lastStates, null);
		reloadAll();
		String notice = liveOptions().takeInstaMigrationNotice();
		if (notice != null)
		{
			chat(FlipChatFormatter.plainMessage(notice));
		}
	}

	public void onLogout()
	{
		if (provider == null)
		{
			return;
		}
		provider.setAccount(null, 0, null);
		provider.updateSlots(Collections.emptyList());
		lastSlots = Collections.emptyList();
		slotWatcher.reset();
	}

	/** The tracker came, went, or changed its session (restored, seeded, reset): pushed again. Client thread. */
	public void trackerChanged()
	{
		if (host == null || provider == null)
		{
			return;
		}
		pushAccount();
		pushSlots(true);
	}

	/**
	 * The tracker took a GE event of the logged-in account (it screened duplicates, replays and empty slots): the slots
	 * are pushed, a finished sell gets its [Flip] line once the ledger has it, and a buy or sell that
	 * finished while watched is announced.
	 */
	public void onTracked(GeOfferTracker.Result r)
	{
		if (provider == null || host == null || r == null)
		{
			return;
		}
		pushSlots(true);
		TradeRecord t = r.getTrade();
		if (t != null && !t.isBuy() && t.getState() != TradeState.ACTIVE && t.getFilledQty() > 0
			&& r.getStart() != com.flippingutilities.v2.storage.fills.OfferSeen.Start.OVER)
		{
			// (an offer that was over at the first look after a login is mostly one announced before, not collected yet)
			provider.saleFinished(t.getAccount(), t.getId(), t.getItemId(), t.getFilledQty(), t.getSpent(), t.getUpdatedAt());
		}
		if (t != null && config.notifyOfferCompleted() && announcesCompletion(r))
		{
			notifier.notify((t.isBuy() ? "Bought " : "Sold ") + LiveFormat.exact(t.getFilledQty()) + " "
				+ itemManager.getItemComposition(t.getItemId()).getName());
		}
	}

	/**
	 * A buy or sell that completed while watched. The tracker drops duplicate events and the slots the game replays on
	 * login and world hop; an offer that finished while logged out arrives at login and is not news.
	 */
	static boolean announcesCompletion(GeOfferTracker.Result r)
	{
		return r != null && r.isCompletedLive();
	}

	public void onWikiLatest(Map<Integer, WikiItemMargins> latest)
	{
		if (provider != null)
		{
			provider.updateLatest(latest);
		}
	}

	public void onConfigChanged()
	{
		applySettings();
		chartOverlay.setLiveLines(chartLines());
		if (host != null)
		{
			host.refreshSlotSprites();
		}
	}

	/** Value of an option for the sidebar editor's preview ("Press O to set price to ..."). Client thread. */
	public long optionValue(Option option) throws InvalidOptionException
	{
		OfferContext ctx = GeClient.offerContext(client, itemManager, host == null ? -1 : host.highlightedItemId(),
			System.currentTimeMillis());
		if (ctx == null)
		{
			throw new InvalidOptionException("pick an item first");
		}
		return ChipResolver.value(snapshot(), ctx, chipSettings, option.getProperty(), option.getModifier(), option.isQuantityOption());
	}

	private void applySettings()
	{
		SnapshotBuilder.Settings s = SnapshotBuilder.Settings.builder()
			.undercutGp(Math.max(0, config.undercutGp()))
			.undercutPercent(Math.max(0, config.undercutPercent()))
			.build();
		chipSettings = ChipResolver.Settings.builder().snapshot(s).targetMarginPercent(config.targetMarginPercent()).build();
		if (provider != null)
		{
			provider.updateSettings(s);
		}
	}

	private void pushAccount()
	{
		GeOfferTracker t = host.tracker();
		if (t == null)
		{
			provider.setAccount(null, 0, null);
			return;
		}
		sessionMs = t.sessionMs(System.currentTimeMillis());
		provider.setAccount(t.account(), t.sessionStart(), () -> sessionMs);
	}

	private void pushSlots(boolean force)
	{
		if (host == null || provider == null)
		{
			return;
		}
		GeOfferTracker t = host.tracker();
		if (t == null || client.getGameState() != GameState.LOGGED_IN)
		{
			return;
		}
		slotRefresh.rebuilt();
		List<SnapshotBuilder.SlotInput> slots = GeClient.slots(client, itemManager, t);
		if (force || !slots.equals(lastSlots))
		{
			lastSlots = slots;
			provider.updateSlots(slots);
		}
	}

	// ------------------------------------------------------------------ events (client thread)

	@Subscribe
	public void onGameTick(GameTick tick)
	{
		if (host == null)
		{
			return;
		}
		chatPalette = Palette.chatbox(client);
		refreshSetup();
		GeOfferTracker tracked = host.tracker();
		if (tracked == null)
		{
			return;
		}
		sessionMs = tracked.sessionMs(System.currentTimeMillis());
		// the slots only change with GE events (and the tracker's updates after them), not every tick
		if (slotRefresh.due())
		{
			pushSlots(false);
		}
		if (++this.tick % 2 != 0)
		{
			return;
		}
		LiveSnapshot snap = snapshot();
		long now = System.currentTimeMillis();
		long idle = idleMs();
		boolean changed = false;
		for (int i = 0; i < 8 && i < snap.getSlots().size(); i++)
		{
			SlotView.State st = snap.slot(i).state(now, idle);
			if (st != lastStates[i])
			{
				lastStates[i] = st;
				changed = true;
			}
		}
		if (changed)
		{
			host.refreshSlotSprites();
		}
		for (SlotWatcher.Event e : slotWatcher.update(snap, now, idle))
		{
			announce(e, now);
		}
	}

	private void announce(SlotWatcher.Event e, long now)
	{
		switch (e.getKind())
		{
			case IDLE:
				if (config.chatIdleLines())
				{
					chat(FlipChatFormatter.plainMessage(FlipChatFormatter.idleText(e.getSlot(), now)));
				}
				if (config.notifySlotIdle())
				{
					notifier.notify(e.getItemName() + " has had no fill for " + config.tradeStagnationTime() + " minutes");
				}
				break;
			case OUTBID:
				if (config.notifyOutbid())
				{
					SlotView s = e.getSlot();
					notifier.notify(e.getItemName() + " was outbid: wiki " + (s.isBuy() ? "buy " : "sell ")
						+ LiveFormat.gp(s.getMarketPrice()) + (s.isBuy() ? ", you bid " : ", you list ") + LiveFormat.gp(s.getListedPrice()));
				}
				break;
			case LIMIT_RESET:
				if (config.chatLimitResetLines())
				{
					// the snapshot has no name for an item bought in 2.0 only
					String name = e.getItemName() != null ? e.getItemName() : itemManager.getItemComposition(e.getItemId()).getName();
					chat(FlipChatFormatter.plainMessage(FlipChatFormatter.limitResetText(name, e.getAvailable())));
				}
				break;
		}
	}

	@Subscribe
	public void onGrandExchangeOfferChanged(GrandExchangeOfferChanged event)
	{
		// read on the next tick, once every handler (the 1.x pipeline, slot timers) has seen the event
		slotRefresh.markDirty();
	}

	/** The offer setup's varps/varbits: item, price, quantity, slot. */
	@Subscribe
	public void onVarbitChanged(VarbitChanged event)
	{
		int varbit = event.getVarbitId();
		int varp = event.getVarpId();
		if (varbit == VarbitID.GE_NEWOFFER_QUANTITY || varbit == VarbitID.GE_SELECTEDSLOT
			|| (varbit == -1 && (varp == VarPlayerID.TRADINGPOST_SEARCH || varp == VarPlayerID.GE_NEWOFFER_PRICE)))
		{
			refreshSetup();
		}
	}

	/** The setup panel was (re)built: buy or sell, opened or switched. */
	@Subscribe
	public void onScriptPostFired(ScriptPostFired event)
	{
		if (event.getScriptId() == ScriptID.GE_OFFERS_SETUP_BUILD)
		{
			refreshSetup();
		}
	}

	/**
	 * Tracks the offer being set up for the strip and the option hotkeys (which work with the strip hidden), on the
	 * events that change it and each tick (coins, time). Client thread.
	 */
	private void refreshSetup()
	{
		if (host == null)
		{
			return;
		}
		if (client.getGameState() != GameState.LOGGED_IN || !GeClient.setupOpen(client))
		{
			onSetupClosed();
			return;
		}
		GeClient.Prompt p = GeClient.prompt(client);
		OfferContext ctx = GeClient.offerContext(client, itemManager, -1, System.currentTimeMillis());
		if (ctx != null)
		{
			onSetupFrame(ctx, p);
		}
	}

	@Subscribe
	public void onVarClientIntChanged(VarClientIntChanged event)
	{
		if (event.getIndex() != VarClientID.MESLAYERMODE)
		{
			return;
		}
		// the prompt's text is set by the script right after the mode changes
		clientThread.invokeLater(() -> {
			GeClient.Prompt p = GeClient.prompt(client);
			prompt = p;
			if (p == GeClient.Prompt.NONE)
			{
				return;
			}
			OfferContext ctx = GeClient.offerContext(client, itemManager, -1, System.currentTimeMillis());
			context = ctx;
			if (ctx == null)
			{
				return;
			}
			// the user clicked a chip or Re-price earlier and has now opened this prompt themselves: type it in
			Pending pending = p == GeClient.Prompt.PRICE ? pendingPrice : pendingQuantity;
			if (pending == null)
			{
				pending = repricePending(ctx, p);
			}
			if (pending != null && pending.getItemId() == ctx.getItemId())
			{
				GeClient.setPromptValue(client, pending.getValue());
			}
			if (p == GeClient.Prompt.PRICE)
			{
				pendingPrice = null;
				Reprice r = reprice;
				if (r != null && r.getSlot() == ctx.getSlot())
				{
					reprice = null;
				}
			}
			else
			{
				pendingQuantity = null;
			}
		});
	}

	/** The undercut price for a slot whose Re-price was clicked, once its price prompt opens. */
	private Pending repricePending(OfferContext ctx, GeClient.Prompt p)
	{
		Reprice r = reprice;
		if (p != GeClient.Prompt.PRICE || r == null || r.getSlot() != ctx.getSlot() || r.getItemId() != ctx.getItemId())
		{
			return null;
		}
		try
		{
			long v = ChipResolver.value(snapshot(), ctx, chipSettings, Option.UNDERCUT, "+0", false);
			return new Pending(ctx.getItemId(), Option.UNDERCUT, v);
		}
		catch (InvalidOptionException e)
		{
			return null;
		}
	}

	// ------------------------------------------------------------------ state for the overlays

	/**
	 * The live snapshots as a provider that stays valid across game switches (each makes a new
	 * {@link LedgerLiveProvider}): {@code current()} is the current provider's, listeners move with it.
	 */
	public LiveSnapshotProvider snapshots()
	{
		return snapshots;
	}

	public LiveSnapshot snapshot()
	{
		LedgerLiveProvider a = provider;
		return a == null ? LiveSnapshot.EMPTY : a.current();
	}

	FlippingConfig config()
	{
		return config;
	}

	Host host()
	{
		return host;
	}

	ChipResolver.Settings chipSettings()
	{
		return chipSettings;
	}

	public long idleMs()
	{
		return Math.max(1, config.tradeStagnationTime()) * 60_000L;
	}

	List<Option> options()
	{
		Host h = host;
		return h == null ? Collections.emptyList() : liveOptions().options();
	}

	/** The options for chips and hotkeys from now on (the profile's); null goes back to the host's default. */
	public void setOptions(LiveOptions options)
	{
		this.optionsOverride = options;
	}

	private LiveOptions liveOptions()
	{
		LiveOptions o = optionsOverride;
		Host h = host;
		return o != null ? o : h == null ? LiveOptions.NONE : h.options();
	}

	/** The offer setup shows (client thread, from {@link #refreshSetup}). */
	private void onSetupFrame(OfferContext ctx, GeClient.Prompt p)
	{
		OfferContext before = context;
		if (before != null && (before.getItemId() != ctx.getItemId() || before.isBuy() != ctx.isBuy()))
		{
			pendingPrice = null;
			pendingQuantity = null;
		}
		context = ctx;
		prompt = p;
		want(ctx.getItemId());
	}

	/** The offer setup is not showing (client thread, from {@link #refreshSetup}). */
	private void onSetupClosed()
	{
		if (context != null)
		{
			context = null;
			pendingPrice = null;
			pendingQuantity = null;
		}
		prompt = GeClient.Prompt.NONE;
	}

	/** The offer being set up, or null (any thread). */
	OfferContext context()
	{
		return context;
	}

	/** The GE prompt open over the offer setup (any thread). */
	GeClient.Prompt prompt()
	{
		return prompt;
	}

	Pending pending(boolean quantity)
	{
		return quantity ? pendingQuantity : pendingPrice;
	}

	/** The chip to highlight: a queued click, else the undercut after a Re-price or on an outbid slot. */
	String preselectFor(OfferContext ctx)
	{
		Pending p = pendingPrice;
		if (p != null && p.getItemId() == ctx.getItemId())
		{
			return p.getProperty();
		}
		Reprice r = reprice;
		if (r != null && r.getSlot() == ctx.getSlot() && r.getItemId() == ctx.getItemId())
		{
			return Option.UNDERCUT;
		}
		if (ctx.getSlot() >= 0)
		{
			SlotView v = snapshot().slot(ctx.getSlot());
			if (v.getItemId() == ctx.getItemId() && v.state(ctx.getNowMs(), idleMs()) == SlotView.State.OUTBID)
			{
				return Option.UNDERCUT;
			}
		}
		return null;
	}

	/** A chip was clicked (AWT thread). In the prompt it types the value; on the panel it queues it. */
	void onChipClicked(Chip chip, boolean inPrompt)
	{
		OfferContext ctx = context;
		if (ctx == null || !chip.enabled())
		{
			return;
		}
		if (inPrompt)
		{
			long value = chip.getValue();
			clientThread.invoke(() -> GeClient.setPromptValue(client, value));
			usedOption(chip);
			return;
		}
		Pending p = new Pending(ctx.getItemId(), chip.getProperty(), chip.getValue());
		if (chip.isQuantity())
		{
			pendingQuantity = p;
		}
		else
		{
			pendingPrice = p;
		}
	}

	private void usedOption(Chip chip)
	{
		Host h = host;
		if (h == null)
		{
			return;
		}
		for (Option o : liveOptions().options())
		{
			if (o.isQuantityOption() == chip.isQuantity() && chip.getProperty().equals(o.getProperty())
				&& Objects.equals(chip.getModifier(), o.getModifier()))
			{
				h.onOptionUsed(o);
				return;
			}
		}
	}

	boolean isArmed(int slot, int itemId)
	{
		Reprice r = reprice;
		return r != null && r.getSlot() == slot && r.getItemId() == itemId;
	}

	/** The Re-price tag was clicked (AWT thread): only marks the slot, the user opens Modify offer themselves. */
	void toggleReprice(int slot, int itemId)
	{
		reprice = isArmed(slot, itemId) ? null : new Reprice(slot, itemId);
	}

	/** The v2 state of a slot for the border sprites, or null when the snapshot doesn't know that offer yet. */
	public SlotView.State slotState(int slot, int itemId)
	{
		if (!config.slotStatusEnabled())
		{
			return null;
		}
		SlotView v = snapshot().slot(slot);
		if (v.getItemId() != itemId)
		{
			return null;
		}
		SlotView.State s = v.state(System.currentTimeMillis(), idleMs());
		return s == SlotView.State.EMPTY || s == SlotView.State.UNKNOWN ? null : s;
	}

	public void chat(String formatted)
	{
		chatMessageManager.queue(QueuedMessage.builder()
			.type(ChatMessageType.GAMEMESSAGE)
			.runeLiteFormattedMessage(formatted)
			.build());
	}

	// ------------------------------------------------------------------ hotkeys

	/**
	 * Option hotkeys while a GE price/quantity prompt is open (and only then, so normal typing is never eaten). The
	 * key press is the user's own; we type the option's value into the prompt they opened and they press Enter.
	 */
	private final class Hotkeys implements KeyListener
	{
		private boolean swallowTyped;

		@Override
		public void keyTyped(KeyEvent e)
		{
			if (swallowTyped)
			{
				e.consume();
				swallowTyped = false;
			}
		}

		@Override
		public void keyPressed(KeyEvent e)
		{
			GeClient.Prompt p = prompt;
			OfferContext ctx = context;
			if (p == GeClient.Prompt.NONE || ctx == null)
			{
				return;
			}
			Hotkey key = Hotkey.of(e);
			if (key == null)
			{
				return;
			}
			boolean quantity = p == GeClient.Prompt.QUANTITY;
			Option option = null;
			for (Option o : options())
			{
				if (o.isQuantityOption() == quantity && key.equals(o.hotkey()))
				{
					option = o;
					break;
				}
			}
			if (option == null)
			{
				return;
			}
			e.consume();
			swallowTyped = true;
			try
			{
				long value = ChipResolver.value(snapshot(), ctx, chipSettings, option.getProperty(), option.getModifier(), quantity);
				Option used = option;
				clientThread.invoke(() -> {
					if (GeClient.setPromptValue(client, value) && host != null)
					{
						host.onOptionUsed(used);
					}
				});
			}
			catch (InvalidOptionException ex)
			{
				// say why instead of silently doing nothing (1.x swallowed this)
				chat(FlipChatFormatter.plainMessage(key.label() + " (" + Option.displayName(option.getProperty()) + "): " + ex.getMessage()));
			}
		}

		@Override
		public void keyReleased(KeyEvent e)
		{
		}
	}

	// ------------------------------------------------------------------ completion feedback (provider thread)

	/** W4 hook: adds the Unresolved guess to [Flip] lines of sales with a missing buy. */
	public void setMissingBuyHint(MissingBuyHint hint)
	{
		this.missingBuyHint = hint == null ? MissingBuyHint.NONE : hint;
	}

	private String safeHint(SaleResult sale)
	{
		try
		{
			return missingBuyHint.hint(sale);
		}
		catch (RuntimeException e)
		{
			return null;
		}
	}

	private final class Feedback implements LiveSnapshotProvider.Listener
	{
		@Override
		public void onSalesFinished(LiveSnapshot snap, List<SaleResult> sales)
		{
			for (SaleResult sale : sales)
			{
				Position p = snap.position(sale.getItemId());
				String name = p == null || p.getItemName() == null ? String.valueOf(sale.getItemId()) : p.getItemName();
				if (config.chatFlipLines())
				{
					String hint = sale.getUnmatchedQty() > 0 ? safeHint(sale) : null;
					chat(FlipChatFormatter.flipMessage(name, sale, snap.getSession().getProfit(), hint, chatPalette));
				}
				FloatingProfitOverlay f = floatingOverlay;
				if (config.floatingProfitEnabled() && f != null && sale.getMatchedQty() > 0)
				{
					f.add(LiveFormat.signedGp(sale.getProfit()), sale.getProfit() >= 0 ? StripRenderer.PROFIT : StripRenderer.LOSS);
				}
			}
		}
	}
}
