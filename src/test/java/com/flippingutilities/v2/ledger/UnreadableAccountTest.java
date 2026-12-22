package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.TradeRecord;
import java.time.YearMonth;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** One account whose journal can't be read doesn't keep the engine from opening the others, and loses nothing. */
public class UnreadableAccountTest
{
	private static final class Store extends InMemoryLedgerStore
	{
		private String broken;
		private boolean derivedToo;

		private void check(String account)
		{
			if (account.equals(broken))
			{
				throw new IllegalStateException("can't be read");
			}
		}

		@Override
		public Optional<DerivedState> loadDerived(String account)
		{
			if (derivedToo)
			{
				check(account);
			}
			return super.loadDerived(account);
		}

		@Override
		public void loadAll(String account, RecordSink sink)
		{
			check(account);
			super.loadAll(account, sink);
		}

		@Override
		public void loadHot(String account, YearMonth fromMonth, RecordSink sink)
		{
			check(account);
			super.loadHot(account, fromMonth, sink);
		}
	}

	@Test
	public void theOthersOpen() throws Exception
	{
		for (boolean derivedToo : new boolean[]{false, true})
		{
			Store store = new Store();
			AtomicLong clock = new AtomicLong(EquivalenceKit.T0);
			List<EquivalenceKit.Line> lines = EquivalenceKit.lines(EquivalenceKit.randomTrades(new Random(3), 300), false);
			LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
			EngineKit.feed(e, clock, lines);
			List<String> accounts = store.accounts();
			assertEquals(2, accounts.size());
			String broken = accounts.get(0);
			String other = accounts.get(1);
			String brokenRows = e.indexRows(broken).toString();
			String otherRows = e.indexRows(other).toString();
			e.close();
			long brokenLines = size(store, broken);
			long otherLines = size(store, other);

			store.broken = broken;
			store.derivedToo = derivedToo;
			LedgerEngine again = EngineKit.engine(store, clock, Ledger.DAY_MS);
			again.open().join();
			assertEquals(Collections.singleton(broken), again.unreadable());
			assertEquals(otherRows, again.indexRows(other).toString());
			clock.addAndGet(1000);
			again.append(other, Collections.singletonList(newTrade(lines, other))).join();
			assertTrue("the other account records", size(store, other) > otherLines);

			store.broken = null;
			assertEquals("nothing was written about it", brokenLines, size(store, broken));
			again.open().join();
			assertTrue(again.unreadable().isEmpty());
			assertEquals(brokenRows, again.indexRows(broken).toString());
		}
	}

	/** A failure that isn't one account's journal is still told. */
	@Test
	public void anotherFailureIsNotHidden()
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore()
		{
			@Override
			public void loadProfile(RecordSink sink)
			{
				throw new IllegalStateException("the profile's journal");
			}
		};
		LedgerEngine e = EngineKit.engine(store, new AtomicLong(EquivalenceKit.T0), Ledger.DAY_MS);
		try
		{
			e.open().join();
		}
		catch (RuntimeException x)
		{
			assertTrue(e.unreadable().isEmpty());
			return;
		}
		fail("opened");
	}

	private static long size(InMemoryLedgerStore store, String account)
	{
		long[] n = {0};
		store.loadAll(account, s -> n[0]++);
		return n[0];
	}

	/** A new trade like one the account has. */
	private static TradeRecord newTrade(List<EquivalenceKit.Line> lines, String account)
	{
		for (EquivalenceKit.Line l : lines)
		{
			if (l.record instanceof TradeRecord && account.equals(EngineKit.accountOf(l.record)))
			{
				return ((TradeRecord) l.record).toBuilder().id("new").build();
			}
		}
		throw new AssertionError("no trade of " + account);
	}
}
