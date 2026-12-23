package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.storage.columns.HandWrittenLines;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.YearMonth;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.After;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/**
 * Closed months under what goes wrong around them: a crash as the process dies (nothing rolled back), files another program
 * holds, zeros, a journal that comes back, a follower reading while the month is closed.
 */
public class ClosedMonthSafetyTest
{
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private static final YearMonth JAN = YearMonth.of(2026, 1);
	private static final YearMonth FEB = YearMonth.of(2026, 2);
	private final AtomicLong clock = new AtomicLong(T0);

	@After
	public void clear()
	{
		Sealer.sealStepHook = null;
	}

	private static List<LedgerRecord> trades(String p, int n, long at)
	{
		List<LedgerRecord> out = new ArrayList<>();
		for (int i = 0; i < n; i++)
		{
			out.add(trade(p + i, 100 + i % 7, true, 3, 300 + i, at + i));
		}
		return out;
	}

	private Filepath jan(String name, int n) throws Exception
	{
		Filepath root = tempRoot(name);
		clock.set(T0);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			s.append(trades("t", n, T0));
			clock.set(T0 + 40 * DAY);
			assertTrue(s.seal(JAN));
			s.append(trades("feb", 5, T0 + 40 * DAY));
		}
		return root;
	}

	private static Path file(Filepath root, String name)
	{
		return path(root).resolve(ACC).resolve(name);
	}

	private interface Step
	{
		Object run() throws Exception;
	}

	private static String attempt(Step s)
	{
		try
		{
			return "ok " + s.run();
		}
		catch (Throwable e)
		{
			return "THROWS " + e;
		}
	}

	private static List<String> raw(AccountStore s, YearMonth m) throws Exception
	{
		List<String> out = new ArrayList<>();
		s.scanMonthRaw(m, (e, t) -> out.add(t));
		return out;
	}

	/** A closed month whose sectors read as zeros: whole file, or only its first 4 KB. */
	@Test
	public void aZeroedMonth() throws Exception
	{
		List<String> bad = new ArrayList<>();
		for (boolean whole : new boolean[]{true, false})
		{
			Filepath root = jan("zero", 9000);
			Path col = file(root, Months.sealedName(JAN));
			byte[] b = Files.readAllBytes(col);
			Arrays.fill(b, 0, whole ? b.length : 4096, (byte) 0);
			Files.write(col, b);
			try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
			{
				String[] r = {
					"lease " + attempt(s::tryAcquireLease),
					"loadAll " + attempt(() -> { int[] n = {0}; s.loadAll(e -> n[0]++); return n[0]; }),
					"loadItem " + attempt(() -> { int[] n = {0}; s.loadItem(100, e -> n[0]++); return n[0]; }),
					"raw " + attempt(() -> raw(s, JAN).size()),
					"loadHot " + attempt(() -> { int[] n = {0}; s.loadHot(JAN, e -> n[0]++); return n[0]; }),
					"append " + attempt(() -> s.appendBatch(Collections.singletonList(new AccountStore.Append(trade("late", 100, true, 1, 9, T0), T0 + DAY, null))).size()),
					"seal " + attempt(() -> s.seal(JAN)),
					"after " + attempt(() -> raw(s, JAN).size()),
					"damaged " + s.health().get(StorageHealth.Event.MONTH_DAMAGED)};
				for (String x : r)
				{
					if (x.contains("THROWS"))
					{
						bad.add(x);
					}
				}
			}
		}
		assertEquals(Collections.emptyList(), bad);
	}

	/** The deleted plain journal comes back (a sync tool, a disk that lost the delete): the file itself says it holds it. */
	@Test
	public void thePlainJournalComesBack() throws Exception
	{
		Filepath root = tempRoot("back");
		clock.set(T0);
		byte[] plain;
		List<String> before;
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			s.append(trades("t", 30, T0));
			plain = Files.readAllBytes(file(root, Months.plainName(JAN)));
			before = raw(s, JAN);
			clock.set(T0 + 40 * DAY);
			assertTrue(s.seal(JAN));
		}
		Files.write(file(root, Months.plainName(JAN)), plain);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			assertEquals(before.size(), raw(s, JAN).size());
		}
	}

	/** Both directories damaged, then a crash between the index and the replace: do late lines keep their place? */
	@Test
	public void aCrashWhileClosingOverADamagedMonthKeepsPositions() throws Exception
	{
		Filepath root = jan("dmgcrash", 50);
		Path col = file(root, Months.sealedName(JAN));
		byte[] b = Files.readAllBytes(col);
		b[8] ^= 1;
		b[b.length - 15] ^= 1;
		Files.write(col, b);
		long late;
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			late = s.appendBatch(Collections.singletonList(new AccountStore.Append(trade("late", 100, true, 1, 9, T0), T0 + DAY, null))).get(0).offset();
			Sealer.sealStepHook = st ->
			{
				if (st.equals("indexed"))
				{
					throw new Error("crash"); // an Error: nothing is rolled back, as when the process dies
				}
			};
			try
			{
				s.seal(JAN);
				fail();
			}
			catch (Error e)
			{
				assertEquals("crash", e.getMessage());
			}
			Sealer.sealStepHook = null;
			s.crashForTest();
		}
		for (int i = 0; i < 2; i++)
		{
			try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
			{
				assertTrue(s.tryAcquireLease());
				List<JournalEntry> l = s.loadMonth(JAN);
				assertEquals(1, l.size());
				assertEquals("open " + i, late, l.get(0).offset());
				s.seal(JAN);
				assertEquals("closed again " + i, late, s.loadMonth(JAN).get(0).offset());
			}
		}
	}

	/** Crashes as an Error (no in-process roll-back, unlike the author's RuntimeException) at every step, sealing again and first time. */
	@Test
	public void realCrashes() throws Exception
	{
		for (boolean again : new boolean[]{false, true})
		{
			for (String step : new String[]{"verified", "indexed", "replaced", "deleted"})
			{
				for (int variant = 0; variant < 4; variant++)
				{
					Filepath root = tempRoot("crash");
					clock.set(T0);
					List<String> expected;
					List<Long> positions;
					try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
					{
						assertTrue(s.tryAcquireLease());
						s.append(trades("a", 40, T0));
						clock.set(T0 + 40 * DAY);
						if (again)
						{
							assertTrue(s.seal(JAN));
							s.appendBatch(Collections.singletonList(new AccountStore.Append(trade("late", 100, true, 1, 9, T0), T0 + DAY, null)));
						}
						expected = raw(s, JAN);
						positions = s.loadMonth(JAN).stream().map(JournalEntry::getPosition).collect(Collectors.toList());
						Sealer.sealStepHook = st ->
						{
							if (st.equals(step))
							{
								throw new Error("crash");
							}
						};
						try
						{
							s.seal(JAN);
							fail();
						}
						catch (Error e)
						{
							assertEquals("crash", e.getMessage());
						}
						Sealer.sealStepHook = null;
						s.crashForTest();
					}
					String what = step + " again=" + again + " variant=" + variant;
					if (variant == 1)
					{
						Files.delete(file(root, AccountStore.INDEX_FILE).toFile().exists() ? file(root, AccountStore.INDEX_FILE) : Files.createTempFile("x", "y"));
					}
					if (variant == 2)
					{
						// a late line lands in the leftover journal first, from a client that holds no lease
						try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
						{
							JournalEntry e = s.appendBatch(Collections.singletonList(new AccountStore.Append(trade("later", 100, true, 1, 9, T0), T0 + DAY, null))).get(0);
							List<String> now = raw(s, JAN);
							// a new plain journal gets a header too
							assertTrue(what, now.size() - expected.size() == 1 || now.size() - expected.size() == 2);
							assertEquals(what, expected, now.subList(0, expected.size()));
							expected = now;
							positions.add(e.getPosition());
						}
					}
					try (AccountStore follower = AccountStore.open(root, ACC, options(clock));
						AccountStore s = AccountStore.open(root, ACC, options(clock)))
					{
						assertEquals(what, expected, raw(follower, JAN));
						follower.poll();
						assertTrue(s.tryAcquireLease());
						assertEquals(what, expected, raw(s, JAN));
						assertEquals(what, positions, s.loadMonth(JAN).stream().map(JournalEntry::getPosition).collect(Collectors.toList()));
						assertEquals(what, expected, raw(follower, JAN));
						s.seal(JAN);
						assertEquals(what, expected, raw(s, JAN));
						assertEquals(what, expected, raw(follower, JAN));
						assertEquals(what, 0, follower.poll().size());
						assertEquals(what, positions, follower.loadMonth(JAN).stream().map(JournalEntry::getPosition).collect(Collectors.toList()));
					}
				}
			}
		}
	}

	/** Windows: another program holds a file open without sharing deletes. */
	@Test
	public void heldFiles() throws Exception
	{
		org.junit.Assume.assumeTrue(java.io.File.separatorChar == '\\');
		for (String held : new String[]{Months.plainName(JAN), Months.sealedName(JAN), AccountStore.INDEX_FILE})
		{
			Filepath root = jan("held", 30);
			try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
			{
				assertTrue(s.tryAcquireLease());
				s.appendBatch(Collections.singletonList(new AccountStore.Append(trade("late", 100, true, 1, 9, T0), T0 + DAY, null)));
				List<String> expected = raw(s, JAN);
				try (RandomAccessFile f = new RandomAccessFile(file(root, held).toFile(), "r"))
				{
					attempt(() -> s.seal(JAN)); // may fail, or leave a file for later
					assertEquals(held, expected, raw(s, JAN));
					assertEquals(held, 7, count(s));
				}
				s.appendBatch(Collections.singletonList(new AccountStore.Append(trade("late2", 100, true, 1, 9, T0), T0 + DAY, null)));
				List<String> now = raw(s, JAN);
				assertEquals(held, expected, now.subList(0, expected.size()));
				assertTrue(s.seal(JAN));
				assertEquals(held, now, raw(s, JAN));
				s.appendBatch(Collections.singletonList(new AccountStore.Append(trade("late3", 100, true, 1, 9, T0), T0 + DAY, null)));
			}
			try (Stream<Path> l = Files.list(path(root).resolve(ACC)))
			{
				assertEquals(held, 0, l.filter(p -> p.toString().endsWith(".tmp")).count());
			}
		}
	}

	private static int count(AccountStore s) throws Exception
	{
		int[] n = {0};
		s.loadItem(100, e -> n[0]++);
		return n[0];
	}

	/** The next writer starts after a crash while an antivirus still holds the leftover journal. */
	@Test
	public void theLeaseWhileTheLeftoverJournalIsHeld() throws Exception
	{
		org.junit.Assume.assumeTrue(java.io.File.separatorChar == '\\');
		Filepath root = tempRoot("heldstart");
		clock.set(T0);
		List<String> expected;
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			s.append(trades("a", 40, T0));
			expected = raw(s, JAN);
			clock.set(T0 + 40 * DAY);
			Sealer.sealStepHook = st ->
			{
				if (st.equals("replaced"))
				{
					throw new Error("crash");
				}
			};
			attempt(() -> s.seal(JAN));
			Sealer.sealStepHook = null;
			s.crashForTest();
		}
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			try (RandomAccessFile f = new RandomAccessFile(file(root, Months.plainName(JAN)).toFile(), "r"))
			{
				assertTrue("a held leftover journal doesn't keep the account from being written", s.tryAcquireLease());
				assertEquals(expected, raw(s, JAN));
			}
			assertEquals(expected, raw(s, JAN));
			s.seal(JAN);
			assertEquals(expected, raw(s, JAN));
		}
	}

	/** The writer closes a month while a follower is between two months of an item's history. */
	@Test
	public void aFollowerReadsAnItemWhileTheWriterSeals() throws Exception
	{
		Filepath root = tempRoot("race");
		clock.set(T0);
		try (AccountStore w = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(w.tryAcquireLease());
			w.append(trades("jan", 14, T0));
			clock.set(T0 + 30 * DAY);
			w.append(trades("feb", 14, T0 + 30 * DAY));
			clock.set(T0 + 70 * DAY);
			assertTrue(w.seal(JAN));
			try (AccountStore f = AccountStore.open(root, ACC, options(clock)))
			{
				assertEquals(4, count(f));
				List<String> got = new ArrayList<>();
				f.loadItem(100, e ->
				{
					if (got.isEmpty())
					{
						try
						{
							assertTrue(w.seal(FEB));
						}
						catch (Exception x)
						{
							throw new AssertionError(x);
						}
					}
					got.add(e.getRecord().toString());
				});
				assertEquals("a follower's item history", 4, got.size());
			}
		}
	}

	/** An older 2.0 client writes a month where a newer one stored a value it doesn't know (same file version). */
	@Test
	public void aNewerValueInTheSameFormat() throws Exception
	{
		Filepath root = jan("value", 30);
		Path col = file(root, Months.sealedName(JAN));
		String known = com.flippingutilities.v2.model.TradeState.COMPLETE.wire();
		Files.write(col, com.flippingutilities.v2.storage.columns.ClosedMonthVersionsTest.withText(Files.readAllBytes(col), known, known.substring(1) + "Q"));
		List<String> bad = new ArrayList<>();
		Filepath r2 = tempRoot("value2");
		Path to = Files.createDirectories(path(r2).resolve("accounts").resolve(ACC));
		try (Stream<Path> l = Files.list(path(root).resolve(ACC)))
		{
			for (Path x : l.collect(Collectors.toList()))
			{
				Files.copy(x, to.resolve(x.getFileName()));
			}
		}
		try (ProfileStore p = new ProfileStore(r2, options(clock)))
		{
			bad.add("backup " + attempt(() -> com.flippingutilities.v2.storage.export.BackupService.backup(p, Collections.singletonList(ACC), new java.io.ByteArrayOutputStream()).lines));
		}
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			bad.add("read " + attempt(() -> { int[] n = {0}; s.loadAll(e -> n[0]++); return n[0]; }) + " readOnly=" + s.isReadOnly());
			s.appendBatch(Collections.singletonList(new AccountStore.Append(trade("late", 100, true, 1, 9, T0), T0 + DAY, null)));
			bad.add("sealDue " + attempt(s::sealDue) + ", still due " + s.dueForSeal() + ", counted " + s.health().get(StorageHealth.Event.SEAL_VERIFY_FAILED));
		}
		assertTrue(bad.toString(), bad.stream().noneMatch(x -> x.contains("THROWS") || x.contains("still due [2")));
	}

	/** Copies people and tools make of a month. */
	@Test
	public void aCopyNextToTheMonths() throws Exception
	{
		List<String> readOnly = new ArrayList<>();
		for (String copy : new String[]{"journal-2026-01.col.bak", "journal-2026-01.jsonl.old", "journal-2026-01.col.partial", "journal-2026-01 (1).col", "journal-2026-01.col.damaged-5",
			"journal-2026-01.jsonl.torn-5", "journal-2026-01.jsonl.torn-5-1", "journal-2026-01-PC.col"})
		{
			Filepath root = jan("copy", 5);
			Files.copy(file(root, Months.sealedName(JAN)), file(root, copy));
			try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
			{
				if (s.isReadOnly())
				{
					readOnly.add(copy);
				}
			}
		}
	}

	// ------------------------------------------------------------------ random lines, closed against open

	private static String show(JournalEntry e)
	{
		return e == null ? "-" : e.getPosition() + "|" + e.getArrivedAt() + "|" + e.isRemote() + "|" + RecordCodec.encode(e.getRecord());
	}

	@Test
	public void randomJournalsReadTheSameClosed() throws Exception
	{
		List<String> failures = new ArrayList<>();
		for (int seed = 0; seed < 24; seed++)
		{
			int deleted = 0;
			HandWrittenLines z = HandWrittenLines.with(7000 + seed);
			Random r = new Random(seed);
			byte[] t = z.journal(400 + r.nextInt(seed == 0 ? 9000 : 800));
			Filepath a = tempRoot("rc");
			Filepath b = tempRoot("rp");
			clock.set(T0);
			AccountStore.open(a, ACC, options(clock)).close();
			AccountStore.open(b, ACC, options(clock)).close();
			clock.set(T0 + 40 * DAY);
			Files.write(file(b, Months.plainName(JAN)), t);
			try (AccountStore f = AccountStore.open(a, ACC, options(clock)))
			{
				List<String> followed = new ArrayList<>();
				f.poll();
				int from = 0;
				while (from < t.length)
				{
					int to = Math.min(t.length, from + 1 + r.nextInt(t.length / 2));
					while (t[to - 1] != '\n')
					{
						to++;
					}
					Files.write(file(a, Months.plainName(JAN)), Arrays.copyOfRange(t, from, to), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
					from = to;
					if (r.nextBoolean())
					{
						f.poll().forEach(e -> followed.add(show(e)));
					}
					try (AccountStore s = AccountStore.open(a, ACC, options(clock)))
					{
						assertTrue(s.tryAcquireLease());
						assertTrue("seed " + seed, s.seal(JAN));
						assertEquals(0, s.health().get(StorageHealth.Event.SEAL_VERIFY_FAILED));
						assertEquals("" + seed, to, s.monthEnd(JAN));
					}
					if (seed % 2 == 0 && r.nextInt(3) == 0)
					{
						deleted++;
						// else a seal and a second deletion between two polls look like no change to the follower
						f.poll().forEach(e -> followed.add(show(e)));
						Files.delete(file(a, AccountStore.INDEX_FILE));
						f.poll().forEach(e -> followed.add(show(e)));
					}
				}
				f.poll().forEach(e -> followed.add(show(e)));
				try (AccountStore s = AccountStore.open(a, ACC, options(clock)); AccountStore p = AccountStore.open(b, ACC, options(clock)))
				{
					List<String> x = new ArrayList<>();
					List<String> y = new ArrayList<>();
					Map<StorageHealth.Event, Long> base = new HashMap<>();
					for (StorageHealth.Event ev : StorageHealth.Event.values())
					{
						base.put(ev, s.health().get(ev));
					}
					p.scanMonthRaw(JAN, (e, l) -> x.add(show(e) + l));
					s.scanMonthRaw(JAN, (e, l) -> y.add(show(e) + l));
					assertEquals("raw " + seed, x, y);
					x.clear();
					y.clear();
					p.loadAll(e -> x.add(show(e)));
					s.loadAll(e -> y.add(show(e)));
					assertEquals("all " + seed, x, y);
					if (!x.equals(followed))
					{
						Set<String> miss = new LinkedHashSet<>(x);
						miss.removeAll(followed);
						failures.add("followed " + seed);
					}
					for (StorageHealth.Event ev : new StorageHealth.Event[]{StorageHealth.Event.INVALID_RECORD, StorageHealth.Event.UNKNOWN_KIND, StorageHealth.Event.MALFORMED_LINE})
					{
						assertEquals(seed + " " + ev, p.health().get(ev), s.health().get(ev) - base.get(ev));
					}
					for (int item = 550; item < 562; item++)
					{
						int it = item;
						Set<String> i1 = new TreeSet<>();
						Set<String> i2 = new TreeSet<>();
						// lines that don't name their items depend on what was read before: left out
						p.loadItem(it, e -> { if (named(e)) { i1.add(show(e)); } });
						s.loadItem(it, e -> { if (named(e)) { i2.add(show(e)); } });
						i1.removeIf(l -> l.contains("\"k\":\"x") || l.contains("\"k\":\"d\""));
						i2.removeIf(l -> l.contains("\"k\":\"x") || l.contains("\"k\":\"d\""));
						assertEquals(seed + " item " + it, i1, i2);
					}
					for (int n = 0; n < 5; n++)
					{
						long at = r.nextInt(t.length);
						x.clear();
						y.clear();
						p.scanMonthFrom(JAN, at, e -> x.add(show(e)));
						s.scanMonthFrom(JAN, at, e -> y.add(show(e)));
						assertEquals(seed + " from " + at, x, y);
					}
				}
			}
		}
		assertEquals(Collections.emptyList(), failures);
	}

	private static boolean named(JournalEntry e)
	{
		return e.getItems().length > 0;
	}
}
