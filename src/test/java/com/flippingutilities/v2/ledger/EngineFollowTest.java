package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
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
}
