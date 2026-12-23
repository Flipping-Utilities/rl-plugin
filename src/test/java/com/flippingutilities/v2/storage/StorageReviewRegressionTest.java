package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import org.junit.Assume;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/**
 * Regression tests for the storage findings of the v2.0 data-safety review: M6 (a failed re-seal followed by another
 * seal lost late lines), M7 (the plain-month item index went stale after seal and re-create), M8 (a fill flush that
 * reached the journal but threw was retried with the same seq), B4 (a new order under a reused 1.x id merged into the
 * old trade) and M9 (an offline fill range starting before its order existed).
 */
public class StorageReviewRegressionTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private static final YearMonth JAN = YearMonth.of(2026, 1);
	private static final long MIN = 60_000;
	private final AtomicLong clock = new AtomicLong(T0);

	private static List<String> ids(List<JournalEntry> es)
	{
		List<String> out = new ArrayList<>();
		for (JournalEntry e : es)
		{
			if (e.getRecord() instanceof TradeRecord)
			{
				out.add(((TradeRecord) e.getRecord()).getId());
			}
		}
		return out;
	}

	private AccountStore open(Filepath root) throws IOException
	{
		AccountStore s = AccountStore.open(root, ACC, options(clock));
		assertTrue(s.tryAcquireLease());
		return s;
	}

	/** M6: the re-seal's replace fails (the sealed file is held open); a second seal must not drop the late line. */
	@Test
	public void lateLinesSurviveAFailedResealAndAnotherSeal() throws Exception
	{
		Filepath root = tempRoot("m6");
		boolean replaceFailed = false;
		try (AccountStore s = open(root))
		{
			s.append(Collections.singletonList(trade("a1", 100, true, 1, 100, T0)));
			clock.set(T0 + 40 * DAY);
			assertTrue(s.seal(JAN));
			s.appendBatch(Collections.singletonList(new AccountStore.Append(trade("late", 100, true, 1, 100, T0 + DAY),
				T0 + DAY, null)));
			Path month = path(s.directory().joinSegment(Months.sealedName(JAN)));
			try (RandomAccessFile held = new RandomAccessFile(month.toFile(), "r"))
			{
				try
				{
					s.seal(JAN);
				}
				catch (IOException expected)
				{
					replaceFailed = true; // Windows: an open file can't be replaced
				}
			}
			assertTrue("late line readable after the failed seal", ids(s.loadMonth(JAN)).contains("late"));
			s.seal(JAN);
			assertTrue(ids(s.loadMonth(JAN)).contains("late"));
		}
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue("late line kept after reopening", ids(s.loadMonth(JAN)).contains("late"));
		}
		Assume.assumeTrue("the replace only fails where open files can't be replaced (Windows)", replaceFailed);
	}

	/** M7: the item index of a plain month is dropped when the file is sealed away and a new one appears. */
	@Test
	public void plainItemIndexFollowsSealAndRecreate() throws Exception
	{
		try (AccountStore s = open(tempRoot("m7")))
		{
			List<LedgerRecord> first = new ArrayList<>();
			for (int i = 0; i < 50; i++)
			{
				first.add(trade("a" + i, 100, true, 1, 100, T0 + i));
			}
			s.append(first);
			assertEquals(50, s.itemHistory(100).size());
			clock.set(T0 + 40 * DAY);
			assertTrue(s.seal(JAN));
			List<AccountStore.Append> late = new ArrayList<>();
			for (int i = 0; i < 120; i++)
			{
				late.add(new AccountStore.Append(trade("late" + i, i % 2 == 0 ? 100 : 200, true, 1, 100, T0 + DAY + i),
					T0 + DAY + i, null));
			}
			s.appendBatch(late);
			assertEquals(110, s.itemHistory(100).size());
			assertEquals(0, s.health().get(StorageHealth.Event.MALFORMED_LINE));
		}
	}

	/** M8: a flush whose lines reached the journal before it threw is re-read, so the retry continues the seqs. */
	@Test
	public void fillRetryAfterAFailedAppendContinuesTheSeq() throws Exception
	{
		try (AccountStore s = open(tempRoot("m8")))
		{
			AtomicInteger failures = new AtomicInteger(1);
			s.setAppender(records ->
			{
				List<AccountStore.Append> b = new ArrayList<>();
				for (LedgerRecord r : records)
				{
					b.add(new AccountStore.Append(r, clock.get(), null));
				}
				List<JournalEntry> out = s.appendBatch(b);
				if (failures.getAndDecrement() > 0)
				{
					throw new IOException("failed after the lines reached the journal");
				}
				return out;
			});
			FillCoalescer c = new FillCoalescer(s);
			TradeRecord t = TradeRecord.builder().id("t1").itemId(100).buy(true).slot(1).offerPrice(10L).totalQty(100)
				.filledQty(40).spent(400).state(TradeState.ACTIVE).createdAt(T0).updatedAt(T0).source("plugin").build();
			c.observe(t, T0, T0, Quality.LIVE);
			try
			{
				c.flushAll();
				fail("the appender throws once");
			}
			catch (IOException expected)
			{
				// the trade stays buffered
			}
			clock.set(T0 + 1000);
			c.observe(t.toBuilder().filledQty(100).spent(1000).state(TradeState.COMPLETE).updatedAt(T0 + 1000).build(),
				T0 + 1000, T0 + 1000, Quality.LIVE);
			List<String> fills = new ArrayList<>();
			s.loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord)
				{
					FillRecord f = (FillRecord) e.getRecord();
					fills.add("s=" + f.getSeq() + " q=" + f.getQty());
				}
			});
			assertEquals("[s=0 q=40, s=1 q=60]", fills.toString());
		}
	}

	private static TradeRecord order(String id, long filled, TradeState state, long createdAt, long at)
	{
		return TradeRecord.builder().id(id).itemId(100).buy(true).slot(3).offerPrice(10L).totalQty(100)
			.filledQty(filled).spent(filled * 10).state(state).createdAt(createdAt).updatedAt(at).source("plugin").build();
	}

	private static long filledUnder(AccountStore s, String id) throws IOException
	{
		long[] n = {0};
		s.loadAll(e ->
		{
			if (e.getRecord() instanceof FillRecord)
			{
				FillRecord f = (FillRecord) e.getRecord();
				if (f.getTradeId().equals(id) || f.getTradeId().startsWith(id + FillCoalescer.ALIAS_SEPARATOR))
				{
					n[0] += f.getQty();
				}
			}
		});
		return n[0];
	}

	/** B4: a finished order's id reused by 1.x for a new order of the same item and slot starts a new trade. */
	@Test
	public void aReusedIdForANewOrderIsRecordedAsANewTrade() throws Exception
	{
		Filepath root = tempRoot("b4");
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(order("old-z", 40, TradeState.ACTIVE, T0, T0), T0, T0, Quality.LIVE);
			c.observe(order("old-z", 100, TradeState.COMPLETE, T0, T0 + MIN), T0 + MIN, T0 + MIN, Quality.LIVE);
			assertEquals(100, filledUnder(s, "old-z"));
		}
		long later = T0 + 3 * DAY;
		clock.set(later);
		try (AccountStore s = open(root))
		{
			// a restart: 1.x's history still shows old-z incomplete in slot 3 and gives the new buy its id
			FillCoalescer c = new FillCoalescer(s);
			c.observe(order("old-z", 30, TradeState.ACTIVE, later - 1000, later), later, later, Quality.LIVE);
			c.observe(order("old-z", 100, TradeState.COMPLETE, later - 1000, later + MIN), later + MIN, later + MIN, Quality.LIVE);
			assertEquals("both orders' 100 units are recorded", 200, filledUnder(s, "old-z"));
			long old = 0;
			for (JournalEntry e : s.itemHistory(100))
			{
				if (e.getRecord() instanceof FillRecord && ((FillRecord) e.getRecord()).getTradeId().equals("old-z"))
				{
					old += ((FillRecord) e.getRecord()).getQty();
				}
			}
			assertEquals("the old trade is unchanged", 100, old);
		}
	}

	/** B4's counterpart: a glitched snapshot of the same order (same creation time) never forks it. */
	@Test
	public void aSnapshotGoingBackwardsIsStillTheSameOrder() throws Exception
	{
		try (AccountStore s = open(tempRoot("b4-same")))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(order("a", 50, TradeState.ACTIVE, T0, T0), T0, T0, Quality.LIVE);
			c.observe(order("a", 30, TradeState.CANCELLED, T0, T0 + MIN), T0 + MIN, T0 + MIN, Quality.LIVE);
			assertEquals(50, filledUnder(s, "a"));
			assertEquals(Collections.emptyList(), c.activeTrades());
		}
	}

	/**
	 * WP1: 1.x reads its frozen file at each start, so slot 3's last offer there is old-z at 10/100 although 2.0 has
	 * finished it since. 1.x gives the next order in that slot old-z's id and start time: its snapshots (later than the
	 * finish) are a new order, not earlier snapshots of old-z.
	 */
	@Test
	public void aNewOrderUnderAStaleIdAndStartTimeIsRecorded() throws Exception
	{
		Filepath root = tempRoot("wp1-stale");
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(order("old-z", 10, TradeState.ACTIVE, T0, T0), T0, T0, Quality.LIVE);
			c.observe(order("old-z", 100, TradeState.COMPLETE, T0, T0 + MIN), T0 + MIN, T0 + MIN, Quality.LIVE);
		}
		long later = T0 + 2 * DAY;
		clock.set(later);
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(order("old-z", 30, TradeState.ACTIVE, T0, later), later, later, Quality.LIVE);
			c.observe(order("old-z", 60, TradeState.CANCELLED, T0, later + MIN), later + MIN, later + MIN, Quality.LIVE);
			assertEquals("the old order's 100 and the new order's 60", 160, filledUnder(s, "old-z"));
		}
	}

	/** The rule's own case: an earlier snapshot of a finished order, seen again later (a re-fold), adds nothing. */
	@Test
	public void anEarlierSnapshotOfAFinishedOrderAddsNothing() throws Exception
	{
		try (AccountStore s = open(tempRoot("wp1-refold")))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(order("r", 100, TradeState.COMPLETE, T0, T0 + MIN), T0 + MIN, T0 + MIN, Quality.LIVE);
			c.observe(order("r", 40, TradeState.ACTIVE, T0, T0 + 1000), T0 + 2 * MIN, T0 + 1000, Quality.LIVE);
			assertEquals(100, filledUnder(s, "r"));
			assertEquals(Collections.emptyList(), c.activeTrades());
		}
	}

	/** M9: an offline fill range never starts before the order was placed (a stale last logout used to). */
	@Test
	public void offlineFillsStartNoEarlierThanTheOrder() throws Exception
	{
		try (AccountStore s = open(tempRoot("m9")))
		{
			FillCoalescer c = new FillCoalescer(s);
			long created = T0 + 2 * DAY;
			c.observe(order("b1", 10, TradeState.ACTIVE, created, created), created, created, Quality.LIVE);
			// the next start, after an exit without logout: the range would start at the last logout, two days earlier
			c.observe(order("b1", 100, TradeState.COMPLETE, created, created + DAY), T0, created + DAY, Quality.OFFLINE);
			for (JournalEntry e : s.itemHistory(100))
			{
				if (e.getRecord() instanceof FillRecord)
				{
					assertTrue("fill starts at or after the order", ((FillRecord) e.getRecord()).getAtMin() >= created);
				}
			}
		}
	}
}
