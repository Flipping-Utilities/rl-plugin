package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.TxState;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

/**
 * Decisions through the engine facade with a reopen (stub books from derived state) between every step: swap to a
 * reverse flip and undo it, a recipe from the W8 seam, and the snapshot's positions.
 */
public class EngineDecisionsTest
{
	static final String A = "1000000000000000001";
	static final long T = EquivalenceKit.T0;
	static final long H = 3_600_000L;

	static List<LedgerRecord> trade(String id, int item, boolean buy, long qty, long spent, long at)
	{
		return Arrays.asList(
			TradeRecord.builder().id(id).account(A).itemId(item).buy(buy).totalQty(qty).filledQty(qty).spent(spent)
				.state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).build(),
			FillRecord.builder().tradeId(id).seq(0).account(A).itemId(item).buy(buy).qty(qty).spent(spent).atMin(at).atMax(at)
				.quality(Quality.LIVE).build());
	}

	private static final class Session
	{
		final InMemoryLedgerStore store = new InMemoryLedgerStore();
		final AtomicLong clock = new AtomicLong(T);
		final Ledger plain = new Ledger(Ledger.DAY_MS, IdSource.sequential("p"), PriceSource.NONE);
		LedgerEngine e;

		Session()
		{
			reopen();
		}

		void reopen()
		{
			if (e != null)
			{
				e.flush().join();
			}
			e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
		}

		void facts(List<LedgerRecord> rs, long at)
		{
			clock.set(at);
			for (LedgerRecord r : rs)
			{
				plain.apply(A, r, at);
			}
			e.append(A, rs).join();
			reopen();
		}

		Preview decide(DecisionRecord d, int item, long at)
		{
			clock.set(at);
			plain.apply(A, d, at);
			Preview p = e.apply(A, d, item).join();
			reopen();
			return p;
		}

		void check(String where) throws Exception
		{
			assertEquals(where, EngineKit.signatures(plain.transactions()), EngineKit.signatures(EngineKit.journaled(store).values()));
			assertEquals(where, EngineKit.lots(plain.openLots()), EngineKit.lots(e.hotLedger().openLots()));
			assertEquals(where, "[]", plain.checkInvariants().toString());
			assertEquals(where, 0, e.stats.repairs);
		}
	}

	@Test
	public void swapToReverseAndUndoAcrossReopens() throws Exception
	{
		Session s = new Session();
		s.facts(trade("b1", 11802, true, 1, 50_000_000, T), T);
		s.facts(trade("s1", 11802, false, 1, 60_000_000, T + 24 * H), T + 24 * H);
		s.facts(trade("b2", 11802, true, 1, 55_000_000, T + 48 * H), T + 48 * H);
		s.check("before");
		List<String> before = EngineKit.signatures(EngineKit.journaled(s.store).values());
		DecisionRecord swap = DecisionRecord.builder().id("d1").account(A).type(DecisionType.EDIT).op(DecisionOp.SWAP_REVERSE)
			.ref("f:s1:0").from(0L).to(1L).addRef("f:b2:0").pinned(true).madeAt(T + 49 * H).origin(Origin.USER).build();
		Preview p = s.decide(swap, 11802, T + 49 * H);
		s.check("swapped");
		assertTrue(EngineKit.journaled(s.store).values().stream().anyMatch(x -> x.getType() == TxKind.REVERSE));
		// the displaced buy is Kept (personal)
		LedgerPosition pos = s.e.snapshot().position(A, 11802);
		assertEquals(Long.valueOf(1), pos.getByPool().get(Pool.PERSONAL));
		assertEquals(1, p.getRemoved().size());
		s.decide(swap.toBuilder().revertedAt(T + 50 * H).build(), 11802, T + 50 * H);
		s.check("undone");
		assertEquals("undo restores the original pairing", before,
			EngineKit.signatures(EngineKit.journaled(s.store).values()));
	}

	@Test
	public void openShortClosedByALaterBuyAfterAReopen() throws Exception
	{
		Session s = new Session();
		s.facts(trade("b1", 11802, true, 2, 100_000_000, T), T);
		s.facts(trade("s1", 11802, false, 2, 120_000_000, T + H), T + H);
		DecisionRecord swap = DecisionRecord.builder().id("d1").account(A).type(DecisionType.EDIT).op(DecisionOp.SWAP_REVERSE)
			.ref("f:s1:0").from(0L).to(2L).pinned(true).madeAt(T + 2 * H).origin(Origin.USER).build();
		s.decide(swap, 11802, T + 2 * H);
		s.check("awaiting");
		assertTrue(EngineKit.journaled(s.store).values().stream().anyMatch(x -> x.getState() == TxState.AWAITING_REBUY));
		// the open short lives in derived state; one buy closes half of it in the hot ledger
		s.facts(trade("b2", 11802, true, 1, 52_000_000, T + 3 * H), T + 3 * H);
		s.check("half closed");
		s.facts(trade("b3", 11802, true, 1, 53_000_000, T + 4 * H), T + 4 * H);
		s.check("closed");
		assertTrue(EngineKit.journaled(s.store).values().stream().noneMatch(x -> x.getState() == TxState.AWAITING_REBUY));
	}

	@Test
	public void recipeFromTheCatalogSeam() throws Exception
	{
		RecipeCatalog catalog = id -> Optional.of(new RecipeCatalog.Template(id, 100, 2,
			Arrays.asList(new RecipeCatalog.Component(101, 1), new RecipeCatalog.Component(102, 3)), 500));
		Session s = new Session();
		List<LedgerRecord> buys = new ArrayList<>();
		buys.addAll(trade("a", 101, true, 10, 10_000, T));
		buys.addAll(trade("b", 102, true, 30, 3_000, T));
		s.facts(buys, T);
		s.facts(trade("p", 100, false, 3, 90_000, T + H), T + H);
		DecisionRecord d = RecipeCatalog.decision("d-r", A, catalog.recipe("r:101.102>100").get(), "f:p:0", 0, 3, T + 2 * H);
		Preview p = s.decide(d, 100, T + 2 * H);
		s.check("recipe");
		TransactionRecord x = p.getAdded().stream().filter(t -> t.getType() == TxKind.RECIPE).findFirst().get();
		// 3 units sold = 2 batches (4 made): 2 x item 101, 6 x item 102, 1000 gp other cost; one product unit is a craft lot
		assertEquals(2 * 1_000 + 6 * 100, (long) x.getCost());
		assertEquals(1000, x.getOtherCost());
		assertEquals(1, x.getMakes().size());
		assertTrue(x.getRetained() > 0);
		assertEquals(Long.valueOf(1), s.e.snapshot().position(A, 100).getByPool().get(Pool.FLIP));
		assertTrue(p.getItems().containsAll(Arrays.asList(100, 101, 102)));
		// undo
		s.decide(d.toBuilder().revertedAt(T + 3 * H).build(), 100, T + 3 * H);
		s.check("recipe undone");
		assertTrue(EngineKit.journaled(s.store).values().stream().noneMatch(t -> t.getType() == TxKind.RECIPE));
		assertEquals(Collections.emptyList(), new ArrayList<>(Collections.emptyList()));
	}

	@Test
	public void snapshotPositionsAndBreakEven() throws Exception
	{
		Session s = new Session();
		s.facts(trade("b1", 4151, true, 10, 1_000_000, T), T);
		s.facts(trade("s1", 4151, false, 4, 480_000, T + H), T + H);
		LedgerPosition p = s.e.snapshot().position(A, 4151);
		assertEquals(6, p.getHeldQty());
		assertEquals(600_000, p.getCostTotal());
		assertEquals(Long.valueOf(100_000), p.avgCost());
		assertEquals(Long.valueOf(T), p.getHeldSince());
		// 2% tax: the lowest price p with p - floor(p * 2%) >= 100,000
		long be = p.getBreakEven();
		assertTrue(be - com.flippingutilities.v2.model.Tax.taxFor(4151, be, T + H) >= 100_000);
		assertTrue(be - 1 - com.flippingutilities.v2.model.Tax.taxFor(4151, be - 1, T + H) < 100_000);
		assertEquals(1, s.e.snapshot().getRecent().size());
		PeriodTotals totals = s.e.totals(T, T + Ledger.DAY_MS, null).join();
		assertEquals(1, totals.getTotal().getCount());
		assertEquals(s.plain.profit(), totals.getTotal().getProfit());
	}
}
