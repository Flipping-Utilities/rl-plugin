package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** {@link LedgerEngine#itemHistories}: what {@link LedgerEngine#itemHistory} gives for each item, or nothing. */
public class ItemHistoriesTest
{
	@Rule
	public final TemporaryFolder folder = new TemporaryFolder();

	private final AtomicLong clock = new AtomicLong(EquivalenceKit.T0);

	private static List<Integer> items(LedgerStore store) throws Exception
	{
		Set<Integer> out = new TreeSet<>();
		for (String a : store.accounts())
		{
			store.loadAll(a, s ->
			{
				for (int i : s.getItems())
				{
					out.add(i);
				}
			});
		}
		assertTrue(out.size() > 2);
		return new ArrayList<>(out);
	}

	private static String text(LedgerEngine.ItemHistory h)
	{
		StringBuilder b = new StringBuilder();
		for (StoredRecord s : h.getFacts())
		{
			b.append(s.getPosition()).append(' ').append(s.getArrivedAt()).append(' ').append(s.getRecord()).append('\n');
		}
		for (TransactionRecord t : h.getTransactions())
		{
			b.append(t).append('\n');
		}
		return b.toString();
	}

	/** Reads the items as a pass does, checking each against its own read; returns how many reads it took. */
	private static int compare(LedgerEngine e, String account, List<Integer> items)
	{
		int reads = 0;
		for (int i = 0; i < items.size(); reads++)
		{
			Map<Integer, LedgerEngine.ItemHistory> got = e.itemHistories(account, items.subList(i, items.size()));
			assertTrue("the first item at least", got.containsKey(items.get(i)));
			assertEquals("the first ones, in order", items.subList(i, i + got.size()), new ArrayList<>(got.keySet()));
			for (Map.Entry<Integer, LedgerEngine.ItemHistory> h : got.entrySet())
			{
				assertEquals(text(e.itemHistory(account, h.getKey()).join()), text(h.getValue()));
			}
			i += got.size();
		}
		return reads;
	}

	/** History over several months, some of them closed, with results replaced by late lines. */
	private void feed(LedgerEngine e, int seed)
	{
		List<EquivalenceKit.Line> lines = EquivalenceKit.lines(EquivalenceKit.randomTrades(new Random(seed), 400), false);
		EngineKit.feed(e, clock, EquivalenceKit.delay(lines, new Random(seed), 0.2, 40 * Ledger.DAY_MS));
	}

	@Test
	public void eachHistoryIsWhatItsOwnReadGives() throws Exception
	{
		for (int seed = 1; seed <= 6; seed++)
		{
			clock.set(EquivalenceKit.T0);
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
			feed(e, seed);
			List<Integer> items = items(store);
			items.add(1, 999_999); // without any line
			for (String a : store.accounts())
			{
				assertEquals("all at once", 1, compare(e, a, items));
			}
		}
	}

	@Test
	public void overClosedMonths() throws Exception
	{
		for (int seed = 1; seed <= 4; seed++)
		{
			clock.set(EquivalenceKit.T0);
			Path root = folder.newFolder("closed" + seed).toPath();
			Files.createDirectories(root);
			try (ProfileStore p = new ProfileStore(Filepath.Unchecked.getRooted(root), StoreOptions.builder().fsync(false).clock(clock::get).build()))
			{
				LedgerStore store = new JournalLedgerStore(p);
				LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
				e.open().join();
				feed(e, seed);
				List<Integer> items = items(store);
				int closed = 0;
				for (String a : p.accounts())
				{
					assertTrue(p.account(a).tryAcquireLease());
					for (YearMonth m : p.account(a).months())
					{
						closed += (m.getMonthValue() + seed) % 3 > 0 && p.account(a).seal(m) ? 1 : 0;
					}
				}
				assertTrue(closed > 0);
				for (String a : p.accounts())
				{
					compare(e, a, items);
				}
			}
		}
	}

	/** Lines known from the index bound what is read together. */
	@Test
	public void aLargeItemIsReadAlone() throws Exception
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore()
		{
			@Override
			public long countLines(String account, int itemId)
			{
				return itemId % 2 == 0 ? ItemHistories.MAX_LINES + 1 : 1;
			}
		};
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		feed(e, 1);
		String a = store.accounts().get(0);
		assertEquals(Collections.singleton(2), e.itemHistories(a, Arrays.asList(2, 3, 5)).keySet());
		assertEquals(new HashSet<>(Arrays.asList(3, 5)), e.itemHistories(a, Arrays.asList(3, 5, 4, 7)).keySet());
	}

	/** A trade recorded between two months: half of the old ledger and half of the new one is never given. */
	@Test
	public void aChangeMeanwhileGivesNothing() throws Exception
	{
		LedgerEngine[] engine = new LedgerEngine[1];
		boolean[] trade = {false};
		InMemoryLedgerStore store = new InMemoryLedgerStore()
		{
			@Override
			public List<YearMonth> months(String account)
			{
				YearMonth from = YearMonth.of(2020, 1);
				List<YearMonth> out = new ArrayList<>();
				for (YearMonth m = from; m.isBefore(YearMonth.of(2030, 1)); m = m.plusMonths(1))
				{
					out.add(m);
				}
				return out;
			}

			@Override
			public void loadItemsMonth(String account, YearMonth month, Set<Integer> itemIds, RecordSink sink) throws java.io.IOException
			{
				super.loadItemsMonth(account, month, itemIds, sink);
				if (trade[0])
				{
					trade[0] = false;
					engine[0].append(account, Collections.singletonList(EquivalenceKit.lines(
						EquivalenceKit.randomTrades(new Random(9), 1), false).get(0).record)).join();
				}
			}
		};
		LedgerEngine e = engine[0] = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		feed(e, 2);
		List<Integer> items = items(store);
		String a = store.accounts().get(0);
		compare(e, a, items);
		trade[0] = true;
		assertEquals(Collections.emptyMap(), e.itemHistories(a, items));
		compare(e, a, items);
	}
}
