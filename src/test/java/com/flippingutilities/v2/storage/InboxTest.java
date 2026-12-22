package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.TradeRecord;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/** The per-account inbox (docs/v2/multi-client.md): whole batches, ack, rotation, torn tails. */
public class InboxTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	final AtomicLong clock = new AtomicLong(T0);

	static List<AccountStore.Append> batch(String... ids)
	{
		List<AccountStore.Append> out = new ArrayList<>();
		for (String id : ids)
		{
			out.add(new AccountStore.Append(trade(id, 1333, true, 1, 100, T0), T0, null));
		}
		return out;
	}

	static List<String> ids(List<AccountStore.Append> recs)
	{
		return recs.stream().map(a -> ((TradeRecord) a.getRecord()).getId()).collect(Collectors.toList());
	}

	static List<String> ids(Inbox in, Inbox.Pos from) throws Exception
	{
		List<String> out = new ArrayList<>();
		for (Inbox.Batch b : in.read(from, 10_000))
		{
			out.addAll(ids(b.getRecords()));
		}
		return out;
	}

	static List<String> files(Path dir, String prefix) throws Exception
	{
		try (Stream<Path> s = Files.list(dir))
		{
			return s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith(prefix)).sorted()
				.collect(Collectors.toList());
		}
	}

	@Test
	public void batchesReadBackInOrderAndTheAckMarksWhatsJournaled() throws Exception
	{
		Filepath root = tempRoot("inbox-order");
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			assertTrue(s.tryAcquirePlayer());
			Inbox in = new Inbox(s);
			in.append(batch("a", "b"));
			in.append(batch("c"));
			in.append(batch("d", "e"));
			List<Inbox.Batch> bs = in.read(in.readAck(), 10);
			assertEquals(3, bs.size());
			assertEquals(java.util.Arrays.asList("a", "b"), ids(bs.get(0).getRecords()));
			assertEquals(T0, bs.get(0).getRecords().get(0).getArrivedAt());
			assertEquals("at most max batches", 2, in.read(in.readAck(), 2).size());

			in.writeAck(bs.get(1).getEnd());
			assertEquals(java.util.Arrays.asList("d", "e"), ids(in.pending()));
			assertFalse(in.hasMore(bs.get(2).getEnd()));
			assertTrue(in.hasMore(bs.get(1).getEnd()));
		}
	}

	@Test
	public void onlyThePlayerLeaseHolderAppends() throws Exception
	{
		Filepath root = tempRoot("inbox-lease");
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			try
			{
				new Inbox(s).append(batch("a"));
				fail("appended without the player lease");
			}
			catch (IllegalStateException expected)
			{
				// the player lease is separate from the writer's
			}
		}
	}

	@Test
	public void aTornBatchIsInvisibleThenSavedAsideAndCutByTheNextPlayer() throws Exception
	{
		Filepath root = tempRoot("inbox-torn");
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			assertTrue(s.tryAcquirePlayer());
			Inbox in = new Inbox(s);
			in.append(batch("a"));
			Path dir = path(s.directory());
			Path seg = dir.resolve(Inbox.name(0));
			Files.write(seg, "{\"r\":[{\"half".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
			assertEquals("a reader stops before the fragment", Collections.singletonList("a"), ids(in, in.readAck()));

			// the crashed player's successor
			s.releasePlayer();
			assertTrue(s.tryAcquireLease());
			assertTrue(s.tryAcquirePlayer());
			Inbox next = new Inbox(s);
			next.append(batch("b"));
			assertEquals(java.util.Arrays.asList("a", "b"), ids(next, next.readAck()));
			assertEquals(1, files(dir, Inbox.name(0) + AccountStore.TORN_SUFFIX).size());
		}
	}

	@Test
	public void anUnreadableBatchIsSkippedWithoutBlockingTheNextOnes() throws Exception
	{
		Filepath root = tempRoot("inbox-bad");
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			assertTrue(s.tryAcquirePlayer());
			Inbox in = new Inbox(s);
			in.append(batch("a"));
			Files.write(path(s.directory()).resolve(Inbox.name(0)), "not json\n".getBytes(StandardCharsets.UTF_8),
				StandardOpenOption.APPEND);
			in.append(batch("b"));
			List<Inbox.Batch> bs = in.read(in.readAck(), 10);
			assertEquals(3, bs.size());
			assertTrue(bs.get(1).getRecords().isEmpty());
			assertEquals(java.util.Arrays.asList("a", "b"), ids(in, in.readAck()));
		}
	}

	@Test
	public void segmentsRotateOnlyOnceJournaledAndOldOnesGo() throws Exception
	{
		Filepath root = tempRoot("inbox-rotate");
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			assertTrue(s.tryAcquirePlayer());
			Inbox in = new Inbox(s);
			Path dir = path(s.directory());
			int n = 0;
			while (!Files.exists(dir.resolve(Inbox.name(0))) || Files.size(dir.resolve(Inbox.name(0))) < Inbox.ROTATE_BYTES)
			{
				in.append(batch("t" + n++, "t" + n++, "t" + n++, "t" + n++));
			}
			in.append(batch("late"));
			assertEquals("not journaled yet: no rotation", Collections.singletonList(Inbox.name(0)), files(dir, Inbox.PREFIX));

			Inbox.Pos old = in.readAck();
			List<Inbox.Batch> all = in.read(old, 100_000);
			in.writeAck(all.get(all.size() - 1).getEnd());
			in.append(batch("after"));
			assertEquals(Collections.singletonList(Inbox.name(1)), files(dir, Inbox.PREFIX).stream()
				.filter(f -> !f.equals(Inbox.ACK)).collect(Collectors.toList()));
			assertEquals("the reader moves on to the next segment", Collections.singletonList("after"),
				ids(in, in.readAck()));
		}
	}

	@Test
	public void aSegmentNumberTheAckPointsIntoIsNeverReused() throws Exception
	{
		Filepath root = tempRoot("inbox-reuse");
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			assertTrue(s.tryAcquirePlayer());
			Inbox in = new Inbox(s);
			in.append(batch("a"));
			List<Inbox.Batch> bs = in.read(in.readAck(), 10);
			in.writeAck(bs.get(0).getEnd());
			Files.delete(path(s.directory()).resolve(Inbox.name(0)));
			in.forgetWriteSegment();
			in.append(batch("b"));
			assertTrue(Files.exists(path(s.directory()).resolve(Inbox.name(1))));
			assertEquals(Collections.singletonList("b"), ids(in.pending()));
		}
	}

	/** An append that failed part-way (disk full) and is retried in the same lease doesn't join the fragment. */
	@Test
	public void aRetryAfterAPartialWriteInTheSameLeaseIsReadable() throws Exception
	{
		Filepath root = tempRoot("inbox-retry");
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
			assertTrue(s.tryAcquirePlayer());
			Inbox in = new Inbox(s);
			in.append(batch("a"));
			Path dir = path(s.directory());
			Files.write(dir.resolve(Inbox.name(0)), "{\"r\":[{\"half".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
			in.append(batch("b"));
			assertEquals(java.util.Arrays.asList("a", "b"), ids(in, in.readAck()));
			assertEquals(1, files(dir, Inbox.name(0) + AccountStore.TORN_SUFFIX).size());
		}
	}
}
