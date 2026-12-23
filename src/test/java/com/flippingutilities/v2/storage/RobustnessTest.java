package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TradeRecord;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.After;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/**
 * Crash and corruption fuzzing: a crash at every step of a seal, torn tails at random offsets, damaged closed months, index and
 * state files. Nothing that reached the journal whole may be lost, nothing may be invented, and the store keeps
 * working.
 */
public class RobustnessTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private static final YearMonth JAN = YearMonth.of(2026, 1);

	private final AtomicLong clock = new AtomicLong(T0);

	@After
	public void clearHook()
	{
		Sealer.sealStepHook = null;
	}

	static final class SimulatedCrash extends RuntimeException
	{
		SimulatedCrash(String step)
		{
			super("crash at " + step);
		}
	}

	private static List<String> raw(AccountStore s, YearMonth m) throws IOException
	{
		List<String> out = new ArrayList<>();
		s.scanMonthRaw(m, (e, text) -> out.add(text));
		return out;
	}

	private static List<String> tradeIds(AccountStore s) throws IOException
	{
		List<String> out = new ArrayList<>();
		s.loadAll(e ->
		{
			if (e.getRecord() instanceof TradeRecord)
			{
				out.add(((TradeRecord) e.getRecord()).getId());
			}
		});
		return out;
	}

	private static List<LedgerRecord> trades(String prefix, int n, long at)
	{
		List<LedgerRecord> out = new ArrayList<>();
		for (int i = 0; i < n; i++)
		{
			out.add(trade(prefix + i, 100 + (i % 7), i % 2 == 0, 3, 300 + i, at + i));
		}
		return out;
	}

	private static List<Path> files(Filepath dir) throws IOException
	{
		try (Stream<Path> s = Files.list(path(dir)))
		{
			return s.sorted().collect(Collectors.toList());
		}
	}

	// ------------------------------------------------------------------ seal crashes

	@Test
	public void aCrashAtAnySealStepLosesNothing() throws Exception
	{
		for (boolean reseal : new boolean[]{false, true})
		{
			for (String step : Arrays.asList("verified", "indexed", "replaced", "deleted"))
			{
				crashDuringSeal(step, reseal, false);
				crashDuringSeal(step, reseal, true);
			}
		}
	}

	/** @param indexLost the index is damaged too: the closed file itself tells what of the plain journal it holds */
	private void crashDuringSeal(String step, boolean reseal, boolean indexLost) throws Exception
	{
		Filepath root = tempRoot("crash");
		Filepath dir = root.joinSegment(ACC);
		List<String> expected;
		clock.set(T0);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			s.append(trades("a", 40, T0));
			clock.set(T0 + 5 * DAY);
			s.append(trades("b", 40, T0 + 5 * DAY));
			clock.set(T0 + 40 * DAY);
			if (reseal)
			{
				assertTrue(s.seal(JAN));
				// a late line arriving in the sealed month (arrival = its own time), sealed again below
				s.appendBatch(Collections.singletonList(new AccountStore.Append(trade("late", 100, true, 1, 9, T0 + DAY),
					T0 + 6 * DAY, null)));
			}
			expected = raw(s, JAN);
			Sealer.sealStepHook = st ->
			{
				if (st.equals(step))
				{
					throw new SimulatedCrash(st);
				}
			};
			try
			{
				s.seal(JAN);
				fail("no crash at " + step);
			}
			catch (SimulatedCrash expectedCrash)
			{
				// the process "dies" here
			}
			Sealer.sealStepHook = null;
		}
		String what = step + (reseal ? " (re-seal)" : "") + (indexLost ? " without the index" : "");
		if (indexLost)
		{
			Files.write(path(dir).resolve(AccountStore.INDEX_FILE), new byte[]{1, 2, 3});
		}
		// a reader that doesn't take the lease (no housekeeping) already sees every line exactly once
		try (AccountStore reader = AccountStore.open(root, ACC, options(clock)))
		{
			assertEquals(what, expected, raw(reader, JAN));
		}
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			assertEquals(what, expected, raw(s, JAN));
			s.seal(JAN);
			assertEquals(what, expected, raw(s, JAN));
			assertTrue(what, s.isSealed(JAN));
			assertEquals(what, 0, s.health().get(StorageHealth.Event.MALFORMED_LINE));
			assertFalse(what, Files.exists(path(dir).resolve(Months.plainName(JAN))));
			// the index agrees with the data: one item's history through it equals a full scan's
			Set<String> fromIndex = new HashSet<>();
			s.loadItem(100, e -> fromIndex.add(((TradeRecord) e.getRecord()).getId()));
			Set<String> fromScan = new HashSet<>();
			s.scanMonth(JAN, e ->
			{
				if (e.getRecord() instanceof TradeRecord && ((TradeRecord) e.getRecord()).getItemId() == 100)
				{
					fromScan.add(((TradeRecord) e.getRecord()).getId());
				}
			});
			assertEquals(what, fromScan, fromIndex);
			for (Path p : files(dir))
			{
				assertFalse(what + ": stale " + p, p.getFileName().toString().endsWith(".tmp"));
			}
		}
	}

	// ------------------------------------------------------------------ torn tails

	@Test
	public void tornTailsAtRandomOffsetsKeepEveryWholeLine() throws Exception
	{
		Random rnd = new Random(42);
		for (int iter = 0; iter < 120; iter++)
		{
			Filepath root = tempRoot("torn");
			clock.set(T0);
			try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
			{
				s.append(trades("t", 30, T0));
			}
			Path plain = path(root).resolve(ACC).resolve(Months.plainName(JAN));
			byte[] whole = Files.readAllBytes(plain);
			int headerEnd = indexOf(whole, (byte) '\n', 0) + 1;
			int cut = headerEnd + rnd.nextInt(whole.length - headerEnd);
			byte[] torn = Arrays.copyOf(whole, cut);
			int garbage = rnd.nextInt(3); // 0: none, 1: binary junk without newline, 2: a junk line
			if (garbage == 1)
			{
				byte[] junk = new byte[1 + rnd.nextInt(40)];
				rnd.nextBytes(junk);
				for (int i = 0; i < junk.length; i++)
				{
					if (junk[i] == '\n')
					{
						junk[i] = 'x';
					}
				}
				torn = concat(torn, junk);
			}
			else if (garbage == 2)
			{
				torn = concat(torn, "\n{\"k\":\"t\",\"broken\n".getBytes());
			}
			Files.write(plain, torn);
			// expected: the trades whose line ended (newline included) before the cut
			List<String> expected = new ArrayList<>();
			int pos = headerEnd;
			for (int i = 0; i < 30; i++)
			{
				int nl = indexOf(whole, (byte) '\n', pos);
				// cut right before its own newline: the junk line's leading newline completes the line, and without
				// junk the repair adds the newline (a whole record is kept, not cut)
				if (nl < cut || (garbage != 1 && nl == cut))
				{
					expected.add("t" + i);
				}
				pos = nl + 1;
			}
			boolean lease = rnd.nextBoolean();
			try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
			{
				if (lease)
				{
					assertTrue(s.tryAcquireLease());
				}
				boolean wholeRecordKept = garbage == 0 && whole[cut] == '\n';
				// a reader without the lease stops before the unterminated record; the repair (lease or append) keeps it
				List<String> before = wholeRecordKept && !lease ? expected.subList(0, expected.size() - 1) : expected;
				assertEquals("iter " + iter, before, tradeIds(s));
				s.append(trades("after", 2, T0 + DAY));
				List<String> after = new ArrayList<>(expected);
				after.add("after0");
				after.add("after1");
				assertEquals("iter " + iter, after, tradeIds(s));
				// a junk line ending with a newline completes the cut line: malformed, not torn
				boolean tornTail = garbage == 1 || (garbage == 0 && whole[cut - 1] != '\n');
				if (garbage == 2 && whole[cut - 1] != '\n')
				{
					assertTrue("iter " + iter, s.health().get(StorageHealth.Event.MALFORMED_LINE) > 0);
				}
				if (tornTail)
				{
					assertTrue("iter " + iter, s.health().get(StorageHealth.Event.TORN_TAIL_REPAIRED) > 0);
					assertEquals("torn bytes kept aside, a whole record kept in place", !wholeRecordKept,
						files(root.joinSegment(ACC)).stream().anyMatch(p -> p.getFileName().toString().contains(".torn-")));
				}
			}
			try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
			{
				assertEquals(expected.size() + 2, tradeIds(s).size());
			}
		}
	}

	private static int indexOf(byte[] b, byte v, int from)
	{
		for (int i = from; i < b.length; i++)
		{
			if (b[i] == v)
			{
				return i;
			}
		}
		return b.length;
	}

	private static byte[] concat(byte[] a, byte[] b)
	{
		byte[] out = Arrays.copyOf(a, a.length + b.length);
		System.arraycopy(b, 0, out, a.length, b.length);
		return out;
	}

	// ------------------------------------------------------------------ damaged files

	@Test
	public void aDamagedClosedMonthNeverThrowsOrInventsRecords() throws Exception
	{
		Random rnd = new Random(7);
		Set<String> all = new HashSet<>();
		for (int i = 0; i < 400; i++)
		{
			all.add("g" + i);
		}
		for (int iter = 0; iter < 60; iter++)
		{
			Filepath root = tempRoot("damaged");
			clock.set(T0);
			try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
			{
				assertTrue(s.tryAcquireLease());
				s.append(trades("g", 400, T0));
				clock.set(T0 + 40 * DAY);
				assertTrue(s.seal(JAN));
			}
			Path month = path(root).resolve(ACC).resolve(Months.sealedName(JAN));
			byte[] b = Files.readAllBytes(month);
			int flips = 1 + rnd.nextInt(4);
			for (int f = 0; f < flips; f++)
			{
				int at = rnd.nextInt(b.length);
				b[at] ^= (byte) (1 << rnd.nextInt(8));
			}
			if (rnd.nextInt(4) == 0)
			{
				b = Arrays.copyOf(b, rnd.nextInt(b.length)); // truncated too
			}
			Files.write(month, b);
			try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
			{
				assertTrue(s.tryAcquireLease());
				List<String> ids = tradeIds(s);
				assertTrue("iter " + iter + ": invented records", all.containsAll(ids));
				assertEquals("iter " + iter + ": duplicates", ids.size(), new HashSet<>(ids).size());
				s.loadItem(100, e ->
				{
				});
				s.loadRecent(3);
				if (ids.size() < all.size())
				{
					assertTrue("iter " + iter, s.health().corruptionEvents() > 0);
				}
				// still writable, and a late line re-seals around the damage
				s.appendBatch(Collections.singletonList(new AccountStore.Append(trade("late", 100, true, 1, 9, T0 + DAY),
					T0 + 2 * DAY, null)));
				assertTrue(s.seal(JAN));
				List<String> now = new ArrayList<>(ids);
				now.add("late");
				assertEquals("iter " + iter + ": a re-seal costs nothing more", now, tradeIds(s));
			}
		}
	}

	@Test
	public void damagedIndexIsRebuilt() throws Exception
	{
		Filepath root = tempRoot("idx");
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			s.append(trades("i", 50, T0));
			clock.set(T0 + 40 * DAY);
			assertTrue(s.seal(JAN));
		}
		Files.write(path(root).resolve(ACC).resolve(AccountStore.INDEX_FILE), "{\"v\":1,\"months\":{\"2026-01\":".getBytes());
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			assertEquals(50, tradeIds(s).size());
			assertEquals(50, s.itemHistory(100).size() + s.itemHistory(101).size() + s.itemHistory(102).size()
				+ s.itemHistory(103).size() + s.itemHistory(104).size() + s.itemHistory(105).size()
				+ s.itemHistory(106).size());
			assertTrue(s.health().get(StorageHealth.Event.INDEX_REBUILT) > 0);
		}
	}

	@Test
	public void unreadableStateFilesAreKeptAsideAndTheBackupUsed() throws Exception
	{
		Filepath root = tempRoot("state");
		AccountRecord acct = AccountRecord.builder().id(ACC).game("osrs")
			.name(new AccountRecord.NameSince("Someone", T0)).modifiedAt(T0).build();
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			s.state().setAccount(acct);
			s.saveState();
		}
		Path dir = path(root).resolve(ACC);
		Files.write(dir.resolve(AccountStore.STATE_FILE), "{\"v\":1,\"acc".getBytes());
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertEquals("Someone", s.state().account().currentName());
			assertEquals(1, s.health().get(StorageHealth.Event.STATE_UNREADABLE));
		}
		// both unreadable: a fresh state, but the originals are kept before anything overwrites them
		Files.write(dir.resolve(AccountStore.STATE_BACKUP), "garbage".getBytes());
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			assertNull(s.state().account());
			s.saveState();
		}
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			// opening again doesn't pile up copies
		}
		List<String> kept = files(root.joinSegment(ACC)).stream().map(p -> p.getFileName().toString())
			.filter(n -> n.contains(".unreadable-")).sorted().collect(Collectors.toList());
		assertEquals(kept.toString(), 2, kept.size());
		assertTrue(kept.get(0).startsWith(AccountStore.STATE_FILE + ".bak") || kept.get(0).startsWith(
			AccountStore.STATE_BACKUP));
	}
}
