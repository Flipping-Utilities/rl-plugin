package com.flippingutilities.v2.ledger;

import com.flippingutilities.sync.Trade;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/** {@link LedgerSnapshot#getLastPrices}: the latest trades and sale per account and item, kept up to date incrementally. */
public class LastPricesTest
{
	static final String A = "acc-a";
	static final int ITEM = 4151;

	@Test
	public void lastBuySellSaleAndRecentTrades() throws Exception
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(EquivalenceKit.T0);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		long t = EquivalenceKit.T0;
		List<Trade> trades = Arrays.asList(
			EquivalenceKit.trade("b1", A, ITEM, true, 2, 2_000, t + 1_000),
			EquivalenceKit.trade("b2", A, ITEM, true, 3, 3_300, t + 2_000),
			EquivalenceKit.trade("s1", A, ITEM, false, 2, 2_600, t + 3_000));
		EngineKit.feed(e, clock, EquivalenceKit.lines(trades, false));
		LastPrices p = e.snapshot().lastPrices(A, ITEM);
		assertNotNull(p);
		assertEquals(Long.valueOf(1_100), p.lastBuyPrice());
		assertEquals(Long.valueOf(1_300), p.lastSellPrice());
		assertEquals("s1", p.getLastSell().getId());
		assertNotNull("the sale's transaction", p.getLastSale());
		assertEquals(Arrays.asList("b1", "b2", "s1"), ids(p.getRecent()));
		assertNull(e.snapshot().lastPrices(A, 1));

		// a deleted trade leaves the last prices
		TradeRecord deleted = e.hotLedger().trades().get("b2").toBuilder().deleted(true).build();
		e.append(A, Collections.singletonList(deleted)).join();
		assertEquals(Long.valueOf(1_000), e.snapshot().lastPrices(A, ITEM).lastBuyPrice());
		assertEquals(Arrays.asList("b1", "s1"), ids(e.snapshot().lastPrices(A, ITEM).getRecent()));
	}

	/** Lines from a 1.x file don't name their account: after a reopen their trades still count as the account's. */
	@Test
	public void tradesWithoutAnAccountAreTheJournalsAccountsAfterAReopen() throws Exception
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(EquivalenceKit.T0);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		long t = EquivalenceKit.T0 + 1_000;
		TradeRecord buy = TradeRecord.builder().id("v1").itemId(ITEM).buy(true).slot(2).totalQty(10).filledQty(4).spent(400)
			.state(com.flippingutilities.v2.model.TradeState.ACTIVE).createdAt(t).updatedAt(t).source("plugin").build();
		e.append(A, Arrays.asList(buy, com.flippingutilities.v2.model.FillRecord.builder().tradeId("v1").seq(0).itemId(ITEM).buy(true)
			.qty(4).spent(400).atMin(t).atMax(t).quality(com.flippingutilities.v2.model.Quality.LEGACY).build())).join();
		assertEquals(Long.valueOf(100), e.snapshot().lastPrices(A, ITEM).lastBuyPrice());
		assertEquals(1, open(e).size());
		e.close();

		LedgerEngine again = EngineKit.engine(store, clock, Ledger.DAY_MS);
		again.open().join();
		assertEquals(Long.valueOf(100), again.snapshot().lastPrices(A, ITEM).lastBuyPrice());
		assertEquals("v1", open(again).get(0).getId());
		again.close();
	}

	/** The incremental refresh (items a command touched) always equals a recompute from every hot trade. */
	@Test
	public void incrementalEqualsAFullRecompute() throws Exception
	{
		for (int seed = 1; seed <= 6; seed++)
		{
			Random rnd = new Random(seed);
			List<EquivalenceKit.Line> lines = EquivalenceKit.lines(EquivalenceKit.randomTrades(rnd, 200), false);
			if (seed % 2 == 0)
			{
				lines = EquivalenceKit.delay(lines, rnd, 0.2, 3 * Ledger.DAY_MS);
			}
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			AtomicLong clock = new AtomicLong(EquivalenceKit.T0);
			LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
			for (int i = 0; i < lines.size(); i += 2)
			{
				EngineKit.feed(e, clock, lines.subList(i, Math.min(lines.size(), i + 2)));
				if (i % 20 == 0 || i + 2 >= lines.size())
				{
					assertEquals("seed " + seed + " line " + i, full(e.hotLedger()), trades(e.snapshot().getLastPrices()));
				}
			}
		}
	}

	private static List<String> ids(List<TradeRecord> l)
	{
		List<String> out = new ArrayList<>();
		for (TradeRecord t : l)
		{
			out.add(t.getId());
		}
		return out;
	}

	/** The trade-level part (no sale) of every account and item. */
	private static Map<String, Map<Integer, List<String>>> trades(Map<String, Map<Integer, LastPrices>> m)
	{
		Map<String, Map<Integer, List<String>>> out = new TreeMap<>();
		m.forEach((a, byItem) -> byItem.forEach((item, p) ->
		{
			if (!p.getRecent().isEmpty())
			{
				out.computeIfAbsent(a, k -> new TreeMap<>()).put(item, Arrays.asList(String.valueOf(p.getLastBuy()),
					String.valueOf(p.getLastSell()), ids(p.getRecent()).toString()));
			}
		}));
		return out;
	}

	private static Map<String, Map<Integer, List<String>>> full(Ledger hot)
	{
		Map<String, Map<Integer, List<TradeRecord>>> by = new HashMap<>();
		for (TradeRecord t : hot.trades().values())
		{
			if (t.getAccount() != null && t.getFilledQty() > 0 && !t.isDeleted() && !t.isExcluded())
			{
				by.computeIfAbsent(t.getAccount(), k -> new HashMap<>()).computeIfAbsent(t.getItemId(), k -> new ArrayList<>()).add(t);
			}
		}
		Map<String, Map<Integer, LastPrices>> m = new HashMap<>();
		by.forEach((a, byItem) -> byItem.forEach((item, list) ->
		{
			list.sort(SnapshotPublisher.TRADE_ORDER);
			TradeRecord buy = null;
			TradeRecord sell = null;
			for (TradeRecord t : list)
			{
				if (t.isBuy())
				{
					buy = t;
				}
				else
				{
					sell = t;
				}
			}
			m.computeIfAbsent(a, k -> new HashMap<>()).put(item, new LastPrices(buy, sell, null, null,
				list.subList(Math.max(0, list.size() - LastPrices.RECENT), list.size())));
		}));
		return trades(m);
	}

	private static java.util.List<TradeRecord> open(LedgerEngine e)
	{
		return e.slotTrades(A).stream().filter(t -> t.getState() == TradeState.ACTIVE).collect(java.util.stream.Collectors.toList());
	}
}
