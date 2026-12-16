package com.flippingutilities.v2.ledger;

import com.flippingutilities.sync.Trade;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

/**
 * The engine facade (hot ledger + component ledgers + derived state) must journal exactly what one plain
 * {@link Ledger} holding everything derives from the same lines, whatever the path: in order, late data, a reopen from
 * derived state, a crash before the derived state was saved, a rebuild without it.
 */
public class LedgerEngineTest
{
	static final int SEEDS = 30;

	private static Ledger plain(long window, List<EquivalenceKit.Line> lines)
	{
		return EquivalenceKit.feed(new Ledger(window, IdSource.sequential("p"), PriceSource.NONE), lines);
	}

	private static void assertSame(String where, Ledger want, InMemoryLedgerStore store, LedgerEngine e) throws Exception
	{
		List<String> w = EngineKit.signatures(want.transactions());
		List<String> g = EngineKit.signatures(EngineKit.journaled(store).values());
		if (!w.equals(g))
		{
			List<String> missing = new ArrayList<>(w);
			missing.removeAll(g);
			List<String> extra = new ArrayList<>(g);
			extra.removeAll(w);
			assertEquals(where + ": transactions (missing vs extra)", missing.toString(), extra.toString());
		}
		assertEquals(where + ": open lots", EngineKit.lots(want.openLots()), EngineKit.lots(e.hotLedger().openLots()));
		long unresolved = 0;
		long profit = 0;
		for (String a : store.accounts())
		{
			for (DerivedState.MonthItemTotals r : e.indexRows(a))
			{
				unresolved += r.getMissingQty();
				profit += r.getProfit();
			}
		}
		assertEquals(where + ": index profit", want.profit(), profit);
		assertEquals(where + ": index unresolved", EngineKit.unresolvedQty(want), unresolved);
		assertEquals(where + ": stored transactions were reconciled", 0, e.stats.repairs);
	}

	@Test
	public void inOrderJournalsWhatOneLedgerDerives() throws Exception
	{
		for (int seed = 1; seed <= SEEDS; seed++)
		{
			List<EquivalenceKit.Line> lines = EquivalenceKit.lines(EquivalenceKit.randomTrades(new Random(seed), 300), false);
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			AtomicLong clock = new AtomicLong(EquivalenceKit.T0);
			LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
			EngineKit.feed(e, clock, lines);
			assertSame("seed " + seed, plain(Ledger.DAY_MS, lines), store, e);
			assertEquals("in order: hot path only", 0, e.stats.componentBuilds);
		}
	}

	@Test
	public void reopenFromDerivedStateContinuesExactly() throws Exception
	{
		for (int seed = 1; seed <= SEEDS; seed++)
		{
			List<EquivalenceKit.Line> lines = EquivalenceKit.lines(EquivalenceKit.randomTrades(new Random(seed), 300), false);
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			AtomicLong clock = new AtomicLong(EquivalenceKit.T0);
			LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
			int half = lines.size() / 2 & ~1;
			EngineKit.feed(e, clock, lines.subList(0, half));
			e.flush().join();
			// a month later: the first half is outside the hot window, only open lots + watermarks come back
			clock.addAndGet(62L * Ledger.DAY_MS);
			LedgerEngine e2 = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e2.open().join();
			assertEquals(0, e2.stats.componentBuilds);
			List<EquivalenceKit.Line> rest = shift(lines.subList(half, lines.size()), 62L * Ledger.DAY_MS);
			EngineKit.feed(e2, clock, rest);
			List<EquivalenceKit.Line> all = new ArrayList<>(lines.subList(0, half));
			all.addAll(rest);
			assertSame("seed " + seed, plain(Ledger.DAY_MS, all), store, e2);
			assertEquals("seed " + seed + ": in order after a reopen: hot path only", 0, e2.stats.componentBuilds);
		}
	}

