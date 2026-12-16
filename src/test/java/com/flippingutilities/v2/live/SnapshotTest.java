package com.flippingutilities.v2.live;

import com.flippingutilities.flips.ComputedFlip;
import com.flippingutilities.flips.FlipAlgorithm;
import com.flippingutilities.flips.FlipCalculator;
import com.flippingutilities.flips.FlipReport;
import com.flippingutilities.flips.UnmatchedSale;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.sync.Trade;
import com.flippingutilities.utilities.WikiItemMargins;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SnapshotTest
{
	static final long NOW = LiveMathTest.NOW;
	static final int AGS = 11802;
	static final String ACC = "Novitas";
	/** Trade times in tests are offsets from here (after the 2% tax change). */
	static final long T0 = NOW - 10 * 86_400_000L;

	static Trade trade(String id, boolean buy, long qty, long spent, long at)
	{
		Trade t = new Trade();
		t.setId(id);
		t.setAccountId(ACC);
		t.setItemId(AGS);
		t.setBuy(buy);
		t.setFilledQty(qty);
		t.setTotalQty(qty);
		t.setSpent(spent);
		t.setState(Trade.COMPLETE);
		t.setCreatedAt(T0 + at);
		t.setUpdatedAt(T0 + at);
		return t;
	}

	// ------------------------------------------------------------------ replay

	@Test
	public void replayMatchesFifoV2WithoutMarginChecks()
	{
		Random r = new Random(42);
		for (int run = 0; run < 300; run++)
		{
			List<Trade> trades = new ArrayList<>();
			long at = 1_600_000_000_000L - T0; // spans the tax start and the 2025 rate change
			int n = 1 + r.nextInt(30);
			for (int i = 0; i < n; i++)
			{
				at += r.nextInt(3) == 0 ? 0 : (long) r.nextInt(1_000_000) * 20_000;
				// qty >= 2 so nothing is a margin check (2.0 drops the pairing)
				long qty = 2 + r.nextInt(50);
				long unit = 1_000 + r.nextInt(3_000_000);
				trades.add(trade("t" + i, r.nextBoolean(), qty, unit * qty + r.nextInt((int) qty), at));
			}
			OpenLotReplay.Result res = OpenLotReplay.replay(trades);
			FlipReport ref = FlipCalculator.compute(FlipAlgorithm.FIFO_V2, null, trades);

			long refProfit = ref.getFlips().stream().mapToLong(ComputedFlip::getProfit).sum();
			long refMatched = ref.getFlips().stream().mapToLong(ComputedFlip::getQty).sum();
			long refUnmatched = ref.getUnmatched().stream().mapToLong(UnmatchedSale::getQty).sum();
			long profit = res.sales.values().stream().mapToLong(SaleResult::getProfit).sum();
			long matched = res.sales.values().stream().mapToLong(SaleResult::getMatchedQty).sum();
			long unmatched = res.sales.values().stream().mapToLong(SaleResult::getUnmatchedQty).sum();
			assertEquals("profit, run " + run, refProfit, profit);
			assertEquals(refMatched, matched);
			assertEquals(refUnmatched, unmatched);

			long bought = trades.stream().filter(Trade::isBuy).mapToLong(Trade::getFilledQty).sum();
			long spentOnBuys = trades.stream().filter(Trade::isBuy).mapToLong(Trade::getSpent).sum();
			long costOfMatched = ref.getFlips().stream().mapToLong(ComputedFlip::getBuyTotal).sum();
			assertEquals("held = bought - matched", bought - matched, res.heldQty());
			assertEquals("cost is conserved", spentOnBuys - costOfMatched, res.heldCost());
		}
	}

	@Test
	public void partialSellLeavesTheRestOfTheLotHeld()
	{
		List<Trade> trades = Arrays.asList(
			trade("b1", true, 3, 3 * 14_650_000L, 1_000),
			trade("s1", false, 1, 15_200_000L, 2_000));
		OpenLotReplay.Result res = OpenLotReplay.replay(trades);
		assertEquals(2, res.heldQty());
		assertEquals(2 * 14_650_000L, res.heldCost());
		SaleResult sale = res.sales.get("s1");
		assertEquals(15_200_000L - 304_000L - 14_650_000L, sale.getProfit());
		assertEquals(Long.valueOf(T0 + 1_000), sale.getOpenedAt());
		assertTrue(sale.isFinished());
	}

	// ------------------------------------------------------------------ snapshot

	static MarketPrices market(long low, long high)
	{
		long t = NOW / 1000 - 120;
		MarketPrices.Window w = new MarketPrices.Window(high, 50, low, 50);
		return new MarketPrices(AGS, high, t, low, t, w, w, w);
	}

	static SnapshotBuilder.ItemState state(Trade... trades)
	{
		return new SnapshotBuilder.ItemState(ACC, AGS, "Armadyl godsword", OpenLotReplay.replay(Arrays.asList(trades)));
	}

	static SnapshotBuilder.Inputs.InputsBuilder inputs(SnapshotBuilder.ItemState item, MarketPrices m, SnapshotBuilder.SlotInput... slots)
	{
		Map<Integer, SnapshotBuilder.ItemState> byItem = new HashMap<>();
		byItem.put(AGS, item);
		Map<String, Map<Integer, SnapshotBuilder.ItemState>> items = new HashMap<>();
		items.put(ACC, byItem);
		Map<Integer, MarketPrices> market = new HashMap<>();
		if (m != null)
		{
			market.put(AGS, m);
		}
		return SnapshotBuilder.Inputs.builder().accountId(ACC).items(items).market(market).slots(Arrays.asList(slots))
			.limits(Collections.emptyMap()).sessionStartMs(0).loggedInMs(0);
	}

	static SnapshotBuilder.SlotInput.SlotInputBuilder slot(int i, boolean buy, long price, long filled, long total)
	{
		return SnapshotBuilder.SlotInput.builder().index(i).itemId(AGS).itemName("Armadyl godsword").buy(buy)
			.phase(SlotView.Phase.ACTIVE).listedPrice(price).filledQty(filled).totalQty(total).spent(filled * price)
			.lastActivityAt(NOW - 4 * 60_000);
	}

	@Test
	public void positionHasBreakEvenAndProfitIfSoldNow()
	{
		LiveSnapshot s = SnapshotBuilder.build(1, NOW, inputs(
			state(trade("b1", true, 2, 29_300_000L, 1_000)), market(14_810_000, 15_210_000)).build());
		Position p = s.position(AGS);
		assertEquals(2, p.getHeldQty());
		assertEquals(Long.valueOf(14_650_000L), p.avgCost());
		assertEquals(Long.valueOf(14_948_979L), p.getBreakEven());
		assertEquals(MarketPrices.Source.AVG_1H, p.getValuation().getSource());
		assertEquals(Long.valueOf(2 * (15_210_000L - 304_200L) - 29_300_000L), p.getProfitIfSoldNow());
	}

	@Test
	public void slotStatesAndRepricing()
	{
		SnapshotBuilder.ItemState item = state(trade("b1", true, 2, 29_300_000L, 1_000));
		LiveSnapshot s = SnapshotBuilder.build(1, NOW, inputs(item, market(14_810_000, 15_210_000),
			slot(0, false, 15_200_000, 0, 2).build(),                       // sell under the high: competitive
			slot(1, false, 15_400_000, 0, 2).build(),                       // sell above the high: outbid by 190K
			slot(2, true, 14_700_000, 0, 1).build(),                        // buy under the low: outbid by 110K
			slot(3, true, 14_900_000, 0, 1).lastActivityAt(NOW - 47 * 60_000).build(),  // competitive but idle
			slot(4, true, 14_900_000, 1, 1).phase(SlotView.Phase.DONE).build()).build());
		long idle = 15 * 60_000;
		assertEquals(SlotView.State.COMPETITIVE, s.slot(0).state(NOW, idle));
		assertEquals(SlotView.State.OUTBID, s.slot(1).state(NOW, idle));
		assertEquals(190_000, s.slot(1).getOutbidBy());
		assertEquals(Long.valueOf(15_209_999L), s.slot(1).getRepricePrice());
		assertEquals(SlotView.State.OUTBID, s.slot(2).state(NOW, idle));
		assertEquals(110_000, s.slot(2).getOutbidBy());
		assertEquals(Long.valueOf(14_810_001L), s.slot(2).getRepricePrice());
		assertEquals(SlotView.State.IDLE, s.slot(3).state(NOW, idle));
		assertEquals(SlotView.State.DONE, s.slot(4).state(NOW, idle));
		assertEquals(SlotView.State.EMPTY, s.slot(5).state(NOW, idle));
		// outbid wins over idle
		assertEquals(SlotView.State.OUTBID, s.slot(1).state(NOW + 3_600_000, idle));
	}

	@Test
	public void percentUndercut()
	{
		SnapshotBuilder.Settings pct = SnapshotBuilder.Settings.builder().undercutPercent(1).build();
		assertEquals(152_100, SnapshotBuilder.undercut(15_210_000, pct));
		assertEquals(1, SnapshotBuilder.undercut(10, pct));
	}

	@Test
	public void profitIfFilled()
	{
		SnapshotBuilder.ItemState item = state(trade("b1", true, 2, 29_300_000L, 1_000));
		LiveSnapshot s = SnapshotBuilder.build(1, NOW, inputs(item, market(14_810_000, 15_210_000),
			slot(0, false, 15_200_000, 0, 2).build(),
			slot(1, false, 15_200_000, 0, 3).build(),  // only 2 held: a missing buy
			slot(2, true, 14_810_000, 0, 1).build()).build());
		assertEquals(Long.valueOf(2 * (15_200_000L - 304_000L) - 29_300_000L), s.slot(0).getProfitIfFilled());
		assertNull(s.slot(1).getProfitIfFilled());
		assertEquals("missing buy", s.slot(1).getProfitUnknownReason());
		assertEquals(Long.valueOf(15_210_000L - 304_200L - 14_810_000L), s.slot(2).getProfitIfFilled());

		LiveSnapshot noWiki = SnapshotBuilder.build(2, NOW, inputs(item, null, slot(0, true, 100, 0, 1).build()).build());
		assertEquals("no wiki price", noWiki.slot(0).getProfitUnknownReason());
		assertEquals(SlotView.State.UNKNOWN, noWiki.slot(0).state(NOW, 15 * 60_000));
	}

	@Test
	public void runningSellCountsWhatItAlreadyMade()
	{
		Trade partial = trade("s1", false, 1, 15_200_000L, 2_000);
		partial.setState(Trade.ACTIVE);
		partial.setTotalQty(3);
		SnapshotBuilder.ItemState item = state(trade("b1", true, 3, 3 * 14_650_000L, 1_000), partial);
		LiveSnapshot s = SnapshotBuilder.build(1, NOW, inputs(item, market(14_810_000, 15_210_000),
			slot(0, false, 15_200_000, 1, 3).tradeId("s1").build()).build());
		long perUnit = 15_200_000L - 304_000L - 14_650_000L;
		assertEquals(Long.valueOf(3 * perUnit), s.slot(0).getProfitIfFilled());
		// a running sale is in the session total but isn't a finished sale yet
		assertEquals(perUnit, s.getSession().getProfit());
		assertTrue(s.getSessionSales().isEmpty());
	}

	@Test
	public void sessionTotals()
	{
		SnapshotBuilder.ItemState item = state(
			trade("b0", true, 1, 10_000_000L, 500),
			trade("s0", false, 1, 11_000_000L, 900),        // before the session
			trade("b1", true, 2, 29_300_000L, 1_000),
			trade("s1", false, 2, 30_400_000L, 2_000),
			trade("s2", false, 1, 15_000_000L, 3_000));     // nothing left: missing buy
		LiveSnapshot s = SnapshotBuilder.build(1, NOW, inputs(item, null).sessionStartMs(T0 + 1_000).loggedInMs(2 * 3_600_000L).build());
		SessionTotals t = s.getSession();
		long flipProfit = 30_400_000L - 608_000L - 29_300_000L;
		assertEquals(flipProfit, t.getProfit());
		assertEquals(1, t.getFlips());
		assertEquals(1, t.getMissingBuys());
		assertEquals(Long.valueOf(flipProfit / 2), t.gpPerHour());
		assertEquals(2, s.getSessionSales().size());
	}

	// ------------------------------------------------------------------ adapter

	static OfferEvent offer(String uuid, boolean buy, int qty, long price, long atMs, GrandExchangeOfferState state)
	{
		OfferEvent o = new OfferEvent(uuid, buy, AGS, qty, price, Instant.ofEpochMilli(T0 + atMs), 0, state, 0, 10, qty,
			null, false, ACC, null, price, price * qty, (double) price);
		return o;
	}

	@Test
	public void adapterReportsSalesThatFinishLiveOnlyOnce()
	{
		V1LiveSnapshotAdapter adapter = new V1LiveSnapshotAdapter("osrs", Runnable::run, () -> NOW);
		List<SaleResult> reported = new ArrayList<>();
		adapter.addListener(new LiveSnapshotProvider.Listener()
		{
			@Override
			public void onSalesFinished(LiveSnapshot snapshot, List<SaleResult> sales)
			{
				reported.addAll(sales);
			}
		});
		adapter.setAccount(ACC, 0, () -> 3_600_000L);
		List<OfferEvent> history = new ArrayList<>();
		history.add(offer("b1", true, 2, 14_650_000L, 1_000, GrandExchangeOfferState.BOUGHT));
		history.add(offer("s0", false, 1, 15_000_000L, 1_500, GrandExchangeOfferState.SOLD));
		adapter.replaceAll(Collections.singletonList(new V1LiveSnapshotAdapter.ItemHistory(ACC, AGS, "Armadyl godsword",
			new ArrayList<>(history), Collections.emptyMap())));
		assertTrue("history loaded at login is never reported", reported.isEmpty());
		assertEquals(1, adapter.current().position(AGS).getHeldQty());

		history.add(offer("s1", false, 1, 15_200_000L, 2_000, GrandExchangeOfferState.SOLD));
		V1LiveSnapshotAdapter.ItemHistory update = new V1LiveSnapshotAdapter.ItemHistory(ACC, AGS, "Armadyl godsword",
			new ArrayList<>(history), Collections.emptyMap());
		adapter.updateItem(update, true);
		assertEquals(1, reported.size());
		assertEquals("s1", reported.get(0).getTradeId());
		assertFalse(adapter.current().position(AGS).holds());

		adapter.updateItem(update, true);
		assertEquals("an unchanged update doesn't report again", 1, reported.size());
	}

	@Test
	public void adapterBuildsMarketFromLatestAndAverages()
	{
		V1LiveSnapshotAdapter adapter = new V1LiveSnapshotAdapter("osrs", Runnable::run, () -> NOW);
		WikiItemMargins m = new WikiItemMargins();
		m.setHigh(15_210_000L);
		m.setHighTime(NOW / 1000 - 60);
		m.setLow(14_810_000L);
		m.setLowTime(NOW / 1000 - 30);
		Map<Integer, WikiItemMargins> latest = new HashMap<>();
		latest.put(AGS, m);
		adapter.updateLatest(latest);
		Map<Integer, MarketPrices.Window> h1 = new HashMap<>();
		h1.put(AGS, new MarketPrices.Window(15_100_000L, 12, 14_900_000L, 9));
		adapter.updateAverages(h1, null, null);
		MarketPrices mp = adapter.current().market(AGS);
		assertEquals(15_210_000L, mp.getHigh());
		assertEquals(Long.valueOf(15_100_000L), mp.getAvg1h().getAvgHigh());
		assertEquals(15_100_000L, mp.sellValuation(1).getPrice());
	}

	@Test
	public void averagesParse()
	{
		String json = "{\"data\":{\"4151\":{\"avgHighPrice\":826559.5,\"highPriceVolume\":12,\"avgLowPrice\":null,"
			+ "\"lowPriceVolume\":0},\"x\":{}},\"timestamp\":1}";
		Map<Integer, MarketPrices.Window> w = WikiAveragesFetcher.parse(new com.google.gson.Gson(), json);
		assertEquals(Long.valueOf(826_560L), w.get(4151).getAvgHigh());
		assertNull(w.get(4151).getAvgLow());
		assertEquals(12, w.get(4151).getHighVolume());
		assertNull(WikiAveragesFetcher.parse(new com.google.gson.Gson(), "not json"));
	}
}
