package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.A;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.B;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.H;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.T;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.WHIP;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.trade;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Sync: which results a PC writes when accounts are linked. A transfer gives the other account a lot of its own, so each account's
 * results are written by the PC that writes that account. The members of a group share units, so theirs are written only by a PC that
 * writes them all. Without sync nothing of this applies.
 */
public class LinkedAccountsWriterTest
{
	private static final long DAY = Ledger.DAY_MS;

	private final InMemoryLedgerStore store = new InMemoryLedgerStore();
	private final AtomicLong clock = new AtomicLong(T + 4 * H);
	private LedgerEngine e;

	private void begin(boolean sync)
	{
		e = EngineKit.engine(store, clock, DAY);
		e.setSyncFollow(sync);
		e.open().join();
	}

	/** B buys 5, A sells 2 it doesn't have. */
	private void trades()
	{
		e.append(B, trade(B, "buy", WHIP, true, 5, 5_000_000, T + H)).join();
		e.append(A, trade(A, "sale", WHIP, false, 2, 2_400_000, T + 3 * H)).join();
	}

	private DecisionRecord bought(Long reverted)
	{
		return DecisionRecord.builder().id("move").account(B).type(DecisionType.EDIT).op(DecisionOp.TRANSFER).ref("f:buy:0").from(0L).to(2L)
			.toAccount(A).madeAt(T + 2 * H).modifiedAt(clock.get()).revertedAt(reverted).origin(Origin.USER).build();
	}

	/** The live results in one journal: whose, kind and profit. */
	private List<String> in(String journal) throws IOException
	{
		LiveTransactions<TransactionRecord> live = new LiveTransactions<>();
		store.loadAll(journal, s -> live.add(s.getRecord(), s.getRecord() instanceof TransactionRecord ? (TransactionRecord) s.getRecord() : null));
		List<String> out = new ArrayList<>();
		live.all().forEach(x -> out.add((A.equals(x.getAccount()) ? "A " : "B ") + x.getType() + " " + x.getProfit()));
		Collections.sort(out);
		return out;
	}

	private static String flip(String account, long profit)
	{
		return account + " " + TxKind.FLIP + " " + profit;
	}

	private static final long PROFIT = 2_400_000 - 2_000_000 - 48_000;

	/** Main's PC writes what Main made of a unit bought on Alt; the transfer itself is Alt's, and waits for Alt's writer. */
	@Test
	public void eachAccountOfATransferHasItsOwnWriter() throws Exception
	{
		begin(true);
		e.setSyncWriter(A, true).join();
		trades();
		e.apply(B, bought(null), WHIP).join();
		assertEquals(Collections.singletonList(flip("A", PROFIT)), in(A));
		assertEquals("nothing of A in B's journal, nothing written for B", Collections.emptyList(), in(B));
		assertEquals("B's lease is asked for", Collections.singleton(B), e.waitingForWriter());

		// B's writer is another PC; this one becomes it
		assertTrue(e.setSyncWriter(B, true).join().stream().anyMatch(s -> s.getRecord() instanceof TransactionRecord));
		assertEquals(Collections.singletonList("B " + TxKind.TRANSFER + " 0"), in(B));
		assertEquals(Collections.singletonList(flip("A", PROFIT)), in(A));
		assertEquals(Collections.emptySet(), e.waitingForWriter());
	}

	/** The other way round: Alt's PC writes the transfer and nothing of Main, also with the very first link between the two. */
	@Test
	public void theFirstLinkIsInTheSameBatch() throws Exception
	{
		begin(true);
		e.setSyncWriter(B, true).join();
		trades();
		e.apply(B, bought(null), WHIP).join();
		assertEquals(Collections.singletonList("B " + TxKind.TRANSFER + " 0"), in(B));
		assertEquals("Main's flip is its writer's", Collections.emptyList(), in(A));
		assertTrue(e.waitingForWriter().contains(A));
	}

