package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

/**
 * Hybrid migration: v1 results before the freeze cutover ({@code acct.fz}) stay as journaled legacy transactions;
 * the engine never re-matches outflows before the cutover, and inflow units the legacy results don't use carry into
 * live matching after it.
 */
public class HybridFreezeTest
{
	static final String A = "1000000000000000001";
	static final int ITEM = 4151;
	static final long T = EquivalenceKit.T0;
	static final long H = 3_600_000L;

	static List<LedgerRecord> trade(String id, boolean buy, long qty, long spent, long at)
	{
		List<LedgerRecord> out = new ArrayList<>();
		out.add(TradeRecord.builder().id(id).account(A).itemId(ITEM).buy(buy).totalQty(qty).filledQty(qty).spent(spent)
			.state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).build());
		out.add(FillRecord.builder().tradeId(id).seq(0).account(A).itemId(ITEM).buy(buy).qty(qty).spent(spent).atMin(at)
			.atMax(at).quality(at < T + 10 * H ? Quality.LEGACY : Quality.LIVE).build());
		return out;
	}

	/** Migration output (acct with fz, converted facts, legacy results), then one live sale after the cutover. */
	static List<LedgerRecord> history(boolean numbersOnly)
	{
		List<LedgerRecord> h = new ArrayList<>();
		h.add(AccountRecord.builder().id(A).frozenBefore(T + 10 * H).build());
		h.addAll(trade("t1", true, 10, 1000, T + H));
		h.addAll(trade("t2", false, 6, 900, T + 2 * H));
		h.addAll(trade("t3", true, 5, 550, T + 3 * H));
		h.addAll(trade("t4", false, 7, 1120, T + 5 * H));
		// v1's numbers for t2 (its tax differs from v2's per-fill tax: frozen as is)
		h.add(TransactionRecord.builder().id("L1").account(A).type(TxKind.FLIP).method(Method.LEGACY).provenance("legacy@1")
			.input(Leg.of("f:t1:0", 0, 6)).output(Leg.of("f:t2:0", 0, 6)).cost(600L).proceeds(900L).tax(9).profit(291L)
			.openedAt(T + H).closedAt(T + 2 * H).build());
		if (numbersOnly)
		{
			// v1 matched t4 too, but the migration only kept its totals
			h.add(TransactionRecord.builder().id("L2").account(A).type(TxKind.FLIP).method(Method.LEGACY).provenance("legacy@1")
				.cost(700L).proceeds(1120L).tax(22).profit(398L).openedAt(T + H).closedAt(T + 5 * H).build());
		}
		h.addAll(trade("t5", false, 8, 1600, T + 12 * H));
		return h;
	}

	static long arrival(LedgerRecord r)
	{
		if (r instanceof FillRecord)
		{
			return ((FillRecord) r).getAtMax();
		}
		if (r instanceof TradeRecord)
		{
			return ((TradeRecord) r).getUpdatedAt();
		}
		return T + 9 * H; // the migration ran before the live sale
	}

	@Test
	public void legacyResultsStayAndUnusedUnitsCarryIn()
	{
		Ledger l = new Ledger(Ledger.DAY_MS, IdSource.sequential("x"), PriceSource.NONE);
		for (LedgerRecord r : history(false))
		{
			l.apply(A, r, Math.max(arrival(r), T + 9 * H));
		}
		assertEquals("[]", l.checkInvariants().toString());
		List<String> got = new ArrayList<>();
		for (TransactionRecord x : l.transactions())
		{
			got.add(x.getMethod().wire() + " " + x.getInputs() + " -> " + x.getOutputs() + " pf " + x.getProfit());
		}
		Collections.sort(got);
		// t4 (before the cutover, no legacy legs) is frozen: not matched, not a missing buy. t5 takes t1's 4 unused units
		// and 4 of t3 in FIFO order.
		assertEquals("[legacy [f:t1:0[0,6)] -> [f:t2:0[0,6)] pf 291, "
			+ "v2 [f:t1:0[6,10), f:t3:0[0,4)] -> [f:t5:0[0,8)] pf "
			+ l.transactions().stream().filter(x -> x.getMethod() == Method.V2).findFirst().get().getProfit() + "]", got.toString());
		assertEquals(0, EngineKit.unresolvedQty(l));
		assertEquals("{f:t3:0|FLIP=1}", EngineKit.lots(l.openLots()).toString());
	}

	/** m9: an account record older by mt than the one in force changes nothing, as on the site (last writer by mt). */
	@Test
	public void anOlderAccountRecordArrivingLaterChangesNothing()
	{
		Ledger l = new Ledger(Ledger.DAY_MS, IdSource.sequential("x"), PriceSource.NONE);
		l.apply(A, AccountRecord.builder().id(A).name(new AccountRecord.NameSince("new", 2)).modifiedAt(2L).build(), 10);
		l.apply(A, AccountRecord.builder().id(A).name(new AccountRecord.NameSince("old", 1)).modifiedAt(1L)
			.frozenBefore(T).build(), 20);
		assertEquals("new", l.accounts().get(A).currentName());
		assertEquals(null, l.accounts().get(A).getFrozenBefore());
		l.apply(A, AccountRecord.builder().id(A).name(new AccountRecord.NameSince("newer", 3)).modifiedAt(3L).build(), 30);
		assertEquals("newer", l.accounts().get(A).currentName());
	}

	@Test
	public void rematchNeverTouchesFrozenResults()
	{
		Ledger l = new Ledger(Ledger.DAY_MS, IdSource.sequential("x"), PriceSource.NONE);
		for (LedgerRecord r : history(false))
		{
			l.apply(A, r, Math.max(arrival(r), T + 9 * H));
		}
		List<String> before = EquivalenceTest.sorted(l.transactions());
		l.apply(A, com.flippingutilities.v2.model.DecisionRecord.builder().id("all").type(
			com.flippingutilities.v2.model.DecisionType.EDIT).op(com.flippingutilities.v2.model.DecisionOp.REMATCH).pinned(true)
			.madeAt(T + 20 * H).origin(com.flippingutilities.v2.model.Origin.USER).build(), T + 20 * H);
		assertEquals(before, EquivalenceTest.sorted(l.transactions()));
		assertEquals("[]", l.checkInvariants().toString());
	}

	@Test
	public void engineMatchesThePlainLedgerAndCountsNumbersOnlyResults() throws Exception
	{
		for (boolean reopen : new boolean[]{false, true})
		{
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			AtomicLong clock = new AtomicLong(T);
			LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
			Ledger want = new Ledger(Ledger.DAY_MS, IdSource.sequential("x"), PriceSource.NONE);
			for (LedgerRecord r : history(true))
			{
				long at = Math.max(arrival(r), T + 9 * H);
				clock.set(at);
				want.apply(A, r, at);
				e.append(A, Collections.singletonList(r)).join();
				if (reopen)
				{
					e.flush().join();
					e = EngineKit.engine(store, clock, Ledger.DAY_MS);
					e.open().join();
				}
			}
			Map<String, TransactionRecord> journaled = EngineKit.journaled(store);
			assertEquals(EngineKit.signatures(want.transactions()), EngineKit.signatures(journaled.values()));
			assertTrue(journaled.containsKey("L2"));
			long profit = 0;
			long missing = 0;
			for (DerivedState.MonthItemTotals r : e.indexRows(A))
			{
				profit += r.getProfit();
				missing += r.getMissingQty();
			}
			assertEquals("index = legacy (with and without legs) + v2", want.profit(), profit);
			assertEquals(0, missing);
			assertEquals(0, e.stats.repairs);
			// a rebuild from the journal alone gives the same index
			LedgerEngine r = EngineKit.engine(EngineKit.withoutDerived(store), clock, Ledger.DAY_MS);
			r.open().join();
			assertEquals(e.indexRows(A), r.indexRows(A));
			assertEquals(0, r.stats.repairs);
			assertEquals(EngineKit.lots(want.openLots()), EngineKit.lots(r.hotLedger().openLots()));
		}
	}

	@Test
	public void movingTheCutoverRecalculates() throws Exception
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(T);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		Ledger want = new Ledger(Ledger.DAY_MS, IdSource.sequential("x"), PriceSource.NONE);
		List<LedgerRecord> h = history(false);
		// the user drops the freeze (fz 0: nothing is before it; a record without fz keeps the cutover): t4 is matched now
		h.add(AccountRecord.builder().id(A).frozenBefore(0L).build());
		for (LedgerRecord r : h)
		{
			long at = Math.max(arrival(r), T + 9 * H);
			clock.set(at);
			want.apply(A, r, at);
			e.append(A, Collections.singletonList(r)).join();
		}
		assertEquals("[]", want.checkInvariants().toString());
		assertEquals(EngineKit.signatures(want.transactions()), EngineKit.signatures(EngineKit.journaled(store).values()));
		assertTrue(want.transactions().stream().anyMatch(x -> x.getOutputs().get(0).getRef().equals("f:t4:0")));
		System.out.println("[hybrid] after dropping the freeze: " + RecordCodec.encode(want.transactions().get(1)));
	}
}
