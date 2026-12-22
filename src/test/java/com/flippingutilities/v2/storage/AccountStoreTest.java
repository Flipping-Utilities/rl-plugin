package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.UnknownRecord;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

public class AccountStoreTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	@Test
	public void appendsLoadInOrderWithAHeaderPerMonth() throws Exception
	{
		Filepath root = tempRoot("order");
		AtomicLong clock = new AtomicLong(T0);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			s.append(flipOf("a", 4151, T0));
			clock.addAndGet(40 * DAY);
			s.append(flipOf("b", 561, clock.get()));
			List<JournalEntry> all = s.loadRecent(2);
			assertEquals(10, all.size());
			assertEquals(YearMonth.of(2026, 1), all.get(0).getMonth());
			assertEquals(YearMonth.of(2026, 2), all.get(9).getMonth());
			String first = new String(Files.readAllBytes(path(s.directory()).resolve("journal-2026-01.jsonl")),
				StandardCharsets.UTF_8).split("\n")[0];
			assertTrue(first, first.startsWith("{\"k\":\"h\",\"v\":" + com.flippingutilities.v2.model.Schema.VERSION));
		}
	}

	/**
	 * A scan from an offset starts at that line (sliced readers resume at one every few ms; reading the month from its
	 * start each time never got past a large month's prefix) and returns exactly the lines from there: from every line
	 * start, from inside a line, from the month's end and past it.
	 */
	@Test
	public void aScanFromAnOffsetReturnsTheLinesFromThere() throws Exception
	{
		Filepath root = tempRoot("scanFrom");
		AtomicLong clock = new AtomicLong(T0);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			for (int i = 0; i < 60; i++)
			{
				s.append(flipOf("s" + i + "-", 100 + (i % 7), T0 + i * 1000L));
			}
			YearMonth m = YearMonth.of(2026, 1);
			List<Long> all = new ArrayList<>();
			s.scanMonthFrom(m, 0, e -> all.add(JournalLines.offsetOf(e.getPosition())));
			assertTrue(all.size() > 200);
			long end = s.monthEnd(m);
			List<Long> wanted = new ArrayList<>();
			for (int i = 0; i < all.size(); i += 7)
			{
				wanted.add(all.get(i));
				wanted.add(all.get(i) + 3);
			}
			wanted.addAll(Arrays.asList(end, end + 10));
			for (long from : wanted)
			{
				List<Long> got = new ArrayList<>();
				s.scanMonthFrom(m, from, e -> got.add(JournalLines.offsetOf(e.getPosition())));
				List<Long> expected = new ArrayList<>();
				for (long o : all)
				{
					if (o >= from)
					{
						expected.add(o);
					}
				}
				assertEquals("from " + from, expected, got);
			}
		}
	}

	@Test
	public void invalidRecordsAreRejectedBeforeAnythingIsWritten() throws Exception
	{
		Filepath root = tempRoot("invalid");
		AtomicLong clock = new AtomicLong(T0);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			List<LedgerRecord> batch = new ArrayList<>(flipOf("a", 4151, T0));
			batch.add(fill("bad", 0, 4151, true, -1, 5, T0));
			try
			{
				s.append(batch);
				fail();
			}
			catch (IllegalArgumentException expected)
			{
				// nothing written
			}
			assertTrue(s.months().isEmpty());
		}
	}

	/** A fresh PC's pull leaves years of plain months: a budgeted seal seals a month at least, the rest next time. */
	@Test
	public void aBudgetedSealLeavesTheRestForLater() throws Exception
	{
		Filepath root = tempRoot("sealBudget");
		AtomicLong clock = new AtomicLong(T0);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			for (int i = 0; i < 3; i++)
			{
				clock.set(T0 + i * 31 * DAY);
				s.append(flipOf("b" + i + "-", 100 + i, clock.get()));
			}
			clock.set(T0 + 200 * DAY);
			assertEquals(3, s.dueForSeal().size());
			assertEquals(1, s.sealDue(0).size());
			assertEquals(2, s.dueForSeal().size());
			assertEquals(2, s.sealDue(Long.MAX_VALUE).size());
			assertTrue(s.dueForSeal().isEmpty());
		}
	}

	@Test
	public void sealedMonthsAreGzipAndServeOneItemThroughTheIndex() throws Exception
	{
		Filepath root = tempRoot("seal");
		AtomicLong clock = new AtomicLong(T0);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			for (int i = 0; i < 2000; i++)
			{
				s.append(flipOf("t" + i + "-", 100 + (i % 50), T0 + i * 1000L));
			}
			clock.set(T0 + 60 * DAY);
			assertEquals(Collections.singletonList(YearMonth.of(2026, 1)), s.sealDue());
			assertTrue(s.isSealed(YearMonth.of(2026, 1)));
			assertFalse(Files.exists(path(s.directory()).resolve("journal-2026-01.jsonl")));
			MonthIndex idx = s.sealedIndex(YearMonth.of(2026, 1));
			assertTrue("block table", idx.blocks.size() > 3);
			assertEquals(80, idx.item(100).buyQty);
			assertEquals(40, idx.item(100).transactions);
			assertEquals(4000, idx.item(100).profit);

			List<JournalEntry> h = s.itemHistory(100);
			// 40 flips of item 100: 2 trades + 2 fills + 1 transaction each
			assertEquals(200, h.size());
			assertTrue(h.stream().allMatch(r -> itemOf(r.getRecord()) == 100));
			assertEquals(10_000, s.loadMonth(YearMonth.of(2026, 1)).size());
		}
		// a fresh instance reads the persisted index
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertEquals(200, s.itemHistory(100).size());
			assertEquals(0, s.health().corruptionEvents());
		}
	}

	/**
	 * The lease holder keeps the folder listing (perf follow-up): its own new month, its seals and another client's
	 * first line of the current month all show up; the month list of a follower is always fresh.
	 */
	@Test
	public void theCachedMonthListFollowsNewMonthsSealsAndOtherClients() throws Exception
	{
		Filepath root = tempRoot("months-cache");
		AtomicLong clock = new AtomicLong(T0);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			s.append(flipOf("a", 4151, T0));
			assertEquals(Collections.singletonList(YearMonth.of(2026, 1)), s.months());
			clock.set(T0 + 40 * DAY);
			s.append(flipOf("b", 4151, clock.get()));
			assertEquals(Arrays.asList(YearMonth.of(2026, 1), YearMonth.of(2026, 2)), s.months());
			assertFalse(s.isSealed(YearMonth.of(2026, 1)));
			clock.set(T0 + 70 * DAY);
			s.sealDue();
			assertTrue(s.isSealed(YearMonth.of(2026, 1)));
			assertTrue(s.isSealed(YearMonth.of(2026, 2)));
			assertEquals(10, s.itemHistory(4151).size());
			// another client (no lease) appends the first line of March
			try (AccountStore other = AccountStore.open(root, ACC, options(clock)))
			{
				other.append(flipOf("c", 4151, clock.get()));
				assertEquals(3, other.months().size());
			}
			assertEquals(Arrays.asList(YearMonth.of(2026, 1), YearMonth.of(2026, 2), YearMonth.of(2026, 3)), s.months());
			assertEquals(15, s.itemHistory(4151).size());
		}
	}

	/** Partial-month totals skip sealed months that can't hold a transaction of the range nor a void. */
	@Test
	public void monthIndexTellsWhichMonthsMaySettleARange() throws Exception
	{
		Filepath root = tempRoot("settling");
		AtomicLong clock = new AtomicLong(T0);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			s.append(flipOf("a", 4151, T0 + DAY));
			clock.set(T0 + 40 * DAY);
			s.append(flipOf("b", 4151, clock.get()));
			clock.set(T0 + 70 * DAY);
			s.sealDue();
			MonthIndex feb = s.sealedIndex(YearMonth.of(2026, 2));
			assertFalse("February holds no January transaction", feb.maySettleBefore(Months.startMs(YearMonth.of(2026, 2))));
			assertTrue(feb.maySettleBefore(Months.endMs(YearMonth.of(2026, 2))));
			List<JournalEntry> jan = new ArrayList<>();
			s.loadSettling(YearMonth.of(2026, 1), YearMonth.of(2026, 3),
				java.util.Collections.singletonList(new com.flippingutilities.v2.ledger.TimeSpan(0, Months.startMs(YearMonth.of(2026, 2)))),
				jan::add);
			assertEquals("January's transaction (trades and fills aren't decoded)", 1, jan.size());
			assertTrue(jan.get(0).getRecord() instanceof TransactionRecord);
			assertEquals(YearMonth.of(2026, 1), jan.get(0).getMonth());
		}
		// persisted with the index; an index saved without the stats is read as unknown (always read)
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertFalse(s.sealedIndex(YearMonth.of(2026, 2)).maySettleBefore(Months.startMs(YearMonth.of(2026, 2))));
			com.google.gson.JsonObject old = s.sealedIndex(YearMonth.of(2026, 2)).toJson();
			old.remove("settled");
			assertTrue(MonthIndex.fromJson(YearMonth.of(2026, 2), old).maySettleBefore(0));
		}
	}

	private static int itemOf(LedgerRecord r)
	{
		if (r instanceof TradeRecord)
		{
			return ((TradeRecord) r).getItemId();
		}
		if (r instanceof FillRecord)
		{
			return ((FillRecord) r).getItemId();
		}
		if (r instanceof TransactionRecord)
		{
			return 100; // resolved through its fill refs, checked by the count
		}
		return -1;
	}

	@Test
	public void aTornTailIsSavedAsideAndNeverSwallowsTheNextRecord() throws Exception
	{
		Filepath root = tempRoot("torn");
		AtomicLong clock = new AtomicLong(T0);
		Path journal;
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			s.append(flipOf("a", 4151, T0));
			journal = path(s.directory()).resolve("journal-2026-01.jsonl");
		}
		Files.write(journal, "{\"k\":\"t\",\"i\":\"half".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
		// a follower (no lease) appends first: it must not glue its record onto the fragment
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			s.append(flipOf("b", 4151, T0 + 5000));
			assertEquals(10, s.loadMonth(YearMonth.of(2026, 1)).size());
			assertEquals("the append cut the fragment (saved aside)", 1, s.health().get(StorageHealth.Event.TORN_TAIL_REPAIRED));
			assertEquals(0, s.health().get(StorageHealth.Event.MALFORMED_LINE));
		}
		Files.write(journal, "{\"k\":\"t\",\"i\":\"half2".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			assertEquals(1, s.health().get(StorageHealth.Event.TORN_TAIL_REPAIRED));
			assertTrue(Files.list(path(s.directory())).anyMatch(p -> p.getFileName().toString().contains(".torn-")));
			assertEquals(10, s.loadMonth(YearMonth.of(2026, 1)).size());
		}
	}

	@Test
	public void unknownAndMalformedLinesSurviveCompaction() throws Exception
	{
		Filepath root = tempRoot("unknown");
		AtomicLong clock = new AtomicLong(T0);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			s.append(flipOf("a", 4151, T0));
			Path journal = path(s.directory()).resolve("journal-2026-01.jsonl");
			Files.write(journal, ("{\"k\":\"zz\",\"future\":1}\nnot json at all\n").getBytes(StandardCharsets.UTF_8),
				StandardOpenOption.APPEND);
			s.append(flipOf("b", 4151, T0 + 5000));
			clock.set(T0 + 60 * DAY);
			s.sealDue();
			List<String> raw = new ArrayList<>();
			s.scanMonthRaw(YearMonth.of(2026, 1), (r, line) -> raw.add(line));
			assertEquals("every line is kept", 13, raw.size());
			assertTrue(raw.contains("{\"k\":\"zz\",\"future\":1}"));
			assertTrue(raw.contains("not json at all"));
			List<JournalEntry> recs = s.loadMonth(YearMonth.of(2026, 1));
			assertEquals(11, recs.size());
			assertEquals(1, recs.stream().filter(r -> r.getRecord() instanceof UnknownRecord).count());
		}
	}

	@Test
	public void aFollowerTailsAppendsOfAnotherInstance() throws Exception
	{
		Filepath root = tempRoot("follow");
		AtomicLong clock = new AtomicLong(T0);
		try (AccountStore a = AccountStore.open(root, ACC, options(clock));
			AccountStore b = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(a.tryAcquireLease());
			assertFalse("one lease per account", b.tryAcquireLease());
			a.append(flipOf("a", 4151, T0));
			assertEquals(5, b.loadRecent(2).size());
			assertTrue(b.poll().isEmpty());
			a.append(flipOf("b", 4151, T0 + 1000));
			b.append(flipOf("c", 4151, T0 + 2000));
			List<JournalEntry> got = b.poll();
			assertEquals("b sees the records of a, not its own", 5, got.size());
			assertEquals(15, a.loadRecent(2).size());
			assertEquals(0, a.poll().size());
			b.append(flipOf("e", 4151, T0 + 3000));
			assertEquals(5, a.poll().size());
			clock.addAndGet(31 * DAY);
			a.append(flipOf("d", 4151, clock.get()));
			assertEquals("a new month file is followed from its start", 5, b.poll().size());
		}
	}
	/** account.json.bak used to get the new bytes too, so it never held the previous version. */
	@Test
	public void theBackupIsThePreviousStateNotACopyOfTheNewOne() throws Exception
	{
		Filepath root = tempRoot("bak");
		AtomicLong clock = new AtomicLong(T0);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			s.state().section("test").addProperty("n", 1);
			s.saveState();
			Path dir = path(s.directory());
			byte[] first = Files.readAllBytes(dir.resolve(AccountStore.STATE_FILE));
			s.state().section("test").addProperty("n", 2);
			s.saveState();
			assertArrayEquals(first, Files.readAllBytes(dir.resolve(AccountStore.STATE_BACKUP)));
			byte[] second = Files.readAllBytes(dir.resolve(AccountStore.STATE_FILE));
			s.saveState();
			assertArrayEquals("an unchanged save keeps the older backup", first,
				Files.readAllBytes(dir.resolve(AccountStore.STATE_BACKUP)));

			// a damaged account.json: the store reads the backup, and the next save doesn't put the damage in it
			Files.write(dir.resolve(AccountStore.STATE_FILE), "{\"v\":2,\"ac".getBytes(StandardCharsets.UTF_8));
		}
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertEquals(1, s.state().section("test").get("n").getAsInt());
			assertTrue(s.tryAcquireLease());
			s.saveState();
			Path dir = path(s.directory());
			assertEquals(1, AccountState.parse(Files.readAllBytes(dir.resolve(AccountStore.STATE_BACKUP)))
				.section("test").get("n").getAsInt());
		}
	}

	/** Every build wrote v in account.json: one without it is old, and gets this build's stamp before any append. */
	@Test
	public void aStateWithoutAVersionIsOld() throws Exception
	{
		assertEquals(1, AccountState.parse("{\"ac\":\"x\"}".getBytes(StandardCharsets.UTF_8)).version());
		assertEquals(Integer.MAX_VALUE, AccountState.parse("{\"v\":\"next\"}".getBytes(StandardCharsets.UTF_8)).version());
		Filepath root = tempRoot("nov");
		AtomicLong clock = new AtomicLong(T0);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			s.append(flipOf("a", 4151, T0));
		}
		Path state = path(root).resolve(ACC).resolve(AccountStore.STATE_FILE);
		Files.write(state, ("{\"ac\":\"" + ACC + "\",\"cr\":1}").getBytes(StandardCharsets.UTF_8));
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertFalse(s.isReadOnly());
			assertTrue(s.tryAcquireLease());
			assertEquals(com.flippingutilities.v2.model.Schema.VERSION, s.state().version());
			assertTrue(new String(Files.readAllBytes(state), StandardCharsets.UTF_8).contains(
				"\"v\":" + com.flippingutilities.v2.model.Schema.VERSION));
		}
		Files.write(state, ("{\"v\":\"next\",\"ac\":\"" + ACC + "\"}").getBytes(StandardCharsets.UTF_8));
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue("an unknown version is never written over", s.isReadOnly());
		}
	}
	/**
	 * Sealing builds the gzip and the index from the old sealed bytes and the plain bytes in sequence (no concatenated
	 * copy of the month): a re-seal still holds exactly the old stream followed by the late lines.
	 */
	@Test
	public void aReSealKeepsTheOldStreamThenTheLateLinesVerbatim() throws Exception
	{
		Filepath root = tempRoot("reseal");
		AtomicLong clock = new AtomicLong(T0);
		YearMonth jan = YearMonth.of(2026, 1);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			s.append(flipOf("a", 4151, T0));
			clock.set(T0 + 40 * DAY);
			assertTrue(s.seal(jan));
			Path dir = path(s.directory());
			byte[] sealedBefore = gunzip(dir.resolve(Months.sealedName(jan)));
			s.appendBatch(Collections.singletonList(new AccountStore.Append(trade("late", 4151, true, 1, 10, T0 + DAY),
				T0 + DAY, null)));
			byte[] late = Files.readAllBytes(dir.resolve(Months.plainName(jan)));
			assertTrue(s.seal(jan));
			byte[] expected = Arrays.copyOf(sealedBefore, sealedBefore.length + late.length);
			System.arraycopy(late, 0, expected, sealedBefore.length, late.length);
			assertArrayEquals(expected, gunzip(dir.resolve(Months.sealedName(jan))));
			assertEquals(expected.length, s.sealedIndex(jan).bytes);
			assertEquals(6, s.loadMonth(jan).size());
			assertEquals(2, s.itemHistory(4151).stream().filter(e -> e.getRecord() instanceof TradeRecord
				&& ((TradeRecord) e.getRecord()).isBuy()).count());
		}
	}

	private static byte[] gunzip(Path f) throws Exception
	{
		try (java.io.InputStream in = new java.util.zip.GZIPInputStream(Files.newInputStream(f)))
		{
			java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
			byte[] buf = new byte[1 << 16];
			int n;
			while ((n = in.read(buf)) > 0)
			{
				out.write(buf, 0, n);
			}
			return out.toByteArray();
		}
	}
}
