package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

/**
 * Property: what an engine shows is a function of the journals alone (docs/v2/multi-client.md). Random journals of
 * trades (in order, and late as an inbox journals them with the player's arrival time) and group changes (members
 * joining and leaving), with a read-only follower polling random accounts at random points: between two accounts'
 * reads of one round, between the writer's appends, before or after a group change. At the end the writer, the
 * follower and an open from the saved derived state all equal a full rebuild from the journals (no derived state).
 * {@code -Dv2.follow.seeds=} runs more seeds, {@code -Dv2.follow.seed=} replays one (and dumps it to build/follow/).
 */
public class FollowPropertyTest
{
	static final String[] ACCOUNTS = {"3001", "3002", "3003"};
	static final int[] ITEMS = {1333, 561, 4151};
	static final long T0 = 1_797_000_000_000L, MIN = 60_000L;
	/** Replaying one seed writes the journals and every view to build/follow/. */
	static final boolean DUMP = Long.getLong("v2.follow.seed") != null;

	@Test
	public void incrementalEqualsAFullRebuild() throws Exception
	{
		Long one = Long.getLong("v2.follow.seed");
		int seeds = Integer.getInteger("v2.follow.seeds", 200);
		List<String> failed = new ArrayList<>();
		for (long seed = 1; seed <= (one != null ? 1 : seeds); seed++)
		{
			long s = one != null ? one : seed;
			String diff = run(s, Integer.getInteger("v2.follow.steps", 120));
			if (diff != null)
			{
				failed.add(s + ": " + diff);
				if (failed.size() >= 3)
				{
					break;
				}
			}
		}
		assertEquals("seeds where an engine differs from a full rebuild", Collections.emptyList(), failed);
	}

	/** Null when every engine equals a full rebuild, else which differ and the first lines that do. */
	static String run(long seed, int steps) throws Exception
	{
		return new Run(seed).go(steps);
	}

	static final class Run
	{
		final Random rnd;
		final InMemoryLedgerStore store = new InMemoryLedgerStore();
		final AtomicLong clock = new AtomicLong(T0);
		final LedgerEngine w;
		LedgerEngine f;
		/** Lines of each account the follower has read (its poll cursor). */
		final Map<String, Integer> seen = new HashMap<>();
		int profileSeen;
		/** A follow round being read: account → lines (followAll is called once every account was read). */
		Map<String, List<StoredRecord>> round;
		List<String> roundTodo;
		int trades;

		Run(long seed) throws Exception
		{
			rnd = new Random(seed);
			w = EngineKit.engine(store, clock, Ledger.DAY_MS);
			w.open().join();
		}

