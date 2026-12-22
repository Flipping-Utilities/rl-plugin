package com.flippingutilities.v2.ingame;

import com.flippingutilities.ui.widgets.TimeSeriesChart;
import com.flippingutilities.utilities.Constants;
import com.flippingutilities.v2.live.GeEvent;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.LimitWindow;
import com.flippingutilities.v2.live.SessionState;
import com.flippingutilities.v2.live.TrackedSlot;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.live.SnapshotBuilder;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static net.runelite.api.GrandExchangeOfferState.CANCELLED_SELL;
import static net.runelite.api.GrandExchangeOfferState.SELLING;
import static net.runelite.api.GrandExchangeOfferState.SOLD;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class LiveLoopPartsTest
{
	static final long NOW = W11Fixtures.NOW;
	static final long MIN = 60_000;
	static final long IDLE = 15 * MIN;
	static final int WHIP = 4151;

	static LiveSnapshot oneSlot(long listed, long lastActivity, long low, long high, Map<Integer, LimitInfo> limits)
	{
		Map<Integer, MarketPrices> market = Collections.singletonMap(WHIP, W11Fixtures.market(WHIP, low, high, 60, 1000));
		SnapshotBuilder.SlotInput slot = SnapshotBuilder.SlotInput.builder().index(0).itemId(WHIP).itemName("Abyssal whip")
			.buy(false).phase(SlotView.Phase.ACTIVE).listedPrice(listed).filledQty(0).totalQty(5).lastActivityAt(lastActivity).build();
		return SnapshotBuilder.build(1, NOW, SnapshotBuilder.Inputs.builder().accountId("a")
			.slots(Collections.singletonList(slot)).market(market).limits(limits).build());
	}

	@Test
	public void watcherFiresOnceWhenASlotGoesIdleOrOutbid()
	{
		SlotWatcher w = new SlotWatcher();
		// first sight: already idle, no line (logging in must not flood the chat)
		assertTrue(w.update(oneSlot(1_730_000, NOW - 20 * MIN, 1_700_000, 1_730_000, null), NOW, IDLE).isEmpty());

		SlotWatcher fresh = new SlotWatcher();
		LiveSnapshot active = oneSlot(1_730_000, NOW - 5 * MIN, 1_700_000, 1_730_000, null);
		assertTrue(fresh.update(active, NOW, IDLE).isEmpty());
		List<SlotWatcher.Event> idle = fresh.update(active, NOW + 11 * MIN, IDLE);
		assertEquals(1, idle.size());
		assertEquals(SlotWatcher.Kind.IDLE, idle.get(0).getKind());
		assertTrue("once", fresh.update(active, NOW + 12 * MIN, IDLE).isEmpty());

		// the wiki moves below the listed sell price: outbid
		LiveSnapshot outbid = oneSlot(1_730_000, NOW - 5 * MIN, 1_700_000, 1_720_000, null);
		List<SlotWatcher.Event> ob = new SlotWatcher().update(active, NOW, IDLE);
		SlotWatcher w2 = new SlotWatcher();
		w2.update(active, NOW, IDLE);
		ob = w2.update(outbid, NOW, IDLE);
		assertEquals(1, ob.size());
		assertEquals(SlotWatcher.Kind.OUTBID, ob.get(0).getKind());

		// modifying the offer (new price) re-arms without firing
		assertTrue(w2.update(oneSlot(1_719_999, NOW, 1_700_000, 1_720_000, null), NOW, IDLE).isEmpty());
	}

	@Test
	public void watcherAnnouncesEachLimitResetOnce()
	{
		Map<Integer, LimitInfo> limits = new HashMap<>();
		limits.put(WHIP, new LimitInfo(WHIP, 70, 70, NOW + MIN));
		SlotWatcher w = new SlotWatcher();
		assertTrue(w.update(oneSlot(1_730_000, NOW, 1_700_000, 1_730_000, limits), NOW, IDLE).isEmpty());
		// the limit drops out of the snapshot after its reset; the watcher still remembers it
		List<SlotWatcher.Event> e = w.update(oneSlot(1_730_000, NOW, 1_700_000, 1_730_000, null), NOW + 2 * MIN, IDLE);
		assertEquals(1, e.size());
		assertEquals(SlotWatcher.Kind.LIMIT_RESET, e.get(0).getKind());
		assertEquals(70, e.get(0).getAvailable());
		assertTrue(w.update(oneSlot(1_730_000, NOW, 1_700_000, 1_730_000, null), NOW + 3 * MIN, IDLE).isEmpty());
	}

	@Test
	public void searchLineShowsMarginLimitAndLastFlip()
	{
		LiveSnapshot snap = W11Fixtures.snapshot();
		List<SearchLine.Part> ags = SearchLine.parts(snap, W11Fixtures.AGS, 8, NOW);
		assertEquals("15.21M - 304,200 tax - 14.81M", "margin +95.8K · 5 left", SearchLine.text(ags));
		List<SearchLine.Part> rapier = SearchLine.parts(snap, W11Fixtures.RAPIER, 8, NOW);
		assertTrue(SearchLine.text(rapier), SearchLine.text(rapier).endsWith("8 left · last +1.01M"));
		assertTrue(SearchLine.parts(snap, 2, 0, NOW).isEmpty());
	}

	@Test
	public void chartLinesForAHeldItem()
	{
		ChartLines lines = ChartLines.of(W11Fixtures.snapshot(), W11Fixtures.AGS);
		assertEquals(2, lines.getLines().size());
		TimeSeriesChart.ReferenceLine avg = lines.getLines().get(0);
		assertEquals("Avg cost", avg.getLabel());
		assertEquals(44_000_000L / 3, avg.getPrice(), 1);
		assertEquals("Break-even", lines.getLines().get(1).getLabel());
		assertEquals(2, lines.getDots().size());
		assertTrue(lines.getDots().stream().allMatch(TimeSeriesChart.FillDot::isBuy));
		assertEquals(ChartLines.NONE, ChartLines.of(W11Fixtures.snapshot(), 2));
		assertTrue("sold out: no lines, still dots", ChartLines.of(W11Fixtures.snapshot(), W11Fixtures.RAPIER).getLines().isEmpty());
	}

	@Test
	public void promptKindFromModeAndText()
	{
		assertEquals(GeClient.Prompt.PRICE, GeClient.promptOf(Constants.MESLAYER_MODE_LONG_INPUT, "anything"));
		assertEquals(GeClient.Prompt.QUANTITY, GeClient.promptOf(Constants.MESLAYER_MODE_INT_INPUT, "How many do you wish to buy?"));
		assertEquals("old clients priced in the int mode", GeClient.Prompt.PRICE,
			GeClient.promptOf(Constants.MESLAYER_MODE_INT_INPUT, "Set a price for each item:"));
		assertEquals(GeClient.Prompt.NONE, GeClient.promptOf(0, ""));
	}

	@Test
	public void slotTooltipJoinsColouredLines()
	{
		String t = SlotStatusOverlay.tooltipText(Arrays.asList(
			new SlotTooltipText.Line("A", java.awt.Color.RED), new SlotTooltipText.Line("B", java.awt.Color.WHITE)));
		assertEquals("<col=ff0000>A</col></br><col=ffffff>B</col>", t);
	}

	@Test
	public void slotsAreReadAfterAGeEventOrAsAFallback()
	{
		SlotRefresh r = new SlotRefresh();
		assertTrue("read once at start", r.due());
		r.rebuilt();
		for (int i = 1; i < SlotRefresh.FALLBACK_TICKS; i++)
		{
			assertFalse("quiet ticks don't re-read", r.due());
		}
		assertTrue("fallback", r.due());
		r.rebuilt();
		r.markDirty();
		assertTrue("the tick after a GE event", r.due());
		r.rebuilt();
		assertFalse(r.due());
	}

	@Test
	public void chipsResolveOnlyWhenAnInputChanges()
	{
		ChipCache cache = new ChipCache();
		LiveSnapshot snap = W11Fixtures.snapshot();
		OfferContext ctx = InGamePreview.context(false);
		List<com.flippingutilities.model.Option> options = new java.util.concurrent.CopyOnWriteArrayList<>(W11Fixtures.options());
		ChipResolver.Settings settings = ChipResolver.Settings.builder().build();

		ChipResolver.ChipSet first = cache.chipSet(snap, ctx, options, settings, null);
		assertSame("every frame of a still setup reuses it", first, cache.chipSet(snap, ctx, options, settings, null));
		assertEquals(1, cache.resolved);

		cache.chipSet(snap, ctx, options, settings, com.flippingutilities.model.Option.UNDERCUT);
		assertEquals("preselection", 2, cache.resolved);
		options.get(0).setModifier("-5");
		cache.chipSet(snap, ctx, options, settings, com.flippingutilities.model.Option.UNDERCUT);
		assertEquals("an option edited in place", 3, cache.resolved);
		cache.chipSet(snap, ctx.toBuilder().build(), options, settings, com.flippingutilities.model.Option.UNDERCUT);
		assertEquals("a new context", 4, cache.resolved);
		cache.chipSet(W11Fixtures.snapshot(), ctx, options, settings, com.flippingutilities.model.Option.UNDERCUT);
		assertEquals("a new snapshot", 5, cache.resolved);

		ChipResolver.Outcome queued = cache.outcome(snap, ctx, 15_000_000L, null);
		assertSame(queued, cache.outcome(snap, ctx, 15_000_000L, null));
		assertEquals(ChipResolver.outcome(snap, ctx.toBuilder().price(15_000_000L).build()), queued);
	}

	@Test
	public void onlyLiveCompletionsAreAnnounced()
	{
		java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(NOW);
		java.util.concurrent.atomic.AtomicInteger ids = new java.util.concurrent.atomic.AtomicInteger();
		GeOfferTracker t = new GeOfferTracker("acc", SessionState.EMPTY, clock::get, () -> "t" + ids.incrementAndGet());
		assertFalse("placed", LiveLoop.announcesCompletion(t.observe(sell(0, SELLING, 0, 1), false)));
		assertFalse("a fill is not a completion", LiveLoop.announcesCompletion(t.observe(sell(0, SELLING, 2, 2), false)));
		assertTrue(LiveLoop.announcesCompletion(t.observe(sell(0, SOLD, 5, 3), false)));

		assertFalse("cancelled", LiveLoop.announcesCompletion(t.observe(sell(1, SELLING, 1, 10), false)));
		assertFalse("cancelled", LiveLoop.announcesCompletion(t.observe(sell(1, CANCELLED_SELL, 1, 11), false)));

		assertFalse("finished while logged out, replayed at login",
			LiveLoop.announcesCompletion(t.observe(sell(2, SOLD, 5, 20), true)));
		assertFalse(LiveLoop.announcesCompletion(null));
	}

	static GeEvent sell(int slot, net.runelite.api.GrandExchangeOfferState state, long filled, int tick)
	{
		return new GeEvent(slot, WHIP, state, filled, 5, 1_700_000, filled * 1_700_000, tick);
	}

	/**
	 * The slot's trade id (what "profit so far" looks up) is the tracker's only while its order is the one in the
	 * slot: after a cancel and a re-list there, the new order isn't the cancelled one until the tracker sees it.
	 */
	@Test
	public void aSlotTakesTheTrackedIdOnlyForTheSameOrder()
	{
		TrackedSlot cancelled = TrackedSlot.builder().index(2).id("old").itemId(WHIP).buy(false).totalQty(10)
			.listedPrice(1_700_000).firstSeenAt(NOW).filledQty(4).spent(4 * 1_700_000).state(CANCELLED_SELL)
			.lastActivityAt(NOW - MIN).build();
		GeEvent relisted = new GeEvent(2, WHIP, SELLING, 0, 6, 1_650_000, 0, 5);
		SnapshotBuilder.SlotInput in = GeClient.slotInput(relisted, "Abyssal whip", cancelled);
		assertEquals(null, in.getTradeId());
		assertEquals(null, in.getLastActivityAt());

		TrackedSlot running = cancelled.toBuilder().id("new").totalQty(6).filledQty(2).spent(2 * 1_650_000)
			.listedPrice(1_650_000).state(SELLING).build();
		SnapshotBuilder.SlotInput same = GeClient.slotInput(new GeEvent(2, WHIP, SELLING, 3, 6, 1_650_000, 3 * 1_650_000, 9),
			"Abyssal whip", running);
		assertEquals("new", same.getTradeId());
		assertEquals(Long.valueOf(NOW - MIN), same.getLastActivityAt());
		assertEquals(SlotView.Phase.ACTIVE, same.getPhase());

		Map<Integer, LimitInfo> limits = GeClient.limits(Collections.singletonMap(WHIP, new LimitWindow(30, NOW + MIN)), id -> 70);
		assertEquals(new LimitInfo(WHIP, 70, 30, NOW + MIN), limits.get(WHIP));
	}
}
