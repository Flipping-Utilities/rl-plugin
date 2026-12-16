package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * A read-only engine following what another engine journals (docs/v2/multi-client.md) shows what a fresh open shows,
 * including matches across the accounts of a group.
 */
public class EngineFollowTest
{
	static final String A = "1001", B = "1002";
	static final int ITEM = 1333;
	static final long T = 1_797_000_000_000L, H = 3_600_000L;

	final InMemoryLedgerStore store = new InMemoryLedgerStore();
	final AtomicLong clock = new AtomicLong(T);
	final Map<String, Integer> seen = new HashMap<>();
	int profileSeen;

	static List<LedgerRecord> trade(String acct, String id, boolean buy, long qty, long spent, long at)
	{
		return trade(acct, id, ITEM, buy, qty, spent, at);
	}

	static List<LedgerRecord> trade(String acct, String id, int item, boolean buy, long qty, long spent, long at)
	{
		return Arrays.asList(
			TradeRecord.builder().id(id).account(acct).itemId(item).buy(buy).totalQty(qty).filledQty(qty).spent(spent)
				.state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).build(),
			FillRecord.builder().tradeId(id).seq(0).account(acct).itemId(item).buy(buy).qty(qty).spent(spent).atMin(at).atMax(at)
				.quality(Quality.LIVE).build());
	}

	/** What the follower hasn't read yet, as a poll would hand it over. */
	void follow(LedgerEngine f) throws Exception
	{
		List<StoredRecord> profile = new ArrayList<>();
		store.loadProfile(profile::add);
		if (profile.size() != profileSeen)
		{
			profileSeen = profile.size();
			f.followProfile(profile).join();
		}
		for (String a : store.accounts())
		{
			List<StoredRecord> all = new ArrayList<>();
			store.loadAll(a, all::add);
			int from = seen.getOrDefault(a, 0);
			seen.put(a, all.size());
			// one line at a time: a poll may land between the writer's appends (facts, then the transaction)
			for (int i = from; i < all.size(); i++)
			{
				f.follow(a, Collections.singletonList(all.get(i))).join();
			}
		}
	}

	LedgerEngine follower() throws Exception
	{
		LedgerEngine f = EngineKit.engine(store, clock, Ledger.DAY_MS);
		f.setReadOnly(true);
		f.open().join();
		for (String a : store.accounts())
		{
			List<StoredRecord> all = new ArrayList<>();
			store.loadAll(a, all::add);
			seen.put(a, all.size());
		}
		List<StoredRecord> profile = new ArrayList<>();
		store.loadProfile(profile::add);
		profileSeen = profile.size();
		return f;
	}

	static String positions(LedgerEngine e)
	{
		StringBuilder b = new StringBuilder();
		for (String a : new String[]{A, B})
		{
			LedgerPosition p = e.snapshot().position(a, ITEM);
			b.append(a).append('=').append(p == null ? "-" : p.getHeldQty() + "/" + p.getCostTotal()).append(' ');
			long[] u = e.snapshot().getUnresolved().get(a);
			b.append(u == null ? "[]" : Arrays.toString(u)).append(' ');
		}
		return b.toString();
	}

	@Test
	public void boughtOnOneAccountSoldOnAGroupedOne() throws Exception
	{
		groupedFlip(false);
	}

	/**
	 * The group change and a later buy reach the follower in one round (it follows the profile journal first, as the
	 * runtime does): the buy is matched within the group, no per-account book is left behind.
	 */
	@Test
	public void aGroupChangeAndALaterBuyFollowedTogether() throws Exception
	{
		groupedFlip(true);
	}

	void groupedFlip(boolean together) throws Exception
	{
		LedgerEngine w = EngineKit.engine(store, clock, Ledger.DAY_MS);
		w.open().join();
		w.append(A, trade(A, "seed-a", 561, true, 1, 5, T - 48 * H)).join();
		w.append(B, trade(B, "seed-b", 561, true, 1, 5, T - 48 * H)).join();
		LedgerEngine f = follower();
		w.append(A, Collections.singletonList(GroupRecord.builder().id("g1").name("g").member(A).member(B).modifiedAt(T).build()))
			.join();
		if (!together)
		{
			follow(f);
			assertEquals(positions(w), positions(f));
		}
		clock.set(T + H);
		w.append(A, trade(A, "x-buy", true, 10, 100_000, T + H)).join();
		follow(f);
		assertEquals(positions(w), positions(f));
		clock.set(T + 2 * H);
		w.append(B, trade(B, "x-sell", false, 10, 200_000, T + 2 * H)).join();
		follow(f);
		LedgerEngine fresh = follower();
		assertEquals("fresh open", positions(w), positions(fresh));
		assertEquals("follower", positions(w), positions(f));
		assertTrue(f.isReadOnly());
		long[] u = f.snapshot().getUnresolved().get(B);
		assertTrue("B's sale is funded by A's buy", u == null || u[0] == 0);
	}

	/**
	 * Units bought before two accounts were grouped move to the group's scope when the group is made: a later sale on
	 * either account sells them first (FIFO), live as after a fresh open (the old per-account books used to stay).
	 */
	@Test
	public void groupingAccountsWithHistoryOnTheSameItem() throws Exception
	{
		LedgerEngine w = EngineKit.engine(store, clock, Ledger.DAY_MS);
		w.open().join();
		w.append(A, trade(A, "old-a", true, 1, 5, T - 48 * H)).join();
		w.append(B, trade(B, "old-b", true, 1, 5, T - 48 * H)).join();
		LedgerEngine f = follower();
		w.append(A, Collections.singletonList(GroupRecord.builder().id("g1").name("g").member(A).member(B).modifiedAt(T).build()))
			.join();
		clock.set(T + H);
		w.append(A, trade(A, "x-buy", true, 10, 100_000, T + H)).join();
		clock.set(T + 2 * H);
		w.append(B, trade(B, "x-sell", false, 10, 200_000, T + 2 * H)).join();
		follow(f);
		LedgerEngine fresh = follower();
		assertEquals("live equals a fresh open", positions(fresh), positions(w));
		assertEquals("follower", positions(fresh), positions(f));
		assertEquals("FIFO over the group: the old units went first", "1001=2/20000 [] 1002=- [] ", positions(w));
	}

	/**
	 * A transaction of A derived from a fact of its group member B is journaled in B's journal; its repair voids it in
	 * A's. Opening reads A first: the void must still win (it used to stay listed in the hot window), and a follower
	 * reading both in one round agrees.
	 */
	@Test
	public void aVoidInAnotherAccountsJournalThanItsTransaction() throws Exception
	{
		LedgerEngine w = EngineKit.engine(store, clock, Ledger.DAY_MS);
		w.open().join();
		w.append(A, trade(A, "s", false, 1, 20_000, T + H)).join();
		w.append(B, trade(B, "b", true, 1, 10_000, T + 2 * H)).join();
		LedgerEngine f = follower();
		TransactionRecord x = TransactionRecord.builder().id("stale").account(A).type(TxKind.FLIP).method(Method.V2)
			.provenance("fifo@1").input(Leg.of("f:b:0", 0, 1)).output(Leg.of("f:s:0", 0, 1)).cost(10_000L).proceeds(20_000L)
			.tax(400).profit(9_600L).openedAt(T + 2 * H).closedAt(T + H).createdAt(T + 3 * H).build();
		store.append(B, Collections.singletonList(StoredRecord.of(T + 3 * H, new int[]{ITEM}, x)));
		store.append(A, Collections.singletonList(StoredRecord.of(T + 4 * H, new int[]{ITEM},
			VoidRecord.builder().transactionId("stale").at(T + 4 * H).reason("repair").build())));
		clock.set(T + 5 * H);
		LedgerEngine fresh = EngineKit.engine(store, clock, Ledger.DAY_MS);
		fresh.open().join();
		assertTrue("voided", fresh.snapshot().getRecent().stream().noneMatch(t -> t.getId().equals("stale")));
		List<StoredRecord> a = new ArrayList<>(), b = new ArrayList<>();
		store.loadAll(A, a::add);
		store.loadAll(B, b::add);
		Map<String, List<StoredRecord>> round = new java.util.LinkedHashMap<>();
		round.put(A, new ArrayList<>(a.subList(seen.get(A), a.size())));
		round.put(B, new ArrayList<>(b.subList(seen.get(B), b.size())));
		f.followAll(round).join();
		assertTrue("follower", f.snapshot().getRecent().stream().noneMatch(t -> t.getId().equals("stale")));
	}

	/** The follower read the void's journal after the writer appended it, the transaction's journal just before. */
	@Test
	public void aVoidFollowedARoundBeforeItsTransaction() throws Exception
	{
		LedgerEngine w = EngineKit.engine(store, clock, Ledger.DAY_MS);
		w.open().join();
		w.append(A, trade(A, "s", false, 1, 20_000, T + H)).join();
		w.append(B, trade(B, "b", true, 1, 10_000, T + 2 * H)).join();
		LedgerEngine f = follower();
		int seenA = seen.get(A), seenB = seen.get(B);
		TransactionRecord x = TransactionRecord.builder().id("stale").account(A).type(TxKind.FLIP).method(Method.V2)
			.provenance("fifo@1").input(Leg.of("f:b:0", 0, 1)).output(Leg.of("f:s:0", 0, 1)).cost(10_000L).proceeds(20_000L)
			.tax(400).profit(9_600L).openedAt(T + 2 * H).closedAt(T + H).createdAt(T + 3 * H).build();
		store.append(B, Collections.singletonList(StoredRecord.of(T + 3 * H, new int[]{ITEM}, x)));
		store.append(A, Collections.singletonList(StoredRecord.of(T + 4 * H, new int[]{ITEM},
			VoidRecord.builder().transactionId("stale").at(T + 4 * H).reason("repair").build())));
		clock.set(T + 5 * H);
		List<StoredRecord> a = new ArrayList<>(), b = new ArrayList<>();
		store.loadAll(A, a::add);
		store.loadAll(B, b::add);
		f.followAll(Collections.singletonMap(A, new ArrayList<>(a.subList(seenA, a.size())))).join();
		f.followAll(Collections.singletonMap(B, new ArrayList<>(b.subList(seenB, b.size())))).join();
		assertTrue("follower", f.snapshot().getRecent().stream().noneMatch(t -> t.getId().equals("stale")));
	}
}
