package com.flippingutilities.v2.live;

import com.flippingutilities.Logged;
import com.flippingutilities.sync.Trade;
import com.flippingutilities.utilities.WikiItemMargins;
import com.flippingutilities.v2.ledger.IdSource;
import com.flippingutilities.v2.ledger.InMemoryLedgerStore;
import com.flippingutilities.v2.ledger.LastPrices;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.OldSales;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementKind;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** {@link LedgerLiveProvider}: the live snapshot from the ledger and the tracker, keyed by account hash. */
public class LedgerLiveProviderTest
{
	static final long NOW = SnapshotTest.NOW;
	static final long T0 = SnapshotTest.T0;
	static final int AGS = SnapshotTest.AGS;
	static final int WHIP = 4151;
	static final String NAME = SnapshotTest.ACC;
	static final String HASH = "h-novitas";

	private AtomicLong clock;
	private LedgerEngine engine;
	private LedgerLiveProvider provider;
	private final List<SaleResult> reported = new ArrayList<>();

	@Before
	public void setUp()
	{
		clock = new AtomicLong(T0);
		engine = new LedgerEngine(new InMemoryLedgerStore(), LedgerEngine.Options.builder().inline(true).clock(clock::get)
			.ids(IdSource.sequential("x")).build());
		engine.open().join();
		clock.set(NOW);
		provider = new LedgerLiveProvider(Runnable::run, () -> clock.get());
		provider.setLedger(engine::snapshot);
		provider.addListener(new LiveSnapshotProvider.Listener()
		{
			@Override
			public void onSalesFinished(LiveSnapshot snapshot, List<SaleResult> sales)
			{
				reported.addAll(sales);
			}
		});
	}

	/** One finished (or running) trade and its single live fill, journaled at {@code T0 + at}. */
	private void trade(String id, int item, boolean buy, long qty, long total, long unit, long at, TradeState state)
	{
		TradeRecord t = TradeRecord.builder().id(id).account(HASH).itemId(item).buy(buy).totalQty(total).filledQty(qty)
			.spent(unit * qty).offerPrice(unit).state(state).createdAt(T0 + at - 5_000).updatedAt(T0 + at).source("plugin")
			.build();
		FillRecord f = FillRecord.builder().tradeId(id).seq(0).account(HASH).itemId(item).buy(buy).qty(qty).spent(unit * qty)
			.atMin(T0 + at).atMax(T0 + at).quality(Quality.LIVE).build();
		List<LedgerRecord> records = Arrays.asList(t, f);
		engine.append(HASH, records).join();
	}

	private void trade(String id, int item, boolean buy, long qty, long unit, long at)
	{
		trade(id, item, buy, qty, qty, unit, at, TradeState.COMPLETE);
	}

	private static Trade plain(String id, int item, boolean buy, long qty, long total, long unit, long at)
	{
		Trade t = SnapshotTest.trade(id, buy, qty, unit * qty, at);
		t.setItemId(item);
		t.setTotalQty(total);
		t.setState(qty < total ? Trade.ACTIVE : Trade.COMPLETE);
		return t;
	}

	private static SnapshotBuilder.SlotInput runningSell(String tradeId, long filled, long total, long unit)
	{
		return SnapshotBuilder.SlotInput.builder().index(0).itemId(AGS).itemName("Armadyl godsword").buy(false)
			.phase(SlotView.Phase.ACTIVE).listedPrice(unit).filledQty(filled).totalQty(total).spent(filled * unit)
			.lastActivityAt(T0 + 6_000).tradeId(tradeId).build();
	}

	private static Map<Integer, WikiItemMargins> latest()
	{
		WikiItemMargins m = new WikiItemMargins();
		m.setHigh(15_210_000L);
		m.setHighTime(NOW / 1000 - 60);
		m.setLow(14_810_000L);
		m.setLowTime(NOW / 1000 - 30);
		Map<Integer, WikiItemMargins> latest = new HashMap<>();
		latest.put(AGS, m);
		return latest;
	}

