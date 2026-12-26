package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TradeRecord;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

/**
 * Two accounts with the same trades, under the same ids: the player copied a 1.x file to another name. Each shows its own stock and results,
 * as if it were the only one here, whatever is recorded on either of them, after restarts, and when one of them is deleted or comes back.
 * {@code -Dv2.same.seeds=} runs more seeds, {@code -Dv2.same.seed=} one.
 */
public class SameTradesTest
{
	private static final String MAIN = "3001", ALT = "3002", OTHER = "3003";
	private static final int[] ITEMS = {1333, 561, 4151};
	private static final long MIN = 60_000L;

	@Test
	public void eachIsAsIfItWereAlone() throws Exception
	{
		Long one = Long.getLong("v2.same.seed");
		long last = one != null ? one : Integer.getInteger("v2.same.seeds", 150);
		for (long seed = one != null ? one : 1; seed <= last; seed++)
		{
			new Run(seed).go();
		}
	}

	/** What an earlier version saved for the second one, without its stock, isn't used. */
	@Test
	public void figuresSavedWithoutTheStockAreMadeAgain() throws Exception
	{
		Store s = new Store();
		AtomicLong clock = new AtomicLong(FollowPropertyTest.T0);
		LedgerEngine e = open(s, clock);
		for (String a : new String[]{MAIN, ALT})
		{
			e.append(a, EngineFollowTest.trade(a, "b1", 4151, true, 10, 10_000, clock.get())).join();
		}
		e.flush().join();
		DerivedState d = s.loadDerived(ALT).get();
		assertEquals(10, d.getLots().stream().mapToLong(l -> l.getTo() - l.getFrom()).sum());
		s.saveDerived(ALT, d.toBuilder().engineVersion(6).clearLots().build());
		assertEquals(10, held(open(s, clock), ALT));
		// (the same from this version: calculating it again puts it right)
		s.saveDerived(ALT, d.toBuilder().clearLots().build());
		e = open(s, clock);
		assertEquals(0, held(e, ALT));
		e.rebuild(ALT).join();
		assertEquals(10, held(e, ALT));
		assertEquals(10, held(e, MAIN));
	}

	/** Only the account that was opened second has its trades calculated with the whole item, and only while the other one is here. */
	@Test
	public void whatItCosts() throws Exception
	{
		Store s = new Store();
		AtomicLong clock = new AtomicLong(FollowPropertyTest.T0);
		LedgerEngine e = open(s, clock);
		for (String a : new String[]{MAIN, ALT})
		{
			e.append(a, EngineFollowTest.trade(a, "b1", 4151, true, 10, 10_000, clock.get())).join();
		}
		e.append(OTHER, EngineFollowTest.trade(OTHER, "other", 4151, true, 10, 10_000, clock.get())).join();
		e.flush().join();
		e = open(s, clock);
		int n = 0;
		for (String a : new String[]{MAIN, OTHER, ALT})
		{
			long was = e.stats.hotCommands;
			e.append(a, EngineFollowTest.trade(a, "s" + n++, 4151, false, 4, 8_000, clock.addAndGet(MIN))).join();
			assertEquals(a, a.equals(ALT) ? 1 : 2, e.stats.hotCommands - was);
			assertEquals(6, held(e, a));
		}
		e.flush().join();
		s.gone.add(MAIN);
		e.open().join();
		long was = e.stats.hotCommands;
		e.append(ALT, EngineFollowTest.trade(ALT, "last", 4151, false, 6, 12_000, clock.addAndGet(MIN))).join();
		assertEquals(2, e.stats.hotCommands - was);
		assertEquals(0, held(e, ALT));
	}

	private static long held(LedgerEngine e, String account)
	{
		LedgerPosition p = e.snapshot().position(account, 4151);
		return p == null ? 0 : p.getHeldQty();
	}

	private static LedgerEngine open(LedgerStore s, AtomicLong clock)
	{
		LedgerEngine e = EngineKit.engine(s, clock, Ledger.DAY_MS);
		e.open().join();
		return e;
	}

	private static final class Store extends InMemoryLedgerStore
	{
		/** Deleted: their folder isn't here. */
		final Set<String> gone = new HashSet<>();

