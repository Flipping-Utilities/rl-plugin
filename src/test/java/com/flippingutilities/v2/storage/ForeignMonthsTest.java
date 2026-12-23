package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.storage.columns.MonthFile;
import com.flippingutilities.v2.storage.columns.RowFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/**
 * Closed months this build can't read: never passed over without a word, never written over, never deleted. A newer
 * format makes the account read-only; the format of 2.0 test builds is set aside and the account upgraded again; damage
 * costs only the lines it hit and moves no other line.
 */
public class ForeignMonthsTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private static final YearMonth JAN = YearMonth.of(2026, 1);

	private final AtomicLong clock = new AtomicLong(T0);

	/** An account with a closed January. */
	private Filepath closedJanuary(String name, int trades) throws IOException
	{
		Filepath root = tempRoot(name);
		clock.set(T0);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			for (int from = 0; from < trades; from += 1000)
			{
				List<LedgerRecord> batch = new ArrayList<>();
				for (int i = from; i < Math.min(trades, from + 1000); i++)
				{
					batch.add(trade("t" + i, 100 + i % 7, true, 1, 10, T0 + i));
				}
				s.append(batch);
			}
			clock.set(T0 + 40 * DAY);
			assertTrue(s.seal(JAN));
		}
		return root;
	}

	private static List<String> names(Path dir) throws IOException
	{
		try (Stream<Path> s = Files.list(dir))
		{
			return s.map(p -> p.getFileName().toString()).sorted().collect(Collectors.toList());
		}
	}

	private void assertReadOnly(Filepath root, String why) throws IOException
	{
		Path dir = path(root).resolve(ACC);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			s.tryAcquireLease();
			s.loadAll(e -> { });
			assertTrue(why, s.isReadOnly());
			byte[] month = Files.readAllBytes(dir.resolve(Months.sealedName(JAN)));
			List<String> before = names(dir);
			try
			{
				s.append(Collections.singletonList(trade("new", 100, true, 1, 10, clock.get())));
				fail(why + ": nothing may be written");
			}
			catch (IllegalStateException expected)
			{
				// read-only
			}
			assertArrayEquals(month, Files.readAllBytes(dir.resolve(Months.sealedName(JAN))));
			assertEquals(before, names(dir));
		}
	}

	@Test
	public void aNewerMonthFormatMakesTheAccountReadOnly() throws Exception
	{
		Filepath root = closedJanuary("newer-file", 20);
		Path month = path(root).resolve(ACC).resolve(Months.sealedName(JAN));
		byte[] b = Files.readAllBytes(month);
		b[4]++;
		b[b.length - 5]++;
		Files.write(month, b);
		assertReadOnly(root, "the file says so");

		// and as soon as the account opens when a newer build's index tells of it
		root = closedJanuary("newer-index", 20);
		Path index = path(root).resolve(ACC).resolve(AccountStore.INDEX_FILE);
		String json = new String(AtomicFiles.gunzip(Files.readAllBytes(index)), StandardCharsets.UTF_8);
		Files.write(index, AtomicFiles.gzip(json.replace("\"format\":" + MonthFile.VERSION, "\"format\":" + (MonthFile.VERSION + 1))
			.getBytes(StandardCharsets.UTF_8)));
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.isReadOnly());
		}
		assertReadOnly(root, "the index says so");
	}

	@Test
	public void aMonthFileOfAnUnknownKindMakesTheAccountReadOnly() throws Exception
	{
		for (String name : new String[]{"journal-2025-12.col2", "journal-2025-12.parquet", "journal-2025-12.jsonl.zst", "journal-2025-12.jsonl.gz"})
		{
			Filepath root = closedJanuary("unknown", 5);
			Files.write(path(root).resolve(ACC).resolve(name), new byte[]{1, 2, 3});
			try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
			{
				assertTrue(name + ": at the open", s.isReadOnly());
			}
			assertReadOnly(root, name);
			assertTrue(Files.exists(path(root).resolve(ACC).resolve(name)));
		}
		// what the store itself leaves next to its months isn't one
		Filepath root = closedJanuary("known", 5);
		for (String name : new String[]{"journal-2026-01.jsonl.torn-1768003200000", "journal-2026-01.col.damaged-1768003200000",
			"journal-2026-01.col.tmp", "journal-2026-01.jsonl.1a2b3c.tmp", "journal-2026.txt"})
		{
			Files.write(path(root).resolve(ACC).resolve(name), new byte[]{1, 2, 3});
		}
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			assertFalse(s.isReadOnly());
		}
	}

	@Test
	public void aFolderInTheTestBuildsFormatIsSetAsideWhole() throws Exception
	{
		Filepath root = tempRoot("old");
		Path old = Files.createDirectories(path(root).resolve(ACC));
		Files.write(old.resolve("journal-2025-12.jsonl.gz"), new byte[]{1, 2, 3});
		Files.write(old.resolve("journal-2026-01.jsonl"), "{}\n".getBytes(StandardCharsets.UTF_8));
		Files.write(old.resolve("account.json"), "{\"v\":1}".getBytes(StandardCharsets.UTF_8));
		// an earlier rebuild's folder, which a start puts back when the account's own is missing
		Path rebuilt = Files.createDirectories(path(root).resolve(ACC + ".rebuild-1768003200000"));
		Files.write(rebuilt.resolve("journal-2025-12.jsonl.gz"), new byte[]{4});
		Path other = Files.createDirectories(path(root).resolve("42"));
		Files.write(other.resolve("journal-2026-01.jsonl"), "{}\n".getBytes(StandardCharsets.UTF_8));

		Dirs.recoverLeftovers(root, "42");
		assertTrue("only the account asked for", Files.exists(old));
		Dirs.recoverLeftovers(root, null);
		assertFalse(Files.exists(old));
		assertFalse(Files.exists(rebuilt));
		assertTrue(Files.exists(other));
		List<String> aside = names(path(root)).stream().filter(n -> n.contains(".old-format-")).collect(Collectors.toList());
		assertEquals(2, aside.size());
		assertEquals("nothing is deleted", Arrays.asList("account.json", "journal-2025-12.jsonl.gz", "journal-2026-01.jsonl"),
			names(path(root).resolve(aside.get(0))));
		Dirs.recoverLeftovers(root, null);
		assertEquals("and it stays", aside, names(path(root)).stream().filter(n -> n.contains(".old-format-")).collect(Collectors.toList()));
	}

	// ------------------------------------------------------------------ damage

	private static List<String> positions(AccountStore s) throws IOException
	{
		List<String> out = new ArrayList<>();
		s.loadMonth(JAN).forEach(e -> out.add(e.getPosition() + " " + e.getRecord()));
		return out;
	}

	/** A damaged part costs its lines; the others keep their positions through late lines and another seal. */
	@Test
	public void damageMovesNoOtherLine() throws Exception
	{
		Filepath root = closedJanuary("damage", 9000);
		Path month = path(root).resolve(ACC).resolve(Months.sealedName(JAN));
		List<String> all;
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			all = positions(s);
			assertEquals(9000, all.size());
		}
		byte[] b = Files.readAllBytes(month);
		b[b.length / 2] ^= 16; // in the second of three row groups
		Files.write(month, b);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			List<String> left = positions(s);
			assertTrue("only that part is missing: " + left.size(), left.size() > 4500 && left.size() < 5000);
			assertTrue(all.containsAll(left));
			assertEquals("counted once", 1, s.health().get(StorageHealth.Event.MONTH_DAMAGED));
			long end = s.monthEnd(JAN);
			JournalEntry late = s.appendBatch(Collections.singletonList(new AccountStore.Append(trade("late", 100, true, 1, 9, T0),
				T0 + DAY, null))).get(0);
			assertTrue(late.offset() > end);
			assertTrue(s.seal(JAN));
			left.add(late.getPosition() + " " + late.getRecord());
			assertEquals(left, positions(s));
			// the damaged part is still in the file, byte for byte: nothing more was lost, so no copy is needed
			assertTrue(names(month.getParent()).stream().noneMatch(n -> n.contains(".damaged-")));
		}
	}

	/** Nothing of the file can be read: it is kept aside, and the index still tells where the next lines go. */
	@Test
	public void aMonthDamagedAtBothEndsIsKeptAsideAndLateLinesKeepTheirPlace() throws Exception
	{
		Filepath root = closedJanuary("both-ends", 50);
		Path month = path(root).resolve(ACC).resolve(Months.sealedName(JAN));
		byte[] b = Files.readAllBytes(month);
		b[8] ^= 1;
		b[b.length - 15] ^= 1;
		Files.write(month, b);
		assertTrue(MonthFile.of(b).isDamaged());
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			long end = s.monthEnd(JAN);
			assertTrue(end > 5000);
			assertEquals(0, s.loadMonth(JAN).size());
			JournalEntry late = s.appendBatch(Collections.singletonList(new AccountStore.Append(trade("late", 100, true, 1, 9, T0),
				T0 + DAY, null))).get(0);
			assertTrue(late.offset() > end);
			assertTrue(s.seal(JAN));
			assertEquals(Collections.singletonList(late.getPosition() + " " + late.getRecord()), positions(s));
			String aside = names(month.getParent()).stream().filter(n -> n.contains(".damaged-")).findFirst().orElse(null);
			assertNotNull("kept", aside);
			assertArrayEquals(b, Files.readAllBytes(month.resolveSibling(aside)));
			assertTrue(s.health().corruptionEvents() > 0);
		}
		// a new store reads the same without the index
		Files.delete(month.resolveSibling(AccountStore.INDEX_FILE));
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertEquals(1, positions(s).size());
		}
	}

	/** An invalid record (or anything columns can't hold) is kept as it is, and counted at every session. */
	@Test
	public void linesNobodyUnderstandsAreKeptByteForByte() throws Exception
	{
		Filepath root = tempRoot("odd");
		List<String> odd = Arrays.asList("not json", "{\"k\":\"zz\",\"i\":\"7f1c2d3e-0000-4000-8000-000000000001\",\"n\":[1.50, \"é\"]}",
			"{\"k\":\"t\",\"i\":\"a\"}", "{\"k\":\"f\",\"t\":\"a\",\"s\":-3,\"it\":4,\"b\":true,\"q\":-1,\"sp\":2,\"a0\":5,\"ql\":\"live\"}",
			"{\"k\":\"t\",\"i\":\"b\",\"it\":4,\"b\":true,\"q\":1,\"f\":1,\"sp\":2,\"st\":\"COMPLETE\",\"c\":1,\"u\":2,\"later\":{\"x\":1}}",
			"{ \"k\":\"xv\", \"i\":\"spaces\", \"a\":1 }");
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			s.appendLines(JAN, odd);
			List<String> before = new ArrayList<>();
			s.scanMonthRaw(JAN, (e, line) -> before.add((e == null ? "-" : e.getRecord().toString()) + line));
			clock.set(T0 + 40 * DAY);
			assertTrue(s.seal(JAN));
			List<String> after = new ArrayList<>();
			s.scanMonthRaw(JAN, (e, line) -> after.add((e == null ? "-" : e.getRecord().toString()) + line));
			assertEquals(before, after);
			assertEquals(odd.size() + 1, after.size());
		}
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			StorageHealth.Event[] events = {StorageHealth.Event.MALFORMED_LINE, StorageHealth.Event.INVALID_RECORD,
				StorageHealth.Event.UNKNOWN_KIND};
			long[] before = Arrays.stream(events).mapToLong(s.health()::get).toArray(); // totals of every session
			s.loadAll(e -> { });
			s.loadAll(e -> { });
			long[] counted = new long[events.length];
			for (int i = 0; i < events.length; i++)
			{
				counted[i] = s.health().get(events[i]) - before[i];
			}
			assertArrayEquals(new long[]{2, 1, 1}, counted);
		}
		MonthFile f = MonthFile.read(root.joinSegment(ACC).joinSegment(Months.sealedName(JAN)));
		f.read(RowFilter.LINES, (offset, length, d, text, items) -> { }, (offset, lines) -> fail());
	}
}