	private static LedgerSnapshot withOldVersion(long version)
	{
		LedgerSnapshot e = LedgerSnapshot.EMPTY;
		return new LedgerSnapshot(1, NOW, 0, e.getPositions(), e.getHoldings(), e.getSessionSales(), e.getSessionTotals(),
			e.getUnresolved(), e.getSuggestions(), e.getRecent(), e.getActivity(), e.getAnswers(), e.getLastPrices(), T0,
			java.util.Collections.singletonMap(HASH, version), java.util.Collections.emptySet(), java.util.Collections.emptyMap());
	}

	/** An old session's sales are read once, and again only when the old months changed; an undo brings a version back. */
	@Test
	public void theOldPartOfASessionIsReadOncePerVersion()
	{
		LedgerSnapshot[] ledger = {withOldVersion(1)};
		List<Long> read = new ArrayList<>();
		boolean[] busy = {true};
		provider.setLedger(() -> ledger[0]);
		provider.setOldSales((account, from) ->
		{
			assertEquals(HASH, account);
			long v = ledger[0].getOldVersions().get(HASH);
			read.add(v);
			return CompletableFuture.completedFuture(busy[0] ? null : new OldSales(2, 1_000 * v, 1, v, java.util.Collections.emptySet()));
		});
		provider.setAccount(HASH, T0 - 1_000, () -> 0L);
		assertEquals("being settled: nothing yet", 0, provider.current().getSession().getProfit());
		busy[0] = false;
		read.clear();
		for (int i = 0; i < 5; i++)
		{
			provider.refresh();
		}
		assertEquals(1_000, provider.current().getSession().getProfit());
		assertEquals(2, provider.current().getSession().getFlips());
		for (long v : new long[]{2, 1})
		{
			ledger[0] = withOldVersion(v);
			provider.ledgerChanged();
			provider.refresh();
			assertEquals(1_000 * v, provider.current().getSession().getProfit());
		}
		assertEquals(Arrays.asList(1L, 2L, 1L), read);

		provider.setAccount(HASH, T0, () -> 0L);
		assertEquals("reset since: none of them", 0, provider.current().getSession().getProfit());
	}

