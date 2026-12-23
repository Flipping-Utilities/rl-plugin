package com.flippingutilities.v2.ledger;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Assume;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Goal 2 of the fast bulk answers: a long bulk answer doesn't block live trades. A threaded engine holds one item with a
 * long history (one large component) and many small ones; a bulk answer writes off every old lot of each (one group
 * per item). While it runs on a worker thread, trades of another item arrive every few milliseconds: each is journaled
 * and in the snapshot within the normal per-trade budget, because the ledger thread only reads and writes a slice of
 * groups at a time and the recalculations run on the worker. Counted is what the ledger thread worked from a trade's arrival until
 * it is recorded (CPU time): a busy machine makes everybody wait, and says nothing about the slices. The end state equals the trades and the answer applied
 * one after the other.
 */
@Category(SlowTests.class)
public class BulkWhileTradingTest
{
	static final String A = "1000000000000000001";
	static final int BIG = 4151;
	static final int LIVE = 2;
	static final long T0 = EquivalenceKit.T0;
	static final long M = 60_000L;
	/** What the ledger thread may work before a trade is recorded during the answer (a slice is 40 ms; the per-trade budget is ~50 ms). */
	static final long BUDGET_MS = 250;
	/** What it may wait in all, on a busy machine too. */
	static final long CLOCK_MS = 2_000;

	@Test
	public void tradesDuringALongBulkAnswerArePrompt() throws Exception
	{
		List<Object[]> history = history();
		AtomicLong clock = new AtomicLong(T0);
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		LedgerEngine e = new LedgerEngine(store, LedgerEngine.Options.builder().clock(clock::get).ids(IdSource.sequential("w"))
			.autoRematchWindowMs(Ledger.DAY_MS).build());
		feed(e, store, clock, history);
		long repairs = e.stats.repairs; // the open derives the journal written below it for the first time
		long at = clock.get() + 60 * M;
		clock.set(at);
		List<List<DecisionRecord>> answer = answer(e, at);
		List<LedgerEngine.Group> groups = new ArrayList<>();
		for (List<DecisionRecord> g : answer)
		{
			groups.add(new LedgerEngine.Group(A, g, g.get(0).getItemId()));
		}

		// the old path for scale: the large component recalculated in one ledger-thread command
		java.lang.management.ThreadMXBean threads = java.lang.management.ManagementFactory.getThreadMXBean();
		long ledgerThread = e.submit(() -> Thread.currentThread().getId()).join();
		long t0 = threads.getThreadCpuTime(ledgerThread);
		e.previewAll(A, answer.get(0), BIG).join();
		long oneCommandMs = (threads.getThreadCpuTime(ledgerThread) - t0) / 1_000_000;

		if (Boolean.getBoolean("v2.bulkTrading.alone"))
		{
			long a0 = System.nanoTime();
			e.prepare(groups, Long.MAX_VALUE);
			long a1 = System.nanoTime();
			e.commit(groups, true);
			System.out.printf("alone: prepare %d ms, commit %d ms, one command %d ms, %d groups, big lines %d%n", (a1 - a0) / 1_000_000,
				(System.nanoTime() - a1) / 1_000_000, oneCommandMs, groups.size(), groups.get(0).lines());
			return;
		}
		CompletableFuture<Void> bulk = CompletableFuture.runAsync(() -> {
			e.prepare(groups, Long.MAX_VALUE);
			e.commit(groups, true);
		});
		List<Long> waits = new ArrayList<>();
		List<Object[]> live = new ArrayList<>();
		int n = 0;
		long waited = 0;
		while (!bulk.isDone() || n < 5)
		{
			Object[][] trade = trade("live" + n, LIVE, n % 3 != 0, 1 + n % 4, 1_000 + n, at + n);
			long s = threads.getThreadCpuTime(ledgerThread);
			long w = System.nanoTime();
			for (Object[] o : trade)
			{
				e.append(A, Collections.singletonList((LedgerRecord) o[1])).join();
				live.add(o);
			}
			waits.add((threads.getThreadCpuTime(ledgerThread) - s) / 1_000_000);
			waited = Math.max(waited, (System.nanoTime() - w) / 1_000_000);
			n++;
			Thread.sleep(5);
		}
		bulk.join();
		long worst = Collections.max(waits);
		System.out.printf("one ledger-thread command for the large group: %d ms; %d trades during the answer, worst %d ms (%d ms on the clock); all %s%n",
			oneCommandMs, n, worst, waited, waits);
		// on a fast machine the large group may finish inside the budget anyway: then there is nothing to show
		Assume.assumeTrue("the large group alone takes longer than a trade may wait: " + oneCommandMs, oneCommandMs > BUDGET_MS);
		// sliced: a trade waits for a slice, never for the whole recalculation. A slow machine works longer on a slice too, so the
		// bound is the budget or half the unsliced command, whichever is larger
		long bound = Math.max(BUDGET_MS, oneCommandMs / 2);
		assertTrue("every trade during the answer within " + bound + " ms (one command " + oneCommandMs + " ms), worst " + worst,
			worst <= bound);
		// CPU time doesn't see a wait for a lock or for the disk
		assertTrue("a trade waited " + waited + " ms on the clock", waited <= CLOCK_MS);
		for (LedgerEngine.Group g : groups)
		{
			assertTrue("every group written: " + g.getError(), g.isCommitted());
		}
		// each trade journaled and in the snapshot
		long[] liveFills = {0};
		store.loadAll(A, s -> liveFills[0] += s.getRecord() instanceof FillRecord
			&& ((FillRecord) s.getRecord()).getTradeId().startsWith("live") ? 1 : 0);
		assertEquals(n, liveFills[0]);
		assertTrue(e.snapshot().getPositions().get(A).containsKey(LIVE));

		// same as the trades and the answer one after the other
		AtomicLong clock2 = new AtomicLong(T0);
		InMemoryLedgerStore store2 = new InMemoryLedgerStore();
		LedgerEngine seq = new LedgerEngine(store2, LedgerEngine.Options.builder().inline(true).clock(clock2::get)
			.ids(IdSource.sequential("s")).autoRematchWindowMs(Ledger.DAY_MS).build());
		feed(seq, store2, clock2, history);
		clock2.set(at);
		for (List<DecisionRecord> g : answer)
		{
			seq.applyAll(A, g, g.get(0).getItemId()).join();
		}
		for (Object[] o : live)
		{
			seq.append(A, Collections.singletonList((LedgerRecord) o[1])).join();
		}
		e.flush().join();
		assertEquals(EngineKit.signatures(EngineKit.journaled(store2).values()), EngineKit.signatures(EngineKit.journaled(store).values()));
		assertEquals(EngineKit.lots(seq.hotLedger().openLots()), EngineKit.lots(e.hotLedger().openLots()));
		assertEquals(seq.totals(0, LedgerEngine.MAX_TOTALS_MS, null).join().getTotal(),
			e.totals(0, LedgerEngine.MAX_TOTALS_MS, null).join().getTotal());
		assertEquals("no repair", repairs, e.stats.repairs);
		e.close();
	}

