package com.flippingutilities.v2.ingame;

import com.flippingutilities.FlippingConfig;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.model.Option;
import com.flippingutilities.model.PartialOffer;
import com.flippingutilities.ui.widgets.OfferGraphChartOverlay;
import com.flippingutilities.utilities.InvalidOptionException;
import com.flippingutilities.utilities.WikiDataSource;
import com.flippingutilities.utilities.WikiItemMargins;
import com.flippingutilities.v2.live.LiveFormat;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.LiveSnapshotProvider;
import com.flippingutilities.v2.live.Position;
import com.flippingutilities.v2.live.SaleResult;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.live.SnapshotBuilder;
import com.flippingutilities.v2.live.V1LiveSnapshotAdapter;
import com.flippingutilities.v2.live.WikiAveragesFetcher;
import com.google.gson.Gson;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.GrandExchangeOfferState;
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
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * The 2.0 live loop in the game: keeps the {@link LiveSnapshot} fed from the v1 data (through
 * {@link V1LiveSnapshotAdapter}; the W2 ledger replaces it behind {@link LiveSnapshotProvider}) and drives every
 * in-game surface from it: the offer setup strip and hotkeys, the GE slot status, the session HUD, the [Flip] chat
 * lines and notifications, the search line, the chart lines and the floating profit.
 * <p>
 * Threading: hooks run on the client thread and only copy references into the adapter; the replay runs on the
 * adapter's own thread; overlays read the published snapshot (one volatile read, O(1) lookups). Mouse and key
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
		String loggedInAccount();

		/** Every account's data by display name (the map may be live; only read on the client thread). */
		Map<String, AccountData> accounts();

		/** Recipe-consumed parts of an account's offers, per item. */
		Function<Integer, Map<String, PartialOffer>> partialsFor(AccountData account);

		List<Option> options();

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

		/** The one-time notice about migrated insta options, or null; clears it. */
		String takeInstaMigrationNotice();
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
	private volatile V1LiveSnapshotAdapter adapter;
	private String adapterGame;
	/** The ledger over the 1.x replay for upgraded accounts (W3); kept across adapter rebuilds. */
	private volatile V1LiveSnapshotAdapter.Overlay overlay;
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

	// shared with the AWT thread (mouse/keys): written on the client thread
	private volatile OfferContext context;
	/** W4: the Unresolved guess for a sale with a missing buy, added to its [Flip] line. */
	private volatile MissingBuyHint missingBuyHint = MissingBuyHint.NONE;
	private volatile GeClient.Prompt prompt = GeClient.Prompt.NONE;
	private volatile Pending pendingPrice;
	private volatile Pending pendingQuantity;
	private volatile Reprice reprice;
	private volatile ChipResolver.Settings chipSettings = ChipResolver.Settings.builder().build();
	/** The chatbox colours, read on the client thread each tick for the [Flip] lines built on the adapter thread. */
	private volatile Palette chatPalette = Palette.LIGHT;

	// client thread only
	private List<SnapshotBuilder.SlotInput> lastSlots = Collections.emptyList();
	private final SlotView.State[] lastStates = new SlotView.State[8];
	private int tick;
	private final SlotRefresh slotRefresh = new SlotRefresh();

	// ------------------------------------------------------------------ lifecycle

	public void start(Host host)
	{
		this.host = host;
		createAdapter(host.game());
		averages = new WikiAveragesFetcher(httpClient, gson, executor, host::wikiSource,
			() -> client.getGameState() == GameState.LOGGED_IN,
			(h1, h6, h24) -> adapter().updateAverages(h1, h6, h24));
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
		chartOverlay.setLiveLines(config.chartLinesEnabled() ? itemId -> ChartLines.of(snapshot(), itemId) : null);
		// keeps "logged in" time and valuations current between offer events and wiki ticks
		refreshTask = executor.scheduleAtFixedRate(() -> {
			V1LiveSnapshotAdapter a = adapter;
			if (a != null)
			{
				a.refresh();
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
		if (adapter != null)
		{
			adapter.shutdown();
			adapter = null;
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

	private void createAdapter(String game)
	{
		V1LiveSnapshotAdapter old = adapter;
		if (old != null)
		{
			// a game switch runs on the client thread: don't wait for the old replay thread
			old.shutdown(false);
		}
		V1LiveSnapshotAdapter a = new V1LiveSnapshotAdapter(game);
		adapterGame = game;
		a.addListener(feedback);
		if (overlay != null)
		{
			a.setOverlay(overlay);
		}
		adapter = a;
	}

	private V1LiveSnapshotAdapter adapter()
	{
		return adapter;
	}

	/** 2.0 started (an overlay) or stopped (null). Any thread. */
	public void setOverlay(V1LiveSnapshotAdapter.Overlay overlay)
	{
		this.overlay = overlay;
		V1LiveSnapshotAdapter a = adapter;
		if (a != null)
		{
			a.setOverlay(overlay);
		}
	}

	/** The ledger moved: republish the snapshot. Any thread. */
	public void ledgerChanged()
	{
		V1LiveSnapshotAdapter a = adapter;
		if (a != null)
		{
			a.refresh();
		}
	}

	// ------------------------------------------------------------------ hooks (client thread)

	/** Every account's history changed (data loaded, another client saved, history switched). */
	public void reloadAll()
	{
		if (host == null)
		{
			return;
		}
		if (!Objects.equals(adapterGame, host.game()))
		{
			createAdapter(host.game());
			applySettings();
		}
		adapter.replaceAll(GeClient.histories(host.accounts(), host::partialsFor));
		pushAccount();
		pushSlotsAndLimits(true);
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
		String notice = host.takeInstaMigrationNotice();
		if (notice != null)
		{
			chat(FlipChatFormatter.plainMessage(notice));
		}
	}

	public void onLogout()
	{
		if (adapter == null)
		{
			return;
		}
		adapter.setAccount(null, 0, null);
		adapter.updateSlots(Collections.emptyList());
		lastSlots = Collections.emptyList();
		slotWatcher.reset();
	}

	/**
	 * An offer event updated one item of the logged-in account.
	 *
	 * @param screened the GE event as the 1.x pipeline screened it (duplicates and replays already dropped)
	 */
	public void onTradeUpdated(String accountName, FlippingItem item, OfferEvent screened)
	{
		if (adapter == null || host == null || item == null)
		{
			return;
		}
		AccountData account = host.accounts().get(accountName);
		Map<String, PartialOffer> partials = account == null ? null : host.partialsFor(account).apply(item.getItemId());
		adapter.updateItem(GeClient.history(accountName, item, partials), true);
		pushSlotsAndLimits(true);
		if (config.notifyOfferCompleted() && announcesCompletion(screened))
		{
			notifier.notify((screened.getState() == GrandExchangeOfferState.BOUGHT ? "Bought " : "Sold ")
				+ LiveFormat.exact(screened.getCurrentQuantityInTrade()) + " " + itemManager.getItemComposition(screened.getItemId()).getName());
		}
	}

	/**
	 * A finished buy or sell seen live. The 1.x screening already drops the duplicate events and the slots the game
	 * replays on login and world hop that it has seen before; an offer that finished while logged out arrives at
	 * login ({@code beforeLogin}) and is not news.
	 */
	static boolean announcesCompletion(OfferEvent screened)
	{
		return screened != null && !screened.isBeforeLogin()
			&& (screened.getState() == GrandExchangeOfferState.BOUGHT || screened.getState() == GrandExchangeOfferState.SOLD);
	}

	public void onWikiLatest(Map<Integer, WikiItemMargins> latest)
	{
		if (adapter != null)
		{
			adapter.updateLatest(latest);
		}
	}

	public void onConfigChanged()
	{
		applySettings();
		chartOverlay.setLiveLines(config.chartLinesEnabled() ? itemId -> ChartLines.of(snapshot(), itemId) : null);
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
		if (adapter != null)
		{
			adapter.updateSettings(s);
		}
	}

	private void pushAccount()
	{
		String name = host.loggedInAccount();
		AccountData account = name == null ? null : host.accounts().get(name);
		if (account == null)
		{
			adapter.setAccount(null, 0, null);
			return;
		}
		long sessionStart = account.getSessionStartTime() == null ? System.currentTimeMillis() : account.getSessionStartTime().toEpochMilli();
		adapter.setAccount(name, sessionStart, account::getAccumulatedSessionTimeMillis);
	}

	private void pushSlotsAndLimits(boolean force)
	{
		if (host == null || adapter == null)
		{
			return;
		}
		String name = host.loggedInAccount();
		AccountData account = name == null ? null : host.accounts().get(name);
		if (account == null || client.getGameState() != GameState.LOGGED_IN)
		{
			return;
		}
		slotRefresh.rebuilt();
		List<SnapshotBuilder.SlotInput> slots = GeClient.slots(client, itemManager, account);
		if (force || !slots.equals(lastSlots))
		{
			lastSlots = slots;
			adapter.updateSlots(slots);
		}
		if (force)
		{
			adapter.updateLimits(GeClient.limits(account, System.currentTimeMillis()));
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
		if (host.loggedInAccount() == null)
		{
			return;
		}
		// the slots only change with GE events (and the pipeline's updates after them), not every tick
		if (slotRefresh.due())
		{
			pushSlotsAndLimits(false);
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

	public LiveSnapshot snapshot()
	{
		V1LiveSnapshotAdapter a = adapter;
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
		return h == null ? Collections.emptyList() : h.options();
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
		for (Option o : h.options())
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

	// ------------------------------------------------------------------ completion feedback (adapter thread)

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
				String name = p == null ? String.valueOf(sale.getItemId()) : p.getItemName();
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