	/** Same trades, same inputs: what a plain FIFO over the trades gives. */
	@Test
	public void matchesAPlainReplayOfTheTrades()
	{
		trade("b1", AGS, true, 3, 14_650_000L, 1_000);
		trade("s1", AGS, false, 1, 15_200_000L, 2_000);
		trade("b2", AGS, true, 2, 14_700_000L, 3_000);
		trade("s2", AGS, false, 1, 15_100_000L, 4_000);
		trade("wb", WHIP, true, 1, 1_500_000L, 4_500);
		trade("ws", WHIP, false, 1, 1_600_000L, 5_000);
		trade("s3", AGS, false, 1, 2, 15_300_000L, 6_000, TradeState.ACTIVE);

		Map<Integer, TestSnapshots.ItemState> replayed = new HashMap<>();
		replayed.put(AGS, new TestSnapshots.ItemState(NAME, AGS, "Armadyl godsword", OpenLotReplay.replay(Arrays.asList(
			plain("b1", AGS, true, 3, 3, 14_650_000L, 1_000),
			plain("s1", AGS, false, 1, 1, 15_200_000L, 2_000),
			plain("b2", AGS, true, 2, 2, 14_700_000L, 3_000),
			plain("s2", AGS, false, 1, 1, 15_100_000L, 4_000),
			plain("s3", AGS, false, 1, 2, 15_300_000L, 6_000)))));
		replayed.put(WHIP, new TestSnapshots.ItemState(NAME, WHIP, "Abyssal whip", OpenLotReplay.replay(Arrays.asList(
			plain("wb", WHIP, true, 1, 1, 1_500_000L, 4_500),
			plain("ws", WHIP, false, 1, 1, 1_600_000L, 5_000)))));

		provider.setAccount(HASH, 0, () -> 3_600_000L);
		provider.updateLatest(latest());
		provider.updateSlots(Collections.singletonList(runningSell("s3", 1, 2, 15_300_000L)));

		LiveSnapshot now = provider.current();
		LiveSnapshot old = TestSnapshots.build(1, NOW, TestSnapshots.Inputs.builder().accountId(NAME)
			.items(Collections.singletonMap(NAME, replayed)).market(now.getMarket())
			.slots(Collections.singletonList(runningSell("s3", 1, 2, 15_300_000L))).build());
		assertEquals(HASH, now.getAccountId());
		for (int item : new int[]{AGS, WHIP})
		{
			Position a = old.getPositions().get(NAME).get(item);
			Position b = now.getPositions().get(HASH).get(item);
			assertNotNull("item " + item, b);
			assertEquals(a.getHeldQty(), b.getHeldQty());
			assertEquals(a.getCostTotal(), b.getCostTotal());
			assertEquals(a.getHeldSince(), b.getHeldSince());
			assertEquals(a.getBreakEven(), b.getBreakEven());
			assertEquals(a.getProfitIfSoldNow(), b.getProfitIfSoldNow());
			assertEquals(a.getValuation(), b.getValuation());
			assertEquals(a.getLastBuyPrice(), b.getLastBuyPrice());
			assertEquals(a.getLastBuyAt(), b.getLastBuyAt());
			assertEquals(a.getLastSellPrice(), b.getLastSellPrice());
			assertEquals(a.getLastSellAt(), b.getLastSellAt());
			assertEquals(a.getOpenLots().size(), b.getOpenLots().size());
			assertEquals(a.getRecentFills().size(), b.getRecentFills().size());
			assertEquals(a.getLastFlip().getProfit(), b.getLastFlip().getProfit());
			assertEquals(a.getLastFlip().getMatchedQty(), b.getLastFlip().getMatchedQty());
		}
		assertEquals("5 bought, 3 sold (one of them in the running sell)", 2, now.position(AGS).getHeldQty());
		assertFalse("whip: traded, nothing held", now.position(WHIP).holds());

		assertEquals(old.getSession().getProfit(), now.getSession().getProfit());
		assertEquals(old.getSession().getFlips(), now.getSession().getFlips());
		assertEquals(old.getSession().getMissingBuys(), now.getSession().getMissingBuys());

		SlotView a = old.getSlots().get(0);
		SlotView b = now.getSlots().get(0);
		assertEquals(a.getCompetition(), b.getCompetition());
		assertEquals(a.getRepricePrice(), b.getRepricePrice());
		assertEquals(a.getProfitIfFilled(), b.getProfitIfFilled());
		assertNotNull("the running sell's filled unit is matched, the rest valued from the held lots", b.getProfitIfFilled());
		assertTrue(reported.isEmpty());
	}

	@Test
	public void finishedSaleIsReportedOnceTheLedgerHasIt()
	{
		trade("b1", AGS, true, 2, 14_650_000L, 1_000);
		provider.setAccount(HASH, T0, () -> 0L);
		provider.saleFinished(HASH, "s1", AGS, 2, 30_400_000L, T0 + 2_000);
		assertTrue("not in the ledger yet", reported.isEmpty());

		trade("s1", AGS, false, 2, 15_200_000L, 2_000);
		provider.ledgerChanged();
		assertEquals(1, reported.size());
		SaleResult r = reported.get(0);
		assertEquals("s1", r.getTradeId());
		assertEquals(2, r.getMatchedQty());
		assertEquals(0, r.getUnmatchedQty());
		assertEquals(30_400_000L - 608_000L - 29_300_000L, r.getProfit());
		assertTrue(r.isFinished());

		provider.ledgerChanged();
		provider.saleFinished(HASH, "s1", AGS, 2, 30_400_000L, T0 + 2_000);
		provider.ledgerChanged();
		assertEquals("reported once", 1, reported.size());
		assertEquals(1, provider.current().getSessionSales().size());
		assertEquals(1, provider.current().getSession().getFlips());
	}