	/** The answer is taken back a month later: the void goes where the flip is, though that is no longer in memory. */
	@Test
	public void anOldFlipIsVoidedByItsOwnWriter() throws Exception
	{
		for (String writes : new String[]{A, B})
		{
			LinkedAccountsWriterTest t = new LinkedAccountsWriterTest();
			t.begin(true);
			t.e.setSyncWriterAll(true).join();
			t.trades();
			t.e.apply(B, t.bought(null), WHIP).join();
			assertEquals(Collections.singletonList(flip("A", PROFIT)), t.in(A));
			t.clock.set(T + 40 * DAY);
			t.e.close();
			t.begin(true);
			t.e.setSyncWriter(writes, true).join();
			t.e.apply(B, t.bought(t.clock.get()), WHIP).join();
			assertEquals("written by the PC of " + (writes.equals(A) ? "A" : "B"), writes.equals(A) ? Collections.emptyList()
				: Collections.singletonList(flip("A", PROFIT)), t.in(A));
			assertEquals(writes.equals(B) ? Collections.emptyList() : Collections.singletonList("B " + TxKind.TRANSFER + " 0"), t.in(B));
			assertTrue(t.e.waitingForWriter().contains(writes.equals(A) ? B : A));
			t.e.setSyncWriterAll(true).join();
			assertEquals(Collections.emptyList(), t.in(A));
			assertEquals(Collections.emptyList(), t.in(B));
		}
	}

	/**
	 * Another PC, which plays B only, took the move back. It can't write what that changes for A, so a PC that plays A asks for A's
	 * lease. A trade or choice another PC made for an account of its own is no reason to: that PC writes it.
	 */
	@Test
	public void anotherPcChangedALinkedAccount() throws Exception
	{
		begin(true);
		e.setSyncWriterAll(true).join();
		trades();
		e.apply(B, bought(null), WHIP).join();
		e.setSyncWriterAll(false).join();
		clock.addAndGet(H);
		pull(A, trade(A, "sale2", 561, false, 2, 2_400_000, T + 3 * H).get(0), 561);
		assertEquals("a sale of A alone", Collections.emptySet(), e.waitingForWriter());
		pull(B, bought(clock.get()), WHIP);
		assertEquals(new java.util.TreeSet<>(java.util.Arrays.asList(A, B)), e.waitingForWriter());
		e.setSyncWriter(A, true).join();
		assertEquals("A's flip is gone", Collections.emptyList(), in(A));
	}

	private void pull(String account, com.flippingutilities.v2.model.LedgerRecord r, int item)
	{
		e.appendRemote(account, Collections.singletonList(StoredRecord.of(clock.get(), new int[]{item}, r))).join();
		e.settleRemote().join();
	}

	/** Groups aren't in 2.0's sync ({@code LatentFeatures.GROUPS_READY}), but the engine has them: the old rule holds for them. */
	@Test
	public void aGroupIsWrittenByOnePcOnly() throws Exception
	{
		begin(true);
		e.append(A, Collections.singletonList(GroupRecord.builder().id("g1").name("g").member(A).member(B).build())).join();
		e.setSyncWriter(A, true).join();
		trades();
		assertEquals("A sold units of B: another PC could have sold them on B", Collections.emptyList(), in(A));
		assertEquals("B's lease is what misses", Collections.singleton(B), e.waitingForWriter());
		e.setSyncWriter(B, true).join();
		assertEquals(Collections.singletonList(flip("A", PROFIT)), in(A));
		assertEquals(Collections.emptySet(), e.waitingForWriter());
	}

	/** Without sync, with sync on one PC, and with two writers one after the other: the same results. */
	@Test
	public void theResultsAreTheSameAsWithoutSync() throws Exception
	{
		List<List<String>> all = new ArrayList<>();
		for (int how = 0; how < 3; how++)
		{
			LinkedAccountsWriterTest t = new LinkedAccountsWriterTest();
			t.begin(how > 0);
			if (how == 1)
			{
				t.e.setSyncWriterAll(true).join();
			}
			if (how == 2)
			{
				t.e.setSyncWriter(A, true).join();
			}
			t.trades();
			t.e.apply(B, t.bought(null), WHIP).join();
			t.clock.addAndGet(1000); // (the sale was recorded after the answer)
			t.e.append(B, trade(B, "sale2", WHIP, false, 3, 3_300_000, T + 4 * H)).join();
			if (how == 2)
			{
				t.e.setSyncWriter(B, true).join();
			}
			all.add(EngineKit.signatures(EngineKit.journaled(t.store).values()));
		}
		assertEquals("a transfer and two flips", 3, all.get(0).size());
		assertEquals("one PC with sync", all.get(0), all.get(1));
		assertEquals("one writer after the other", all.get(0), all.get(2));
	}
}
