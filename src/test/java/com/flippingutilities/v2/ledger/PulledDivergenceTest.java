package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.A;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.H;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.T;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.WHIP;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.trade;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Sync v2 follower accounts: what only pulled lines make this PC derive differently (another device's or the site's
 * results, a site-only account's v1 history) doesn't make it ask for the account's lease. Found on beta: a fresh PC that
 * pulled a user's history asked for the lease of every real account it never played. Its own work still does, and
 * becoming the writer still repairs both.
 */
public class PulledDivergenceTest
{
	private static LedgerEngine follower(InMemoryLedgerStore store)
	{
		LedgerEngine e = EngineKit.engine(store, new AtomicLong(T + 30 * H), Ledger.DAY_MS);
		e.setSyncFollow(true);
		e.open().join();
		return e;
	}

	/** A pulled buy and sale without the writer's transaction: a flip only this PC derives. */
	private static List<StoredRecord> pulledFlip(String prefix)
	{
		List<StoredRecord> lines = new ArrayList<>();
		for (LedgerRecord r : trade(prefix + "b", WHIP, true, 10, 10_000_000, T + H))
		{
			lines.add(StoredRecord.of(T + H, new int[]{WHIP}, r));
		}
		for (LedgerRecord r : trade(prefix + "s", WHIP, false, 10, 12_000_000, T + 2 * H))
		{
			lines.add(StoredRecord.of(T + 2 * H, new int[]{WHIP}, r));
		}
		return lines;
	}

	private static long transactions(List<StoredRecord> lines)
	{
		return lines.stream().filter(s -> s.getRecord() instanceof TransactionRecord).count();
	}

	@Test
	public void pulledLinesAloneDontAskForTheLease()
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		LedgerEngine e = follower(store);
		e.appendRemote(A, pulledFlip("p")).join();
		e.settleRemote().join();
		assertEquals("no lease wanted for pulled lines", Collections.emptySet(), e.waitingForWriter());

		// this PC becomes the writer (it plays the account): the divergence is repaired then
		List<StoredRecord> out = e.setSyncWriter(A, true).join();
		assertEquals("the writer journals the flip", 1, transactions(out));
	}

	@Test
	public void ownWorkStillAsksForTheLease()
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		LedgerEngine e = follower(store);
		e.appendRemote(A, pulledFlip("p")).join();
		e.settleRemote().join();
		List<LedgerRecord> mine = new ArrayList<>(trade("lb", WHIP, true, 5, 5_000_000, T + 3 * H));
		mine.addAll(trade("ls", WHIP, false, 5, 6_000_000, T + 4 * H));
		e.append(A, mine).join();
		assertTrue("this PC's trades wait for a writer", e.waitingForWriter().contains(A));

		List<StoredRecord> out = e.setSyncWriter(A, true).join();
		assertEquals("both flips journaled by the writer", 2, transactions(out));
		assertEquals(Collections.emptySet(), e.waitingForWriter());
	}

	/** Whoever hears of a settle's end can fail: the sync that waits for it, and the account's offers, go on. */
	@Test
	public void anErrorAfterASettleDoesntLeaveItOpen()
	{
		LedgerEngine e = follower(new InMemoryLedgerStore());
		e.onSettled(() ->
		{
			throw new AssertionError("settled boom");
		});
		e.addListener(s ->
		{
			throw new AssertionError("snapshot boom");
		});
		int[] told = {0};
		e.onSettled(() -> told[0]++);
		e.appendRemote(A, pulledFlip("p")).join();
		e.settleRemote().join();
		org.junit.Assert.assertFalse(e.isSettling(A));
		assertEquals(1, told[0]);
		e.append(A, trade("lb", WHIP, true, 5, 5_000_000, T + 3 * H)).join();
		assertEquals(5, e.snapshot().position(A, WHIP).getHeldQty());
	}

	/** The saved state has the results, the journal hasn't: after a restart that is still known, and the writer journals them. */
	@Test
	public void whatWaitsForAWriterIsKnownAfterARestart() throws Exception
	{
		for (boolean follows : new boolean[]{true, false})
		{
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			LedgerEngine e = follower(store);
			List<LedgerRecord> mine = new ArrayList<>(trade("lb", WHIP, true, 5, 5_000_000, T + 3 * H));
			mine.addAll(trade("ls", WHIP, false, 5, 6_000_000, T + 4 * H));
			e.append(A, mine).join();
			e.flush().join();
			e.close();
			assertEquals(0, EngineKit.journaled(store).size());

			LedgerEngine again = EngineKit.engine(store, new AtomicLong(T + 31 * H), Ledger.DAY_MS);
			again.setSyncFollow(follows);
			again.open().join();
			if (follows)
			{
				assertEquals("asks for the lease", Collections.singleton(A), again.waitingForWriter());
				assertEquals(1, transactions(again.setSyncWriter(A, true).join()));
			}
			assertEquals("follows " + follows, 1, EngineKit.journaled(store).size());
			again.flush().join();
			again.close();

			LedgerEngine third = follower(store);
			assertEquals("nothing waits any more", Collections.emptySet(), third.waitingForWriter());
			third.close();
		}
	}

	/** What waits is saved damaged: the account is calculated anew, which finds it again. */
	@Test
	public void whatWaitsIsDamaged() throws Exception
	{
		for (String w : new String[]{"{}", "[]", "{\"items\":[1],\"wide\":false}", "{\"items\":[\"x\"],\"wide\":false,\"ask\":true}"})
		{
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			LedgerEngine e = follower(store);
			List<LedgerRecord> mine = new ArrayList<>(trade("lb", WHIP, true, 5, 5_000_000, T + 3 * H));
			mine.addAll(trade("ls", WHIP, false, 5, 6_000_000, T + 4 * H));
			e.append(A, mine).join();
			e.flush().join();
			e.close();
			DerivedState d = store.loadDerived(A).get();
			com.google.gson.JsonObject o = new com.google.gson.JsonParser().parse(d.getEngineState()).getAsJsonObject();
			assertTrue(o.has("waits"));
			o.add("waits", new com.google.gson.JsonParser().parse(w));
			store.saveDerived(A, DerivedState.builder().engineVersion(d.getEngineVersion()).position(d.getPosition()).savedAt(d.getSavedAt())
				.lots(d.getLots()).index(d.getIndex()).engineState(o.toString()).build());
			LedgerEngine again = follower(store);
			assertEquals(w, Collections.singleton(A), again.waitingForWriter());
			assertEquals(w, 1, transactions(again.setSyncWriter(A, true).join()));
			again.close();
		}
	}
}