	@Test
	public void saleWithoutABuyIsAMissingBuy()
	{
		provider.setAccount(HASH, T0, () -> 0L);
		trade("s1", AGS, false, 2, 15_200_000L, 2_000);
		provider.saleFinished(HASH, "s1", AGS, 2, 30_400_000L, T0 + 2_000);
		assertEquals(1, reported.size());
		assertEquals(0, reported.get(0).getMatchedQty());
		assertEquals(2, reported.get(0).getUnmatchedQty());
		assertEquals(30_400_000L, reported.get(0).getUnmatchedRevenue());
		// the ledger books no transaction for units without a buy (they are unresolved), so the session totals count
		// only transactions of unknown cost as missing, as LedgerLiveOverlay did
		assertEquals(0, provider.current().getSession().getFlips());
	}

	/** The order's first part was answered while it sold. Its last part gets that answer a moment later: the line has both, or goes out without. */
	@Test
	public void theLineWaitsForTheAnswerOfTheLastPart()
	{
		for (boolean comes : new boolean[]{true, false})
		{
			for (String mark : new String[]{"{\"fl\":1}", null})
			{
				setUp();
				reported.clear();
				provider.setAccount(HASH, T0, () -> 0L);
				trade("s1", AGS, false, 1, 2, 15_200_000L, 2_000, TradeState.ACTIVE);
				engine.applyAll(HASH, Arrays.asList(cost("m1", 1_999), DecisionRecord.builder().id("a1").account(HASH).type(DecisionType.ANSWER)
					.op(DecisionOp.NONE).key("missing-buy:" + AGS + ":s1").addRef(Refs.movement("m1")).itemId(AGS).madeAt(NOW).extra(mark).build()), AGS).join();
				engine.append(HASH, Arrays.asList(TradeRecord.builder().id("s1").account(HASH).itemId(AGS).buy(false).totalQty(2).filledQty(2)
						.spent(30_400_000L).offerPrice(15_200_000L).state(TradeState.COMPLETE).createdAt(T0 - 3_000).updatedAt(T0 + 3_000).source("plugin").build(),
					FillRecord.builder().tradeId("s1").seq(1).account(HASH).itemId(AGS).buy(false).qty(1).spent(15_200_000L).atMin(T0 + 3_000)
						.atMax(T0 + 3_000).quality(Quality.LIVE).build())).join();
				provider.saleFinished(HASH, "s1", AGS, 2, 30_400_000L, T0 + 3_000);
				assertEquals(mark == null ? 1 : 0, reported.size());
				if (comes)
				{
					engine.append(HASH, Arrays.asList(cost("m2", 2_999))).join();
					provider.ledgerChanged();
				}
				else
				{
					clock.addAndGet(LedgerLiveProvider.ANSWER_WAIT_MS);
					provider.refresh();
				}
				assertEquals(1, reported.size());
				assertEquals(mark != null && comes ? 0 : 1, reported.get(0).getUnmatchedQty());
			}
		}
	}

	private static MovementRecord cost(String id, long at)
	{
		return MovementRecord.builder().id(id).account(HASH).itemId(AGS).qty(1).value(14_000_000L).type(MovementKind.OPENING).at(T0 + at)
			.origin(Origin.USER).modifiedAt(NOW).build();
	}

	/**
	 * The tracker had lost the order (no session file) and minted an id; the runtime recorded the snapshot as the
	 * continuation of the trade open in that slot. The ledger's sell of that item, finished then with those units, is
	 * the sale.
	 */
	@Test
	public void aSaleTheRuntimeRecordedUnderAnotherIdIsFound()
	{
		trade("b1", AGS, true, 2, 14_650_000L, 1_000);
		provider.setAccount(HASH, T0, () -> 0L);
		trade("s-ledger", AGS, false, 2, 15_200_000L, 2_000);
		provider.saleFinished(HASH, "s-tracker", AGS, 2, 30_400_000L, T0 + 2_000);
		assertEquals(1, reported.size());
		assertEquals("s-tracker", reported.get(0).getTradeId());
		assertEquals(2, reported.get(0).getMatchedQty());
		assertEquals(0, reported.get(0).getUnmatchedQty());
	}

