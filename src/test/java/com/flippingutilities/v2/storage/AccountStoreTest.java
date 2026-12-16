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
			List<StoredRecord> all = s.loadRecent(2);
			assertEquals(10, all.size());
			assertEquals(YearMonth.of(2026, 1), all.get(0).getMonth());
			assertEquals(YearMonth.of(2026, 2), all.get(9).getMonth());
			String first = new String(Files.readAllBytes(path(s.directory()).resolve("journal-2026-01.jsonl")),
				StandardCharsets.UTF_8).split("\n")[0];
			assertTrue(first, first.startsWith("{\"k\":\"h\",\"v\":1"));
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

			List<StoredRecord> h = s.itemHistory(100);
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
			assertEquals(1, s.health().get(StorageHealth.Event.MALFORMED_LINE));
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
			assertTrue(raw.contains("{\"k\":\"zz\",\"future\":1}"));
			assertTrue(raw.contains("not json at all"));
			List<StoredRecord> recs = s.loadMonth(YearMonth.of(2026, 1));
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
			List<StoredRecord> got = b.poll();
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

	@Test
	public void supersededTradeVersionsAreCompactedButUserEditsStay()
	{
		String v1 = "{\"k\":\"t\",\"i\":\"a\",\"it\":1,\"b\":true,\"q\":5,\"f\":1,\"sp\":1,\"st\":\"ACTIVE\",\"c\":1,\"u\":1}";
		String v2 = "{\"k\":\"t\",\"i\":\"a\",\"it\":1,\"b\":true,\"q\":5,\"f\":2,\"sp\":2,\"st\":\"ACTIVE\",\"c\":1,\"u\":2}";
		String note = "{\"k\":\"t\",\"i\":\"a\",\"it\":1,\"b\":true,\"q\":5,\"f\":2,\"sp\":2,\"st\":\"ACTIVE\",\"c\":1,\"u\":2,\"n\":\"x\"}";
		String v3 = "{\"k\":\"t\",\"i\":\"a\",\"it\":1,\"b\":true,\"q\":5,\"f\":5,\"sp\":5,\"st\":\"COMPLETE\",\"c\":1,\"u\":3,\"n\":\"x\"}";
		List<String> out = AccountStore.compact(Arrays.asList(v1, v2, v2, note, v3, "garbage", "garbage"));
		assertEquals(Arrays.asList(v2, v3, "garbage"), out);
	}
}
