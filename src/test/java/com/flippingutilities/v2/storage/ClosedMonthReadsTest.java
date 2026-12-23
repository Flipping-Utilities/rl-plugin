package com.flippingutilities.v2.storage;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.ledger.TimeSpan;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import org.junit.experimental.categories.Category;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/**
 * Two stores get the same lines; one closes its months at random moments, the other never does. Every read must give the
 * same lines at the same positions, for a store opened anew as well, and a follower must see each line once.
 */
public class ClosedMonthReadsTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private static final YearMonth[] MONTHS = {YearMonth.of(2025, 11), YearMonth.of(2025, 12), YearMonth.of(2026, 1)};

	private static String show(JournalEntry e)
	{
		return e == null ? "unreadable" : e.getPosition() + "|" + e.getArrivedAt() + "|" + Arrays.toString(e.getItems()) + "|" + e.isRemote()
			+ "|" + RecordCodec.encode(e.getRecord());
	}

	private interface Read
	{
		void of(AccountStore s, AccountStore.Sink sink) throws IOException;
	}

	private static List<String> read(AccountStore s, Read r) throws IOException
	{
		List<String> out = new ArrayList<>();
		r.of(s, e -> out.add(show(e)));
		return out;
	}

	private static void same(String what, AccountStore closed, AccountStore plain, Read r) throws IOException
	{
		List<String> expected = read(plain, r);
		List<String> got = read(closed, r);
		if (!expected.equals(got))
		{
			for (int i = 0; i < Math.max(expected.size(), got.size()); i++)
			{
				assertEquals(what + ", line " + i, i < expected.size() ? expected.get(i) : null, i < got.size() ? got.get(i) : null);
			}
		}
	}

	private static void sameReads(String what, AccountStore closed, AccountStore plain, Random random) throws IOException
	{
		assertEquals(what, plain.months(), closed.months());
		same(what + " all", closed, plain, AccountStore::loadAll);
		Set<Integer> items = new TreeSet<>();
		plain.loadAll(e -> Arrays.stream(e.getItems()).forEach(items::add));
		for (YearMonth m : plain.months())
		{
			assertEquals(what, plain.monthEnd(m), closed.monthEnd(m));
			List<String> expected = new ArrayList<>();
			List<String> got = new ArrayList<>();
			plain.scanMonthRaw(m, (e, line) -> expected.add(show(e) + line));
			closed.scanMonthRaw(m, (e, line) -> got.add(show(e) + line));
			assertEquals(what + " raw " + m, expected, got);
			for (int i = 0; i < 2; i++)
			{
				long from = random.nextInt((int) plain.monthEnd(m) + 10);
				same(what + " from " + from, closed, plain, (s, sink) -> s.scanMonthFrom(m, from, sink));
			}
			long exact = plain.loadMonth(m).stream().mapToLong(JournalEntry::offset).skip(3).findFirst().orElse(0);
			same(what + " from a line", closed, plain, (s, sink) -> s.scanMonthFrom(m, exact, sink));
			same(what + " hot from " + m, closed, plain, (s, sink) -> s.loadHot(m, sink));
			same(what + " range from " + m, closed, plain, (s, sink) -> s.loadMonths(m, MONTHS[1], sink));
			for (long len : new long[]{DAY, 20 * DAY})
			{
				long start = Months.startMs(m) + random.nextInt(20) * DAY;
				List<TimeSpan> spans = Arrays.asList(new TimeSpan(start, start + len), new TimeSpan(start + 25 * DAY, start + 26 * DAY));
				same(what + " settling", closed, plain, (s, sink) -> s.loadSettling(m, MONTHS[2], spans, e ->
				{
					// a month that can't change these totals is skipped only when it is closed
					if (e.getRecord() instanceof VoidRecord || (e.getRecord() instanceof TransactionRecord
						&& spans.stream().anyMatch(x -> x.contains(((TransactionRecord) e.getRecord()).getClosedAt()))))
					{
						sink.accept(e);
					}
				}));
			}
		}
		List<Integer> some = new ArrayList<>(items);
		Collections.shuffle(some, random);
		for (int item : some.subList(0, Math.min(4, some.size())))
		{
			same(what + " item " + item, closed, plain, (s, sink) -> s.loadItem(item, sink));
			same(what + " item " + item + " late", closed, plain, (s, sink) -> s.loadItem(item, MONTHS[1], sink));
		}
		Set<Integer> many = new TreeSet<>(some.subList(0, Math.min(5, some.size())));
		same(what + " items", closed, plain, (s, sink) -> s.loadItems(many, sink));
		same(what + " items of a month", closed, plain, (s, sink) -> s.loadItemsMonth(MONTHS[0], many, sink));
	}

	/** Lines that aren't text reach a journal only through damage: both stores get the same bytes. */
	private static void damage(AccountStore s, YearMonth m, byte[] line) throws IOException
	{
		Path plain = path(s.directory()).resolve(Months.plainName(m));
		if (Files.exists(plain))
		{
			Files.write(plain, line, StandardOpenOption.APPEND);
		}
	}

	/** The first line after a seal starts a new plain journal, with a header of its own: the other store gets it too. */
	private static void append(AccountStore closed, AccountStore plain, YearMonth m, List<String> batch) throws IOException
	{
		Path file = path(closed.directory()).resolve(Months.plainName(m));
		boolean again = closed.isSealed(m) && !Files.exists(file);
		long[] at = closed.appendLines(m, batch);
		if (again)
		{
			batch.add(0, new String(Files.readAllBytes(file), StandardCharsets.UTF_8).split("\n")[0]);
		}
		long[] expected = plain.appendLines(m, batch);
		assertArrayEquals(again ? Arrays.copyOfRange(expected, 1, expected.length) : expected, at);
	}

	@Test
	public void everyReadIsTheSameWhetherMonthsAreClosedOrNot() throws Exception
	{
		for (int seed = 0; seed < 2; seed++)
		{
			run(seed, 250);
		}
	}

	/** Months of several row groups, and more seeds. */
	@Test
	@Category(SlowTests.class)
	public void longMonthsReadTheSameToo() throws Exception
	{
		run(100, 14_000);
		for (int seed = 4; seed < 20; seed++)
		{
			run(seed, 1500);
		}
	}

	private void run(int seed, int target) throws Exception
	{
		Random random = new Random(seed);
		AtomicLong clock = new AtomicLong(Months.startMs(MONTHS[0]));
		Filepath closedRoot = tempRoot("closed");
		Filepath plainRoot = tempRoot("plain");
		RandomJournal journal = new RandomJournal(random, seed % 4 == 0);
		List<String> followed = new ArrayList<>();
		try (AccountStore closed = AccountStore.open(closedRoot, ACC, options(clock));
			AccountStore plain = AccountStore.open(plainRoot, ACC, options(clock));
			AccountStore follower = AccountStore.open(closedRoot, ACC, options(clock)))
		{
			assertTrue(closed.tryAcquireLease());
			assertTrue(plain.tryAcquireLease());
			follower.poll();
			int lines = 0;
			while (lines < target)
			{
				YearMonth m = MONTHS[Math.min(2, lines * 3 / target)];
				if (random.nextInt(6) == 0)
				{
					m = MONTHS[random.nextInt(3)]; // a late line, as sync pulls them
				}
				clock.set(Months.startMs(m) + (long) (random.nextDouble() * 27 * DAY));
				List<String> batch = new ArrayList<>();
				for (int i = random.nextInt(target / 60); i >= 0; i--)
				{
					journal.next(clock.get()).stream().filter(l -> l.indexOf('\r') < 0).forEach(batch::add);
				}
				if (batch.isEmpty())
				{
					continue;
				}
				append(closed, plain, m, batch);
				lines += batch.size();
				if (seed % 4 == 1 && random.nextInt(10) == 0)
				{
					byte[] b = {(byte) 0xC3, 1, (byte) 0xFF, '"', '\r', '\n'};
					damage(plain, m, b);
					damage(closed, m, b);
				}
				if (random.nextInt(4) == 0)
				{
					closed.seal(MONTHS[random.nextInt(3)]);
				}
				if (random.nextInt(3) == 0)
				{
					follower.poll().forEach(e -> followed.add(show(e)));
				}
			}
			sameReads(seed + ":", closed, plain, random);
			follower.poll().forEach(e -> followed.add(show(e)));
			List<String> all = read(plain, AccountStore::loadAll);
			Collections.sort(all);
			Collections.sort(followed);
			assertEquals("a follower sees each line once", all, followed);
			sameReads(seed + ": follower", follower, plain, random);
			closed.setFollowing(false);
			for (YearMonth m : MONTHS)
			{
				closed.seal(m);
			}
			sameReads(seed + ": all closed", closed, plain, random);
			assertEquals(0, closed.health().get(StorageHealth.Event.MONTH_DAMAGED));
			assertEquals(0, closed.health().get(StorageHealth.Event.SEAL_VERIFY_FAILED));
		}
		// opened anew, with the index and without it
		for (int i = 0; i < 2; i++)
		{
			try (AccountStore closed = AccountStore.open(closedRoot, ACC, options(clock));
				AccountStore plain = AccountStore.open(plainRoot, ACC, options(clock)))
			{
				read(plain, AccountStore::loadAll); // teaches it the items of lines that don't name theirs
				sameReads(seed + ": opened again", closed, plain, random);
			}
			Files.deleteIfExists(path(closedRoot).resolve(ACC).resolve(AccountStore.INDEX_FILE));
		}
	}

	/** Accented and multi-byte text: positions are bytes, whatever the characters. */
	@Test
	public void positionsAreBytesInAnyLanguage() throws Exception
	{
		AtomicLong clock = new AtomicLong(T0);
		Filepath root = tempRoot("text");
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			List<AccountStore.Append> batch = new ArrayList<>();
			for (String note : new String[]{"été à Noël", "日本語", "😀", "plain", null})
			{
				batch.add(new AccountStore.Append(trade("n" + batch.size(), 4151, true, 1, 10, T0).toBuilder().note(note).build(), T0, null));
			}
			List<JournalEntry> written = s.appendBatch(batch);
			byte[] text = Files.readAllBytes(path(s.directory()).resolve(Months.plainName(YearMonth.of(2026, 1))));
			clock.set(T0 + 60 * DAY);
			s.sealDue();
			List<JournalEntry> read = s.loadMonth(YearMonth.of(2026, 1));
			for (int i = 0; i < written.size(); i++)
			{
				assertEquals(written.get(i).getPosition(), read.get(i).getPosition());
				assertEquals(written.get(i).getRecord(), read.get(i).getRecord());
				int at = (int) read.get(i).offset();
				String line = new String(text, at, text.length - at, StandardCharsets.UTF_8);
				assertTrue(line.startsWith(JournalLines.encode(batch.get(i).getRecord(), T0, null) + "\n"));
			}
			assertEquals(text.length, s.monthEnd(YearMonth.of(2026, 1)));
		}
	}
}