	@Test
	public void saleTheLedgerNeverRecordsIsDropped()
	{
		provider.setAccount(HASH, T0, () -> 0L);
		provider.saleFinished(HASH, "s9", AGS, 1, 15_000_000L, NOW);
		clock.addAndGet(LedgerLiveProvider.SALE_WAIT_MS + 1);
		provider.refresh();
		trade("s9", AGS, false, 1, 15_000_000L, 10 * 86_400_000L + LedgerLiveProvider.SALE_WAIT_MS + 2);
		provider.ledgerChanged();
		assertTrue(reported.isEmpty());
	}

	@Test
	public void anotherAccountsSaleIsNotReported()
	{
		provider.setAccount(HASH, T0, () -> 0L);
		provider.saleFinished(HASH, "s1", AGS, 1, 15_000_000L, T0 + 2_000);
		provider.setAccount("h-other", T0, () -> 0L);
		trade("s1", AGS, false, 1, 15_000_000L, 2_000);
		provider.ledgerChanged();
		assertTrue(reported.isEmpty());
	}

	@Test
	public void sessionCountsOnlyTheAccountsSalesSinceItsStart()
	{
		trade("b0", AGS, true, 3, 14_000_000L, 500);
		trade("s0", AGS, false, 1, 15_000_000L, 900);
		trade("s1", AGS, false, 1, 15_000_000L, 2_000);
		provider.setAccount(HASH, T0 + 1_000, () -> 7_200_000L);
		SessionTotals s = provider.current().getSession();
		assertEquals(1, s.getFlips());
		assertEquals(15_000_000L - 300_000L - 14_000_000L, s.getProfit());
		assertEquals(7_200_000L, s.getLoggedInMs());
		provider.setAccount(null, 0, null);
		assertNull(provider.current().getAccountId());
		assertEquals(0, provider.current().getSession().getFlips());
		assertEquals("every account's positions stay", 1, provider.current().getPositions().get(HASH).get(AGS).getHeldQty());
	}

	/**
	 * The offer chart's lines and dots follow the snapshot: the item asked for (never the one before), a new fill, a new
	 * average cost, and older trades once their lookup answered.
	 */
	@Test
	public void theChartsLinesFollowTheItemItsFillsAndTheLookup()
	{
		trade("b1", AGS, true, 3, 14_650_000L, 1_000);
		provider.setAccount(HASH, 0, () -> 0L);
		java.util.function.IntFunction<com.flippingutilities.v2.ingame.ChartLines> chart =
			com.flippingutilities.v2.ingame.ChartLines.source(provider::current);
		com.flippingutilities.v2.ingame.ChartLines first = chart.apply(AGS);
		assertEquals("average cost and break-even", 2, first.getLines().size());
		assertEquals(1, first.getDots().size());
		assertTrue("another item: nothing of this one", chart.apply(WHIP).getLines().isEmpty() && chart.apply(WHIP).getDots().isEmpty());
		assertEquals("and back", first, chart.apply(AGS));

		trade("b2", AGS, true, 3, 14_050_000L, 2_000);
		provider.ledgerChanged();
		assertEquals("a new fill", 2, chart.apply(AGS).getDots().size());
		assertFalse("a new average cost", first.getLines().equals(chart.apply(AGS).getLines()));

		java.util.concurrent.CompletableFuture<LastPrices> old = new java.util.concurrent.CompletableFuture<>();
		List<Integer> asked = new ArrayList<>();
		long[] changes = {0};
		provider.setLastPrices((account, item) ->
		{
			assertEquals(HASH, account);
			asked.add(item);
			return asked.size() == 1 ? old : java.util.concurrent.CompletableFuture.completedFuture(LastPrices.NONE);
		}, () -> changes[0]);
		provider.want(WHIP);
		provider.want(WHIP);
		assertEquals("asked once", Collections.singletonList(WHIP), asked);
		assertTrue(chart.apply(WHIP).getDots().isEmpty());
		TradeRecord sold = TradeRecord.builder().id("w").account(HASH).itemId(WHIP).buy(false).totalQty(1).filledQty(1)
			.spent(1_500_000).state(TradeState.COMPLETE).createdAt(1_000).updatedAt(2_000).source("plugin").build();
		old.complete(new LastPrices(null, sold, null, null, Collections.singletonList(sold)));
		assertEquals("shown when the lookup answers", 1, chart.apply(WHIP).getDots().size());
		assertEquals(Long.valueOf(1_500_000), provider.current().position(WHIP).getLastSellPrice());
		assertEquals("the other item is untouched", 2, chart.apply(AGS).getDots().size());

		// that old trade was edited: what was looked up goes, and is asked again
		changes[0]++;
		provider.ledgerChanged();
		assertTrue(chart.apply(WHIP).getDots().isEmpty());
		provider.want(WHIP);
		assertEquals(2, asked.size());
	}