	@Test
	public void crashBeforeDerivedStateRefreshesTheTail() throws Exception
	{
		for (int seed = 1; seed <= SEEDS; seed++)
		{
			List<EquivalenceKit.Line> lines = EquivalenceKit.lines(EquivalenceKit.randomTrades(new Random(seed), 300), false);
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			AtomicLong clock = new AtomicLong(EquivalenceKit.T0);
			LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
			int third = lines.size() / 3 & ~1;
			EngineKit.feed(e, clock, lines.subList(0, third));
			e.flush().join();
			EngineKit.feed(e, clock, lines.subList(third, 2 * third)); // journaled, derived state not saved
			LedgerEngine e2 = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e2.open().join();
			EngineKit.feed(e2, clock, lines.subList(2 * third, lines.size()));
			assertSame("seed " + seed, plain(Ledger.DAY_MS, lines), store, e2);
		}
	}

	@Test
	public void rebuildWithoutDerivedStateEqualsSavedState() throws Exception
	{
		for (int seed = 1; seed <= SEEDS; seed++)
		{
			List<EquivalenceKit.Line> lines = EquivalenceKit.delay(
				EquivalenceKit.lines(EquivalenceKit.randomTrades(new Random(seed), 300), false), new Random(seed), 0.1,
				6 * 3_600_000L);
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			AtomicLong clock = new AtomicLong(EquivalenceKit.T0);
			LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
			EngineKit.feed(e, clock, lines);
			e.flush().join();
			LedgerEngine e2 = EngineKit.engine(EngineKit.withoutDerived(store), clock, Ledger.DAY_MS);
			e2.open().join();
			assertTrue(e2.stats.rebuiltAccounts > 0);
			assertSame("seed " + seed, plain(Ledger.DAY_MS, lines), store, e2);
			for (String a : store.accounts())
			{
				assertEquals(e.indexRows(a), e2.indexRows(a));
			}
		}
	}

	@Test
	public void lateDataWithinWindowRunsOnComponentLedgers() throws Exception
	{
		long builds = 0;
		for (int seed = 1; seed <= SEEDS; seed++)
		{
			List<EquivalenceKit.Line> lines = EquivalenceKit.delay(
				EquivalenceKit.lines(EquivalenceKit.randomTrades(new Random(seed), 300), false), new Random(seed * 31L + 7), 0.1,
				6 * 3_600_000L);
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			AtomicLong clock = new AtomicLong(EquivalenceKit.T0);
			LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
			// reopen often so most books are stubs when late data arrives
			for (int i = 0; i < lines.size(); i += 100)
			{
				EngineKit.feed(e, clock, lines.subList(i, Math.min(lines.size(), i + 100)));
				e.flush().join();
				builds += e.stats.componentBuilds;
				e = EngineKit.engine(store, clock, Ledger.DAY_MS);
				e.open().join();
			}
			assertSame("seed " + seed, plain(Ledger.DAY_MS, lines), store, e);
		}
		assertTrue(builds > 0);
		System.out.printf("[engine] late data within the window: %d component recalculations over %d seeds, all equal%n",
			builds, SEEDS);
	}

	@Test
	public void lateDataBeyondWindowSuggestsAndAcceptingMatchesOneLedger() throws Exception
	{
		for (int seed = 1; seed <= SEEDS; seed++)
		{
			List<EquivalenceKit.Line> lines = EquivalenceKit.delay(
				EquivalenceKit.lines(EquivalenceKit.randomTrades(new Random(seed), 300), false), new Random(seed * 31L + 7), 0.1,
				6 * 3_600_000L);
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			AtomicLong clock = new AtomicLong(EquivalenceKit.T0);
			LedgerEngine e = EngineKit.engine(store, clock, 0);
			e.open().join();
			EngineKit.feed(e, clock, lines);
			Ledger want = plain(0, lines);
			assertSame("seed " + seed + " before review", want, store, e);
			assertEquals(EngineKit.signatures(new ArrayList<>()).size(), 0);
			long at = EquivalenceKit.T0 + 400L * Ledger.DAY_MS;
			clock.set(at);
			int n = 0;
			List<SuggestionRecord> sugs = new ArrayList<>(e.snapshot().getSuggestions());
			assertEquals(want.suggestions().size(), sugs.size());
			for (SuggestionRecord s : sugs)
			{
				DecisionRecord d = s.getGuess().toBuilder().id("d-" + (++n)).madeAt(at).origin(Origin.USER).build();
				String acct = d.getAccount();
				e.apply(acct, d, s.getItemId()).join();
				want.apply(acct, d, at);
			}
			assertTrue(e.snapshot().getSuggestions().isEmpty());
			assertSame("seed " + seed + " after accepting", want, store, e);
		}
	}

