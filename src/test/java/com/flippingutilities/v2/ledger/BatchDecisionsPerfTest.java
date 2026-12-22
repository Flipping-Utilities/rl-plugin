package com.flippingutilities.v2.ledger;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * A bulk answer on one item: ~1,000 write-offs and moves of long-held lots (the shape of Unresolved's "long-held over
 * 1 year" group), previewed, applied and undone through the engine. One recalculation per batch: before, each decision
 * recalculated the item and every lookup scanned every decision (9 s / 11 s / 24 s here, and hours on the largest real
 * profile); now well under a second each. The budget is loose so a loaded CI machine passes.
 */
@Category(SlowTests.class)
public class BatchDecisionsPerfTest
{
	static final String A = EngineDecisionsTest.A;
	static final long T = EquivalenceKit.T0;
	static final long H = 3_600_000L;
	static final int ITEM = 4151;
	static final int DECISIONS = 1_000;
	static final long BUDGET_MS = 8_000;

	/** About {@code lots} buys of 3 over two years with a sale of 4 after every third: most lots stay partly open. */
	static List<LedgerRecord> history(int lots)
	{
		List<LedgerRecord> facts = new ArrayList<>();
		for (int i = 0; i < lots; i++)
		{
			long at = T + i * 12 * H;
			facts.addAll(EngineDecisionsTest.trade("b" + i, ITEM, true, 3, 3_000_000, at));
			if (i % 3 == 2)
			{
				facts.addAll(EngineDecisionsTest.trade("s" + i, ITEM, false, 4, 4_400_000, at + H));
			}
		}
		return facts;
	}

	/** A write-off or a move to Kept of each open run, until {@code n}. */
	static List<DecisionRecord> answers(List<Ledger.OpenUnits> open, int n, long at)
	{
		return answers(open, n, at, "d");
	}

	static List<DecisionRecord> answers(List<Ledger.OpenUnits> open, int n, long at, String prefix)
	{
		List<DecisionRecord> ds = new ArrayList<>();
		for (Ledger.OpenUnits o : open)
		{
			if (ds.size() >= n)
			{
				break;
			}
			int k = ds.size();
			DecisionRecord.DecisionRecordBuilder b = DecisionRecord.builder().id(prefix + k).account(A).type(DecisionType.ANSWER)
				.ref(o.ref).from(o.from).to(o.to).itemId(ITEM).madeAt(at).modifiedAt(at).origin(Origin.BULK);
			ds.add(k % 2 == 0 ? b.op(DecisionOp.WRITEOFF).writeoffMode(WriteoffMode.LOSS).build()
				: b.op(DecisionOp.MOVE).pool(Pool.PERSONAL).build());
		}
		return ds;
	}

	static List<DecisionRecord> reverts(List<DecisionRecord> ds, long at)
	{
		List<DecisionRecord> out = new ArrayList<>();
		for (DecisionRecord d : ds)
		{
			out.add(d.toBuilder().revertedAt(at).modifiedAt(at).build());
		}
		return out;
	}

	/**
	 * Three clicks of the same bulk answer, each previewed, applied and undone: undone answers stay in the journal as
	 * reverted decisions, so each later click replays more of them (before, each click on a real group got slower).
	 */
	@Test
	public void aThousandDecisionsOnOneItem() throws Exception
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(T);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		int lots = DECISIONS * 9 / 5;
		long end = T + lots * 12 * H + 1000 * H;
		clock.set(end);
		e.append(A, history(lots)).join();
		List<String> before = EngineKit.signatures(EngineKit.journaled(store).values());
		for (int click = 0; click < 3; click++)
		{
			long at = end + click * 10;
			clock.set(at);
			List<DecisionRecord> ds = answers(e.hotLedger().openLots(), DECISIONS, at, "c" + click + "d");
			assertEquals(DECISIONS, ds.size());
			long t0 = System.nanoTime();
			Preview pv = e.previewAll(A, ds, ITEM).join();
			long t1 = System.nanoTime();
			Preview ap = e.applyAll(A, ds, ITEM).join();
			long t2 = System.nanoTime();
			clock.set(at + 1);
			e.applyAll(A, reverts(ds, at + 1), ITEM).join();
			long t3 = System.nanoTime();
			long preview = (t1 - t0) / 1_000_000, apply = (t2 - t1) / 1_000_000, undo = (t3 - t2) / 1_000_000;
			System.out.printf("click %d: %,d decisions on one item (%,d lots): preview %,d ms, apply %,d ms, undo %,d ms%n", click + 1,
				DECISIONS, lots, preview, apply, undo);
			assertEquals("written = preview", pv.getProfitDelta(), ap.getProfitDelta());
			assertEquals("undo is exact", before, EngineKit.signatures(EngineKit.journaled(store).values()));
			assertTrue("preview " + preview + " ms", preview < BUDGET_MS);
			assertTrue("apply " + apply + " ms", apply < BUDGET_MS);
			assertTrue("undo " + undo + " ms", undo < BUDGET_MS);
		}
		assertEquals(0, e.stats.repairs);
		e.close();
	}

	/** The batch is one recalculation, and so is its undo (not one per decision). */
	@Test
	public void oneRecalculationPerBatch()
	{
		Ledger l = new Ledger(Ledger.DAY_MS, IdSource.sequential("x"), PriceSource.NONE);
		int lots = 600;
		long end = T + lots * 12 * H + 1000 * H;
		for (LedgerRecord r : history(lots))
		{
			l.apply(A, r, end);
		}
		List<String> before = EngineKit.signatures(l.transactions());
		List<DecisionRecord> ds = answers(l.openLots(), 300, end);
		long r0 = l.stats.rematches;
		l.applyAll(A, ds, end, null);
		assertEquals("one recalculation for the batch", 1, l.stats.rematches - r0);
		assertEquals(150, l.transactions().size() - before.size());
		long r1 = l.stats.rematches;
		l.applyAll(A, reverts(ds, end + 1), end + 1, null);
		assertEquals("one recalculation for the undo", 1, l.stats.rematches - r1);
		assertEquals("undo is exact", before, EngineKit.signatures(l.transactions()));
	}
}