	@Test
	public void marketFromLatestAndAverages()
	{
		provider.updateLatest(latest());
		Map<Integer, MarketPrices.Window> h1 = new HashMap<>();
		h1.put(AGS, new MarketPrices.Window(15_100_000L, 12, 14_900_000L, 9));
		provider.updateAverages(h1, null, null);
		MarketPrices mp = provider.current().market(AGS);
		assertEquals(15_210_000L, mp.getHigh());
		assertEquals(Long.valueOf(15_100_000L), mp.getAvg1h().getAvgHigh());
		assertEquals(15_100_000L, mp.sellValuation(1).getPrice());
	}

	/** One surface that fails must not keep the next ones from being told, now or later. */
	@Test
	public void theProvidersThreadSurvivesAnError() throws Exception
	{
		LedgerLiveProvider p = new LedgerLiveProvider();
		java.util.concurrent.BlockingQueue<Long> told = new java.util.concurrent.LinkedBlockingQueue<>();
		boolean[] failed = {false};
		p.addListener(new LiveSnapshotProvider.Listener()
		{
			@Override
			public void onSnapshot(LiveSnapshot snapshot)
			{
				if (!failed[0])
				{
					failed[0] = true;
					throw new AssertionError("surface boom");
				}
			}
		});
		p.addListener(new LiveSnapshotProvider.Listener()
		{
			@Override
			public void onSnapshot(LiveSnapshot snapshot)
			{
				told.add(snapshot.getGeneration());
			}
		});
		try (Logged log = new Logged())
		{
			p.refresh();
			assertEquals(Long.valueOf(1), told.poll(20, java.util.concurrent.TimeUnit.SECONDS));
			p.refresh();
			assertEquals(Long.valueOf(2), told.poll(20, java.util.concurrent.TimeUnit.SECONDS));
			assertEquals(1, log.count("surface boom"));
		}
		finally
		{
			p.shutdown();
		}
	}

	/** Units sold since the sale's last hourly line aren't a sale without a buy. */
	@Test
	public void aRunningSaleAheadOfItsLastLineKeepsItsResult()
	{
		provider.setAccount(HASH, T0, () -> 0);
		trade("b", AGS, true, 10, 14_000_000, 1_000);
		trade("s", AGS, false, 3, 10, 15_000_000, 2_000, TradeState.ACTIVE);
		provider.updateSlots(Collections.singletonList(runningSell("s", 3, 10, 15_000_000)));
		Long all = provider.current().slot(0).getProfitIfFilled();
		assertNotNull(all);
		provider.updateSlots(Collections.singletonList(runningSell("s", 5, 10, 15_000_000)));
		assertEquals(all, provider.current().slot(0).getProfitIfFilled());
	}
}