	@Test
	public void previewIsWhatApplyJournals() throws Exception
	{
		for (int seed = 1; seed <= 10; seed++)
		{
			List<Trade> trades = EquivalenceKit.randomTrades(new Random(seed), 300);
			List<EquivalenceKit.Line> lines = EquivalenceKit.lines(trades, false);
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			AtomicLong clock = new AtomicLong(EquivalenceKit.T0);
			LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
			EngineKit.feed(e, clock, lines);
			// delete an early buy: every later sale of that item re-matches
			TradeRecord buy = null;
			for (EquivalenceKit.Line l : lines)
			{
				if (l.record instanceof TradeRecord && ((TradeRecord) l.record).isBuy())
				{
					buy = (TradeRecord) l.record;
					break;
				}
			}
			clock.addAndGet(Ledger.DAY_MS);
			DecisionRecord d = DecisionRecord.builder().id("del").type(DecisionType.EDIT).op(DecisionOp.DELETE_TRADE)
				.account(buy.getAccount()).tradeId(buy.getId()).madeAt(clock.get()).origin(Origin.USER).build();
			Preview p = e.preview(buy.getAccount(), d, buy.getItemId()).join();
			Preview a = e.apply(buy.getAccount(), d, buy.getItemId()).join();
			assertEquals(EngineKit.signatures(p.getAdded()), EngineKit.signatures(a.getAdded()));
			assertEquals(EngineKit.signatures(p.getRemoved()), EngineKit.signatures(a.getRemoved()));
			assertEquals(p.getProfitDelta(), a.getProfitDelta());
			assertEquals(p.getUnresolvedQtyDelta(), a.getUnresolvedQtyDelta());
			assertEquals(p.getLots(), a.getLots());
			assertTrue("seed " + seed, !a.getRemoved().isEmpty() || !a.getLots().isEmpty());
			List<EquivalenceKit.Line> all = new ArrayList<>(lines);
			all.add(new EquivalenceKit.Line(d, clock.get(), clock.get()));
			assertSame("seed " + seed, plain(Ledger.DAY_MS, all), store, e);
			long sum = 0;
			for (TransactionRecord x : a.getAdded())
			{
				sum += x.getProfit() == null ? 0 : x.getProfit();
			}
			for (TransactionRecord x : a.getRemoved())
			{
				sum -= x.getProfit() == null ? 0 : x.getProfit();
			}
			assertEquals(sum, a.getProfitDelta());
		}
	}

	static List<EquivalenceKit.Line> shift(List<EquivalenceKit.Line> lines, long by)
	{
		List<EquivalenceKit.Line> out = new ArrayList<>();
		for (EquivalenceKit.Line l : lines)
		{
			com.flippingutilities.v2.model.LedgerRecord r = l.record;
			if (r instanceof TradeRecord)
			{
				TradeRecord t = (TradeRecord) r;
				r = t.toBuilder().createdAt(t.getCreatedAt() + by).updatedAt(t.getUpdatedAt() + by).build();
			}
			else if (r instanceof com.flippingutilities.v2.model.FillRecord)
			{
				com.flippingutilities.v2.model.FillRecord f = (com.flippingutilities.v2.model.FillRecord) r;
				r = f.toBuilder().atMin(f.getAtMin() + by).atMax(f.getAtMax() + by).build();
			}
			out.add(new EquivalenceKit.Line(r, l.arrivedAt + by, l.orderTime + by));
		}
		return out;
	}
}