	/** One item with a long history (buys, and sales of most of them) and 120 small items with a few buys each. */
	static List<Object[]> history()
	{
		List<Object[]> out = new ArrayList<>();
		long t = T0;
		int k = 0;
		for (int i = 0; i < Integer.getInteger("v2.bulkTrading.size", 20_000); i++)
		{
			t += M;
			boolean buy = i % 3 != 2;
			for (Object[] o : trade("b" + (k++), BIG, buy, 2, 1_000 + i % 50, t))
			{
				out.add(o);
			}
		}
		for (int item = 100; item < 220; item++)
		{
			for (int i = 0; i < 4; i++)
			{
				t += M;
				for (Object[] o : trade("s" + (k++), item, i != 3, 1 + i, 500 + item, t))
				{
					out.add(o);
				}
			}
		}
		return out;
	}

	static Object[][] trade(String id, int item, boolean buy, long qty, long price, long at)
	{
		TradeRecord tr = TradeRecord.builder().id(id).account(A).itemId(item).buy(buy).totalQty(qty).filledQty(qty)
			.spent(qty * price).state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).build();
		FillRecord f = FillRecord.builder().tradeId(id).seq(0).account(A).itemId(item).buy(buy).qty(qty).spent(qty * price)
			.atMin(at).atMax(at).quality(Quality.LIVE).build();
		return new Object[][]{{at, tr}, {at, f}};
	}

	/** The history written straight to the journal, derived by the engine's open (a rebuild): fast for a long one. */
	static void feed(LedgerEngine e, InMemoryLedgerStore store, AtomicLong clock, List<Object[]> lines)
	{
		List<StoredRecord> batch = new ArrayList<>();
		for (Object[] o : lines)
		{
			LedgerRecord r = (LedgerRecord) o[1];
			int item = r instanceof FillRecord ? ((FillRecord) r).getItemId() : ((TradeRecord) r).getItemId();
			batch.add(StoredRecord.of((Long) o[0], new int[]{item}, r));
			clock.set((Long) o[0]);
		}
		store.append(A, batch);
		e.open().join();
	}

	/** "Used up" on every open lot, one group per item (the large item first). */
	static List<List<DecisionRecord>> answer(LedgerEngine e, long at)
	{
		Map<Integer, List<DecisionRecord>> byItem = new TreeMap<>(java.util.Comparator.comparing((Integer i) -> i != BIG).thenComparing(i -> i));
		int id = 0;
		for (Ledger.OpenUnits u : e.hotLedger().openLots())
		{
			byItem.computeIfAbsent(u.itemId, x -> new ArrayList<>()).add(DecisionRecord.builder().id("u" + (id++)).account(A)
				.type(DecisionType.ANSWER).op(DecisionOp.WRITEOFF).writeoffMode(WriteoffMode.LOSS).reason("consumed").ref(u.ref)
				.from(u.from).to(u.to).itemId(u.itemId).madeAt(at).modifiedAt(at).origin(Origin.BULK).build());
		}
		return new ArrayList<>(byItem.values());
	}
}