		String go(int steps) throws Exception
		{
			// some history before the follower opens
			for (int i = 0; i < 6; i++)
			{
				trade(false);
			}
			f = follower();
			for (int step = 0; step < steps; step++)
			{
				clock.addAndGet(MIN + rnd.nextInt(30) * MIN);
				int roll = rnd.nextInt(100);
				if (roll < 45)
				{
					trade(false);
				}
				else if (roll < 60)
				{
					trade(true);
				}
				else if (roll < 64)
				{
					group();
				}
				else if (roll < 84)
				{
					// one account of the round being read (a poll lands between the writer's appends)
					pollStep();
				}
				else if (roll < 94)
				{
					while (round != null || rnd.nextBoolean())
					{
						pollStep();
					}
				}
				else
				{
					w.flush().join();
				}
			}
			// catch up: finish the round, then one full round
			while (round != null)
			{
				pollStep();
			}
			pollStep();
			while (round != null)
			{
				pollStep();
			}
			w.flush().join();
			LedgerEngine fresh = EngineKit.engine(store, clock, Ledger.DAY_MS);
			fresh.setReadOnly(true);
			fresh.open().join();
			LedgerEngine full = EngineKit.engine(new NoDerived(store), clock, Ledger.DAY_MS);
			full.setReadOnly(true);
			full.open().join();
			String want = view(full);
			if (DUMP)
			{
				StringBuilder j = new StringBuilder();
				for (String a : store.accounts())
				{
					store.loadAll(a, x -> j.append(a).append(' ').append(x.getPosition()).append(' ').append(x.getArrivedAt())
						.append(' ').append(Arrays.toString(x.getItems())).append(' ')
						.append(com.flippingutilities.v2.model.RecordCodec.encode(x.getRecord())).append('\n'));
				}
				store.loadProfile(x -> j.append("profile ").append(x.getPosition()).append(' ').append(x.getArrivedAt())
					.append(' ').append(com.flippingutilities.v2.model.RecordCodec.encode(x.getRecord())).append('\n'));
				java.nio.file.Files.createDirectories(java.nio.file.Paths.get("build", "follow"));
				java.nio.file.Files.write(java.nio.file.Paths.get("build", "follow", "journal.txt"),
					j.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
			}
			List<String> out = new ArrayList<>();
			for (Map.Entry<String, LedgerEngine> e : new java.util.TreeMap<>(Map.of("fresh open", fresh, "writer", w,
				"follower", f)).entrySet())
			{
				String got = view(e.getValue());
				if (DUMP)
				{
					java.nio.file.Files.createDirectories(java.nio.file.Paths.get("build", "follow"));
					java.nio.file.Files.write(java.nio.file.Paths.get("build", "follow", e.getKey().replace(' ', '-') + ".txt"),
						got.getBytes(java.nio.charset.StandardCharsets.UTF_8));
					java.nio.file.Files.write(java.nio.file.Paths.get("build", "follow", "rebuild.txt"),
						want.getBytes(java.nio.charset.StandardCharsets.UTF_8));
				}
				if (!want.equals(got))
				{
					out.add(e.getKey() + " " + firstDiff(want, got));
				}
			}
			return out.isEmpty() ? null : String.join("; ", out);
		}

		void trade(boolean late)
		{
			String acct = ACCOUNTS[rnd.nextInt(ACCOUNTS.length)];
			int item = ITEMS[rnd.nextInt(ITEMS.length)];
			boolean buy = rnd.nextInt(100) < 55;
			long qty = 1 + rnd.nextInt(8);
			long price = 900 + rnd.nextInt(200);
			String id = "t" + (trades++);
			long now = clock.get();
			if (!late)
			{
				w.append(acct, EngineFollowTest.trade(acct, id, item, buy, qty, qty * price, now)).join();
				return;
			}
			// recorded by a player client a while ago, journaled now from its inbox with the player's arrival time
			long at = now - (1 + rnd.nextInt(180)) * MIN;
			List<LedgerRecord> recs = EngineFollowTest.trade(acct, id, item, buy, qty, qty * price, at);
			w.appendAt(acct, recs, Collections.nCopies(recs.size(), at)).join();
		}

		void group()
		{
			List<String> members = new ArrayList<>(Arrays.asList(ACCOUNTS[0], ACCOUNTS[1]));
			if (rnd.nextBoolean())
			{
				members.add(ACCOUNTS[2]);
			}
			GroupRecord g = GroupRecord.builder().id("g1").name("mains").members(members).modifiedAt(clock.get()).build();
			w.append(members.get(0), Collections.singletonList(g)).join();
		}

		/**
		 * One step of a follow round, as {@code V2Runtime.follow} reads it: the profile journal first (whole, when it
		 * grew), then each account's new lines, then one {@code followAll}. The writer may append between two steps.
		 */
		void pollStep() throws Exception
		{
			if (round == null)
			{
				List<StoredRecord> profile = new ArrayList<>();
				store.loadProfile(profile::add);
				if (profile.size() != profileSeen)
				{
					profileSeen = profile.size();
					f.followProfile(profile).join();
				}
				round = new LinkedHashMap<>();
				roundTodo = new ArrayList<>(store.accounts());
				Collections.shuffle(roundTodo, rnd);
				return;
			}
			if (!roundTodo.isEmpty())
			{
				String a = roundTodo.remove(0);
				List<StoredRecord> all = new ArrayList<>();
				store.loadAll(a, all::add);
				int from = seen.getOrDefault(a, 0);
				seen.put(a, all.size());
				if (from < all.size())
				{
					round.put(a, new ArrayList<>(all.subList(from, all.size())));
				}
				return;
			}
			if (!round.isEmpty())
			{
				f.followAll(round).join();
			}
			round = null;
		}

		LedgerEngine follower() throws Exception
		{
			LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.setReadOnly(true);
			e.open().join();
			for (String a : store.accounts())
			{
				seen.put(a, store.size(a));
			}
			List<StoredRecord> profile = new ArrayList<>();
			store.loadProfile(profile::add);
			profileSeen = profile.size();
			return e;
		}
	}

