package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import java.io.IOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Totals of several spans in one call (a custom range and its chart's bars): the same as span by span and as adding up
 * the journal's transactions, one read per account, and never older than the journal.
 */
public class PeriodReportsTest
{
	private static final String A = "1001", B = "1002";
	private static final long DAY = Ledger.DAY_MS;

	@Rule
	public final TemporaryFolder temp = new TemporaryFolder();

	/** Counts the reads of old months. */
	private static final class Counting extends InMemoryLedgerStore
	{
		final Map<String, Integer> reads = new HashMap<>();

		@Override
		public void loadSettling(String account, YearMonth from, YearMonth to, List<TimeSpan> closedIn, RecordSink sink)
			throws IOException
		{
			reads.merge(account, 1, Integer::sum);
			super.loadSettling(account, from, to, closedIn, sink);
		}
	}

	private static TimeSpan span(long from, long to)
	{
		return new TimeSpan(from, to);
	}

	/** Count, quantity, proceeds, tax, cost and profit of the journal's transactions closed in the span. */
	private static String expected(LedgerStore store, TimeSpan s, Set<String> accts) throws IOException
	{
		long[] v = new long[6];
		for (TransactionRecord x : EngineKit.journaled(store).values())
		{
			if (s.contains(x.getClosedAt()) && accts.contains(x.getAccount()))
			{
				v[0]++;
				v[1] += x.outputQty();
				v[2] += x.getProceeds() == null ? 0 : x.getProceeds();
				v[3] += x.getTax();
				if (x.getProfit() != null)
				{
					v[4] += x.getCost() == null ? 0 : x.getCost();
					v[5] += x.getProfit();
				}
			}
		}
		return Arrays.toString(v);
	}

	private static String of(PeriodTotals.Row r)
	{
		return Arrays.toString(new long[]{r.getCount(), r.getQty(), r.getProceeds(), r.getTax(), r.getCost(), r.getProfit()});
	}

	@Test
	public void spansAskedTogetherEqualTheJournal() throws Exception
	{
		Counting store = new Counting();
		IdSource ids = IdSource.sequential("h");
		SyntheticHistory.write(store, A, 60, 1500, 5, ids);
		SyntheticHistory.write(store, B, 30, 500, 6, ids);
		LedgerEngine e = EngineKit.engine(store, new AtomicLong(SyntheticHistory.END), DAY);
		e.open().join();
		Random rnd = new Random(3);
		for (int round = 0; round < 60; round++)
		{
			Set<String> accts = round % 3 == 0 ? Collections.singleton(A) : new java.util.TreeSet<>(Arrays.asList(A, B));
			List<TimeSpan> spans = new ArrayList<>();
			long from = SyntheticHistory.START + (long) (rnd.nextDouble() * (SyntheticHistory.END - SyntheticHistory.START));
			long len = round % 2 == 0 ? rnd.nextInt(60) * DAY : (long) (rnd.nextDouble() * 900) * DAY;
			spans.add(span(from, from + len));
			for (long d = from; d < from + len && spans.size() < 32; d += Math.max(DAY, len / 30))
			{
				spans.add(span(d, Math.min(from + len, d + Math.max(DAY, len / 30))));
			}
			spans.add(span(0, Long.MAX_VALUE));
			spans.add(span(from, from));
			store.reads.clear();
			List<PeriodTotals> got = e.totals(spans, accts).join();
			for (String a : accts)
			{
				assertTrue("one read of " + a + " for " + spans.size() + " spans", store.reads.getOrDefault(a, 0) <= 1);
			}
			assertEquals(spans.size(), got.size());
			for (int i = 0; i < spans.size(); i++)
			{
				assertEquals(spans.get(i).toString(), expected(store, spans.get(i), accts), of(got.get(i).getTotal()));
				assertEquals("the same alone", e.totals(spans.get(i).getFromMs(), spans.get(i).getToMs(), accts).join(), got.get(i));
			}
		}
	}

	private static LedgerRecord flip(String id, String account, long closedAt, long profit)
	{
		return TransactionRecord.builder().id(id).account(account).type(TxKind.FLIP).method(Method.LEGACY)
			.input(Leg.of("f:" + id + "b:0", 0, 1)).output(Leg.of("f:" + id + "s:0", 0, 1)).cost(100L).proceeds(100 + profit)
			.profit(profit).openedAt(closedAt - 1000).closedAt(closedAt).build();
	}

	private static StoredRecord line(LedgerRecord r, long arrivedAt)
	{
		return StoredRecord.of(arrivedAt, new int[]{4151}, r);
	}

	/** Months sealed, plain and with late lines; then lines appended, pulled into the old month, voided, restored. */
	@Test
	public void aRangeShowsWhatTheJournalHoldsNow() throws Exception
	{
		AtomicLong clock = new AtomicLong(SyntheticHistory.END);
		StoreOptions options = StoreOptions.builder().clock(clock::get).fsync(false).build();
		Filepath root = Filepath.Unchecked.getRooted(temp.getRoot().toPath());
		// 5 to 25 March 2025, and its days
		long from = YearMonth.of(2025, 3).atDay(5).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli();
		List<TimeSpan> spans = new ArrayList<>();
		spans.add(span(from, from + 20 * DAY));
		for (int d = 0; d < 20; d++)
		{
			spans.add(span(from + d * DAY, from + (d + 1) * DAY));
		}
		Set<String> accts = Collections.singleton(A);
		try (ProfileStore profile = new ProfileStore(root, options))
		{
			JournalLedgerStore store = new JournalLedgerStore(profile);
			SyntheticHistory.write(store, A, 30, 900, 9, IdSource.sequential("h"));
			AccountStore account = profile.account(A);
			account.tryAcquireLease();
			account.sealDue();
			assertTrue(account.isSealed(YearMonth.of(2025, 3)));
			LedgerEngine e = EngineKit.engine(store, clock, DAY);
			e.open().join();
			long base = check(e, store, spans, accts, "sealed");

			store.append(A, Collections.singletonList(line(flip("late", A, from + DAY + 5, 1_000_000), clock.get())));
			assertEquals(base + 1_000_000, check(e, store, spans, accts, "journaled today, closed then"));
			store.appendRemote(A, Collections.singletonList(line(flip("pulled", A, from + 3 * DAY + 5, 2_000_000), from + 4 * DAY)));
			assertTrue("a plain part next to the sealed one", account.directory().joinSegment("journal-2025-03.jsonl").exists());
			assertEquals(base + 3_000_000, check(e, store, spans, accts, "pulled into the sealed month"));
			account.sealDue();
			assertEquals(base + 3_000_000, check(e, store, spans, accts, "sealed again"));
			store.append(A, Collections.singletonList(line(VoidRecord.builder().transactionId("late").at(clock.get()).build(), clock.get())));
			assertEquals(base + 2_000_000, check(e, store, spans, accts, "voided"));
		}
	}

	/** The engine isn't told of the new lines: its answer comes from the journal, not from anything it kept. */
	private static long check(LedgerEngine e, LedgerStore store, List<TimeSpan> spans, Set<String> accts, String when)
		throws IOException
	{
		List<PeriodTotals> got = e.totals(spans, accts).join();
		for (int i = 0; i < spans.size(); i++)
		{
			assertEquals(when + " " + i, expected(store, spans.get(i), accts), of(got.get(i).getTotal()));
		}
		assertTrue(got.get(0).isLoadedFromDisk());
		return got.get(0).getTotal().getProfit();
	}
}
