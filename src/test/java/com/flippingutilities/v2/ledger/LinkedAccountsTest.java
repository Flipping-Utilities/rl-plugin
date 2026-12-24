package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * A sale's flip, and what voids it, can be in the journal of an account that is linked with the seller's only over a third one, and
 * stay there when no link is left. Random play over two accounts: {@code runtime.AcrossAccountsTest}.
 */
public class LinkedAccountsTest
{
	private static final String A = "1001", B = "1002", C = "1003";
	private static final int WHIP = 4151;
	private static final long H = 3_600_000L, T = 1_790_000_000_000L;

	private final InMemoryLedgerStore store = new InMemoryLedgerStore();
	private final AtomicLong clock = new AtomicLong(T);
	private LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);

	private void append(String account, List<LedgerRecord> rs, long at)
	{
		clock.set(at);
		e.append(account, rs).join();
	}

	private static List<LedgerRecord> group(long at, String... members)
	{
		return Collections.singletonList(GroupRecord.builder().id("g").name("g").members(Arrays.asList(members)).modifiedAt(at).build());
	}

	@Test
	public void aFlipInTheJournalOfAnAccountLinkedOverAThird() throws Exception
	{
		e.open().join();
		append(C, EngineReviewRegressionTest.trade(C, "bought", WHIP, true, 10, 10_000, T + H), T + H);
		append(A, group(T + 2 * H, A, B), T + 2 * H);
		append(A, EngineReviewRegressionTest.trade(A, "sold", WHIP, false, 10, 20_000, T + 5 * H), T + 5 * H);
		assertEquals("no buy yet", 10L, e.snapshot().getUnresolved().get(A)[0]);
		// C's units went to B before that sale; A shares B's units
		DecisionRecord move = DecisionRecord.builder().id("move").account(C).type(DecisionType.EDIT).op(DecisionOp.TRANSFER).ref("f:bought:0").from(0L).to(10L)
			.toAccount(B).madeAt(T + 3 * H).origin(Origin.USER).build();
		clock.set(T + 6 * H);
		e.apply(C, move, WHIP).join();
		agree("sold from B's units", 1);
		clock.set(T + 7 * H);
		e.apply(C, move.toBuilder().revertedAt(T + 7 * H).build(), WHIP).join();
		agree("taken back", 0);
		e.apply(C, move.toBuilder().id("again").build(), WHIP).join();
		agree("and moved again", 1);
		append(A, group(T + 9 * H, A), T + 9 * H);
		agree("A on its own", 0);

		Set<String> inC = new HashSet<>();
		store.loadAll(C, s ->
		{
			LedgerRecord r = s.getRecord();
			if (r instanceof TransactionRecord && A.equals(((TransactionRecord) r).getAccount()) || r instanceof VoidRecord)
			{
				inC.add(r.getClass().getSimpleName());
			}
		});
		assertEquals("(C's journal has A's flip, and a void)", 2, inC.size());
		e.flush().join();
		e.close();
		e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		agree("after a restart", 0);
		assertTrue(e.submit(() -> e.journalsOf(A)).join().containsAll(Arrays.asList(A, B, C)));
	}

	/** The item page, the period totals and the journals say the same of A. */
	private void agree(String when, int flips) throws Exception
	{
		List<TransactionRecord> page = e.itemHistory(A, WHIP).join().getTransactions().stream().filter(x -> A.equals(x.getAccount()))
			.collect(Collectors.toList());
		assertEquals(when, flips, page.size());
		assertEquals(when, EngineKit.journaled(store).values().stream().filter(x -> A.equals(x.getAccount())).map(TransactionRecord::getId)
			.collect(Collectors.toSet()), page.stream().map(TransactionRecord::getId).collect(Collectors.toSet()));
		long profit = page.stream().mapToLong(TransactionRecord::getProfit).sum();
		assertEquals(when, profit, e.totals(0, Long.MAX_VALUE, Collections.singleton(A)).join().getTotal().getProfit());
		// (a span that no whole month fills: read from the journals)
		assertEquals(when, profit, e.totals(T + 4 * H, T + 6 * H, Collections.singleton(A)).join().getTotal().getProfit());
		assertEquals(when, flips == 0 ? 10L : 0L, e.snapshot().getUnresolved().getOrDefault(A, new long[1])[0]);
	}
}