	/** The journals without derived state: an open rebuilds everything from the journal. */
	static final class NoDerived implements LedgerStore
	{
		final LedgerStore d;

		NoDerived(LedgerStore d)
		{
			this.d = d;
		}

		@Override
		public List<String> accounts() throws java.io.IOException
		{
			return d.accounts();
		}

		@Override
		public List<StoredRecord> append(String account, List<StoredRecord> batch)
		{
			throw new UnsupportedOperationException("read-only");
		}

		@Override
		public void loadHot(String account, java.time.YearMonth fromMonth, RecordSink sink) throws java.io.IOException
		{
			d.loadHot(account, fromMonth, sink);
		}

		@Override
		public void loadItem(String account, int itemId, RecordSink sink) throws java.io.IOException
		{
			d.loadItem(account, itemId, sink);
		}

		@Override
		public void loadMonths(String account, java.time.YearMonth from, java.time.YearMonth to, RecordSink sink)
			throws java.io.IOException
		{
			d.loadMonths(account, from, to, sink);
		}

		@Override
		public void loadAll(String account, RecordSink sink) throws java.io.IOException
		{
			d.loadAll(account, sink);
		}

		@Override
		public java.util.Optional<DerivedState> loadDerived(String account)
		{
			return java.util.Optional.empty();
		}

		@Override
		public void saveDerived(String account, DerivedState state)
		{
		}

		@Override
		public List<StoredRecord> appendProfile(List<StoredRecord> batch)
		{
			throw new UnsupportedOperationException("read-only");
		}

		@Override
		public void loadProfile(RecordSink sink) throws java.io.IOException
		{
			d.loadProfile(sink);
		}
	}

	/** What a sidebar shows: positions, holdings, unresolved, activity, totals and the listed transactions. */
	static String view(LedgerEngine e)
	{
		LedgerSnapshot s = e.snapshot();
		StringBuilder b = new StringBuilder();
		for (String a : ACCOUNTS)
		{
			b.append("== ").append(a).append('\n');
			new TreeMap<>(s.getPositions().getOrDefault(a, Collections.emptyMap())).values().forEach(p ->
				b.append(" pos ").append(p.getItemId()).append(' ').append(p.getHeldQty()).append(' ').append(p.getCostTotal())
					.append(' ').append(p.getUnknownCostQty()).append(' ').append(new TreeMap<>(p.getByPool())).append('\n'));
			s.getHoldings().getOrDefault(a, Collections.emptyMap()).entrySet().stream()
				.sorted(Comparator.comparing(x -> x.getKey().name()))
				.forEach(x -> b.append(" hold ").append(x.getKey()).append(' ').append(Arrays.toString(x.getValue())).append('\n'));
			long[] u = s.getUnresolved().get(a);
			b.append(" unresolved ").append(u == null ? "-" : Arrays.toString(u)).append('\n');
			new TreeMap<>(s.getActivity().getOrDefault(a, Collections.emptyMap()))
				.forEach((i, v) -> b.append(" act ").append(i).append(' ').append(Arrays.toString(v)).append('\n'));
			b.append(" total ").append(e.totals(0, Long.MAX_VALUE, Collections.singleton(a)).join()).append('\n');
		}
		List<String> recent = new ArrayList<>();
		for (TransactionRecord t : s.getRecent())
		{
			recent.add(t.getId() + " " + t.getAccount() + " " + t.getType() + " " + t.getProfit() + " " + t.getClosedAt());
		}
		Collections.sort(recent);
		recent.forEach(t -> b.append(" tx ").append(t).append('\n'));
		return b.toString();
	}

	static String firstDiff(String want, String got)
	{
		List<String> a = Arrays.asList(want.split("\n")), b = Arrays.asList(got.split("\n"));
		List<String> out = new ArrayList<>();
		for (String x : a)
		{
			if (!b.contains(x))
			{
				out.add("-" + x.trim());
			}
		}
		for (String x : b)
		{
			if (!a.contains(x))
			{
				out.add("+" + x.trim());
			}
		}
		return out.size() > 8 ? out.subList(0, 8) + " ..." : out.toString();
	}
}
