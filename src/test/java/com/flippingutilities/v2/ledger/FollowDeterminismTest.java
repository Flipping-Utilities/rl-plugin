package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/**
 * What an engine derives depends only on the journals, never on the order it read them in or on derived state saved
 * along the way (docs/v2/multi-client.md: a follower's sidebar equals a fresh open). One case per root cause found by
 * {@link FollowPropertyTest} and {@code TenClientsTest}: each failed before the fix, on any OS.
 */
public class FollowDeterminismTest
{
	static final String A = EngineFollowTest.A, B = EngineFollowTest.B, C = "1003";
	static final int ITEM = EngineFollowTest.ITEM;
	static final long T = EngineFollowTest.T, H = EngineFollowTest.H;

	final InMemoryLedgerStore store = new InMemoryLedgerStore();
	final AtomicLong clock = new AtomicLong(T);

	LedgerEngine writer()
	{
		LedgerEngine w = EngineKit.engine(store, clock, Ledger.DAY_MS);
		w.open().join();
		return w;
	}

	LedgerEngine readOnly()
	{
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.setReadOnly(true);
		e.open().join();
		return e;
	}

	static GroupRecord group(String... members)
	{
		return GroupRecord.builder().id("g1").name("g").members(Arrays.asList(members)).modifiedAt(T).build();
	}

	static String listed(LedgerEngine e)
	{
		return e.snapshot().getRecent().stream().map(TransactionRecord::getId).sorted().collect(Collectors.toList()).toString();
	}

	String journaled() throws Exception
	{
		return new TreeSet<>(EngineKit.journaled(store).keySet()).toString();
	}

	TransactionRecord only() throws Exception
	{
		Map<String, TransactionRecord> j = EngineKit.journaled(store);
		assertEquals(j.toString(), 1, j.size());
		return j.values().iterator().next();
	}

	static List<StoredRecord> lines(long at, Object... records)
	{
		StoredRecord[] out = new StoredRecord[records.length];
		for (int i = 0; i < records.length; i++)
		{
			out[i] = StoredRecord.of(at, new int[]{ITEM}, (com.flippingutilities.v2.model.LedgerRecord) records[i]);
		}
		return Arrays.asList(out);
	}

	static VoidRecord voidOf(TransactionRecord x, long at)
	{
		return VoidRecord.builder().transactionId(x.getId()).at(at).reason("late").build();
	}

	/**
	 * A group member's sale is journaled in the seller's account only, but it sells the other member's units: both
	 * accounts' {@code lots.json} must be saved, or an open seeds units sold since (every client that took the writer
	 * role afterwards showed them; TenClientsTest seed 102947).
	 */
	@Test
	public void aGroupMembersSaleSavesTheOtherMembersLots() throws Exception
	{
		LedgerEngine w = writer();
		w.append(A, Collections.singletonList(group(A, B))).join();
		clock.set(T + H);
		w.append(A, EngineFollowTest.trade(A, "buy", true, 10, 100_000, T + H)).join();
		w.flush().join();
		clock.set(T + 2 * H);
		w.append(B, EngineFollowTest.trade(B, "sell", false, 4, 48_000, T + 2 * H)).join();
		w.flush().join();
		assertEquals("1001=6/60000 [] 1002=- [] ", EngineFollowTest.positions(w));
		assertEquals("an open from the saved state", EngineFollowTest.positions(w), EngineFollowTest.positions(readOnly()));
	}

	/**
	 * A late fact's recalculation voids a transaction with the late fact's arrival time, earlier than the transaction's
	 * own, and the same result is journaled again later under another id. A component replays by arrival time: the void
	 * must still end its transaction, or the rebuild adopts the voided id and voids the live copy.
	 */
	@Test
	public void aVoidArrivingBeforeItsTransactionStillEndsIt() throws Exception
	{
		LedgerEngine w = writer();
		clock.set(T + H);
		w.append(A, EngineFollowTest.trade(A, "b", true, 2, 20_000, T + H)).join();
		clock.set(T + 2 * H);
		w.append(A, EngineFollowTest.trade(A, "s", false, 2, 30_000, T + 2 * H)).join();
		TransactionRecord x = only();
		store.append(A, lines(T + H + 1, voidOf(x, T + H + 1)));
		store.append(A, lines(T + 3 * H, x.toBuilder().id("again").supersedes(x.getId()).build()));
		clock.set(T + 4 * H);
		LedgerEngine fresh = writer(); // nothing saved: rebuilt from the journal, repairs journaled
		assertEquals("[again]", journaled());
		assertEquals("[again]", listed(fresh));
		assertEquals("no repair", 0, fresh.stats.repairs);
	}
}