		@Override
		public synchronized List<String> accounts()
		{
			return super.accounts().stream().filter(a -> !gone.contains(a)).collect(Collectors.toList());
		}

		@Override
		public boolean isHere(String account)
		{
			return !gone.contains(account);
		}
	}

	private static final class Run
	{
		final long seed;
		final Random rnd;
		final AtomicLong clock = new AtomicLong(FollowPropertyTest.T0);
		final Store both = new Store();
		LedgerEngine e;
		/** Each of them in a folder of its own. */
		final Map<String, LedgerEngine> alone = new HashMap<>();
		final List<TradeRecord> shared = new ArrayList<>();
		int trades;

		Run(long seed)
		{
			this.seed = seed;
			rnd = new Random(seed);
			e = open(both, clock);
			alone.put(MAIN, open(new Store(), clock));
			alone.put(ALT, open(new Store(), clock));
		}

		void go() throws Exception
		{
			List<List<LedgerRecord>> file = new ArrayList<>();
			for (int i = 0; i < 25; i++)
			{
				clock.addAndGet(MIN * (1 + rnd.nextInt(30)));
				file.add(trade(MAIN, 0));
				shared.add((TradeRecord) file.get(i).get(0));
			}
			clock.addAndGet(MIN);
			// (one after the other, as two upgrades)
			for (String a : rnd.nextBoolean() ? new String[]{MAIN, ALT} : new String[]{ALT, MAIN})
			{
				for (List<LedgerRecord> t : file)
				{
					append(a, t.stream().map(r -> of(r, a)).collect(Collectors.toList()));
				}
				if (rnd.nextBoolean())
				{
					again();
				}
			}
			same("the files");
			for (int i = 0; i < 40; i++)
			{
				clock.addAndGet(MIN * (1 + rnd.nextInt(30)));
				String a = rnd.nextBoolean() ? MAIN : ALT;
				int roll = rnd.nextInt(100);
				if (both.gone.contains(a) && roll < 80)
				{
					continue;
				}
				if (roll < 55)
				{
					append(a, trade(a, 0));
				}
				else if (roll < 65)
				{
					append(a, trade(a, rnd.nextInt(600) * MIN));
				}
				else if (roll < 72)
				{
					TradeRecord t = (TradeRecord) of(shared.get(rnd.nextInt(shared.size())), a);
					append(a, Collections.singletonList(t.toBuilder().excluded(rnd.nextBoolean()).modifiedAt(clock.get()).build()));
				}
				else if (roll < 80)
				{
					e.flush().join();
					e.load(a).join();
				}
				else if (roll < 92)
				{
					again();
				}
				else
				{
					e.flush().join();
					if (both.gone.isEmpty())
					{
						both.gone.add(a);
					}
					else
					{
						both.gone.clear();
					}
					e.open().join();
				}
				same("step " + i + ", " + roll);
			}
		}

		LedgerRecord of(LedgerRecord r, String a)
		{
			return r instanceof TradeRecord ? ((TradeRecord) r).toBuilder().account(a).build() : ((FillRecord) r).toBuilder().account(a).build();
		}

		List<LedgerRecord> trade(String a, long late)
		{
			long qty = 1 + rnd.nextInt(8);
			return EngineFollowTest.trade(a, "t" + trades++, ITEMS[rnd.nextInt(ITEMS.length)], rnd.nextInt(100) < 60, qty,
				qty * (900 + rnd.nextInt(200)), clock.get() - late);
		}

		void append(String a, List<LedgerRecord> rs)
		{
			e.append(a, rs).join();
			alone.get(a).append(a, rs).join();
		}

		/** The client starts again, with the saved figures. */
		void again()
		{
			e.flush().join();
			e = open(both, clock);
		}

		void same(String when)
		{
			String msg = "seed " + seed + ", " + when;
			assertEquals(msg, Collections.emptyList(), e.hotLedger().checkInvariants());
			for (String a : alone.keySet())
			{
				if (!both.gone.contains(a))
				{
					assertEquals(msg + ", " + a, shown(alone.get(a), a), shown(e, a));
				}
			}
		}

		private static String shown(LedgerEngine e, String a)
		{
			String v = FollowPropertyTest.view(e);
			int from = v.indexOf("== " + a);
			return v.substring(from, v.indexOf("== ", from + 1));
		}
	}
}
