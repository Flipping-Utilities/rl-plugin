package com.flippingutilities.v2.storage;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.v2.model.TradeRecord;
import java.io.File;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.runelite.client.util.Filepath;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/**
 * Appends racing seals: in one JVM (threads and two store instances) and across processes (two client JVMs appending
 * while the lease holder seals the same month and follows the journal). No append may be lost or duplicated, every
 * writer's lines stay in its order, and the follower sees every line once per position.
 */
@Category(SlowTests.class)
public class ConcurrencyTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private static final YearMonth JAN = YearMonth.of(2026, 1);
	private static final long AT = T0 + 3 * DAY;

	private final AtomicLong clock = new AtomicLong(T0 + 40 * DAY);

	private static Map<String, Long> positionsById(AccountStore s) throws Exception
	{
		Map<String, Long> out = new HashMap<>();
		s.loadAll(e ->
		{
			if (e.getRecord() instanceof TradeRecord)
			{
				assertNull("duplicate " + ((TradeRecord) e.getRecord()).getId(),
					out.put(((TradeRecord) e.getRecord()).getId(), e.getPosition()));
			}
		});
		return out;
	}

	private static void assertComplete(Map<String, Long> pos, List<String> writers, int count)
	{
		assertEquals(writers.size() * count, pos.size());
		for (String w : writers)
		{
			long prev = -1;
			for (int n = 0; n < count; n++)
			{
				Long p = pos.get(w + "-" + n);
				assertNotNull("lost " + w + "-" + n, p);
				assertTrue("order of " + w, p > prev);
				prev = p;
			}
		}
	}

	@Test
	public void threadsAndASecondInstanceAppendWhileSealing() throws Exception
	{
		Filepath root = tempRoot("conc");
		int count = 1500;
		List<String> writers = new ArrayList<>();
		try (AccountStore holder = AccountStore.open(root, ACC, options(clock));
			AccountStore other = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(holder.tryAcquireLease());
			AtomicBoolean done = new AtomicBoolean();
			AtomicReference<Throwable> failure = new AtomicReference<>();
			List<Thread> threads = new ArrayList<>();
			for (int k = 0; k < 4; k++)
			{
				String w = "w" + k;
				writers.add(w);
				AccountStore target = k % 2 == 0 ? holder : other;
				threads.add(new Thread(() ->
				{
					try
					{
						for (int n = 0; n < count; n++)
						{
							target.appendBatch(Collections.singletonList(new AccountStore.Append(trade(w + "-" + n,
								100 + n % 13, true, 1, 10, AT), AT, null)));
						}
					}
					catch (Throwable t)
					{
						failure.compareAndSet(null, t);
					}
				}));
			}
			Thread sealer = new Thread(() ->
			{
				try
				{
					while (!done.get())
					{
						holder.seal(JAN);
						Thread.sleep(2);
					}
				}
				catch (Throwable t)
				{
					failure.compareAndSet(null, t);
				}
			});
			threads.forEach(Thread::start);
			sealer.start();
			for (Thread t : threads)
			{
				t.join();
			}
			done.set(true);
			sealer.join();
			if (failure.get() != null)
			{
				throw new AssertionError(failure.get());
			}
			holder.seal(JAN);
			assertComplete(positionsById(holder), writers, count);
			assertEquals(0, holder.health().corruptionEvents());
		}
		try (AccountStore fresh = AccountStore.open(root, ACC, options(clock)))
		{
			assertComplete(positionsById(fresh), writers, count);
		}
	}

	@Test
	public void twoClientProcessesAppendWhileTheLeaseHolderSealsAndFollows() throws Exception
	{
		Filepath root = tempRoot("procs");
		Path accounts = path(root);
		int count = 2500;
		List<String> writers = new ArrayList<>();
		String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
		String cp = System.getProperty("java.class.path");
		try (AccountStore holder = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(holder.tryAcquireLease());
			// the month exists and is already sealed once when the clients start
			holder.appendBatch(Collections.singletonList(new AccountStore.Append(trade("seed", 100, true, 1, 10, AT),
				AT, null)));
			assertTrue(holder.seal(JAN));
			Map<Long, String> followed = new TreeMap<>();
			holder.loadRecent(3);
			List<Process> procs = new ArrayList<>();
			for (int k = 0; k < 2; k++)
			{
				String w = "p" + k;
				writers.add(w);
				procs.add(new ProcessBuilder(java, "-cp", cp, ConcurrentAppender.class.getName(), accounts.toString(),
					ACC, w, Integer.toString(count), Long.toString(AT)).redirectErrorStream(true)
					.redirectOutput(accounts.resolve(w + ".log").toFile()).start());
			}
			int seals = 0;
			while (procs.stream().anyMatch(Process::isAlive))
			{
				if (holder.seal(JAN))
				{
					seals++;
				}
				follow(holder, followed);
				Thread.sleep(5);
			}
			for (Process p : procs)
			{
				assertTrue(p.waitFor(60, TimeUnit.SECONDS));
				assertEquals("child failed, see " + accounts, 0, p.exitValue());
			}
			follow(holder, followed);
			holder.seal(JAN);
			follow(holder, followed);
			Map<String, Long> pos = positionsById(holder);
			pos.remove("seed");
			assertComplete(pos, writers, count);
			assertTrue("seals raced the appends", seals > 0);
			assertEquals(0, holder.health().corruptionEvents());
			// the follower saw every line, at the position it ends up at
			Map<String, Long> seen = new HashMap<>();
			for (Map.Entry<Long, String> e : followed.entrySet())
			{
				Long before = seen.put(e.getValue(), e.getKey());
				assertTrue("one position per line: " + e.getValue(), before == null || before.equals(e.getKey()));
			}
			for (Map.Entry<String, Long> e : pos.entrySet())
			{
				assertEquals("followed " + e.getKey(), e.getValue(), seen.get(e.getKey()));
			}
			System.out.println("cross-process: " + 2 * count + " appends from 2 JVMs, " + seals + " seals raced, "
				+ followed.size() + " lines followed, 0 lost");
		}
	}

	/**
	 * The race behind the flaky test above, step by step: another instance appends to a month the holder sealed again
	 * since that instance last read index.json. It used to measure the merged prefix against its stale index (its
	 * line landed at a position another line already had, or past lines the holder never followed).
	 */
	@Test
	public void anAppendAfterASealTheAppenderDidntSeeKeepsEveryPosition() throws Exception
	{
		Filepath root = tempRoot("reseal");
		try (AccountStore holder = AccountStore.open(root, ACC, options(clock));
			AccountStore other = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(holder.tryAcquireLease());
			holder.appendBatch(Collections.singletonList(new AccountStore.Append(trade("seed", 100, true, 1, 10, AT), AT, null)));
			assertTrue(holder.seal(JAN));
			Map<Long, String> followed = new TreeMap<>();
			holder.loadRecent(3);
			follow(holder, followed);
			Map<String, Long> returned = new HashMap<>();
			for (int i = 0; i < 4; i++)
			{
				returned.put("x" + i, other.appendBatch(Collections.singletonList(new AccountStore.Append(
					trade("x" + i, 100, true, 1, 10, AT + i), AT + i, null))).get(0).getPosition());
				if (i % 2 == 0)
				{
					follow(holder, followed);
				}
				assertTrue(holder.seal(JAN));
			}
			follow(holder, followed);
			Map<String, Long> pos = positionsById(holder);
			assertEquals(5, pos.size());
			assertEquals("every position distinct", 5, new java.util.HashSet<>(pos.values()).size());
			for (int i = 0; i < 4; i++)
			{
				String id = "x" + i;
				assertEquals("the appender got " + id + "'s real position", pos.get(id), returned.get(id));
				assertEquals("followed " + id + " at its final position", pos.get(id),
					followed.entrySet().stream().filter(e -> e.getValue().equals(id)).map(Map.Entry::getKey)
						.findFirst().orElse(null));
			}
			assertEquals(4, followed.size());
			assertEquals(0, holder.health().corruptionEvents());
			assertEquals(0, other.health().corruptionEvents());
		}
	}

	/** A writer that sealed a month it had followed doesn't read its own lines again once it lets go. */
	@Test
	public void aWriterThatSealedAMonthDoesntFollowItsOwnLinesAfterLettingGo() throws Exception
	{
		Filepath root = tempRoot("own-seal");
		try (AccountStore writer = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(writer.tryAcquireLease());
			writer.appendBatch(Collections.singletonList(new AccountStore.Append(trade("seed", 100, true, 1, 10, AT), AT, null)));
			writer.poll(); // where following starts
			for (int i = 0; i < 3; i++)
			{
				writer.appendBatch(Collections.singletonList(new AccountStore.Append(trade("w" + i, 100, true, 1, 10, AT + i),
					AT + i, null)));
			}
			assertTrue(writer.seal(JAN));
			writer.skipToEnd();
			assertEquals("nothing new", Collections.emptyList(), writer.poll());
		}
	}

	private static void follow(AccountStore s, Map<Long, String> followed) throws Exception
	{
		for (JournalEntry e : s.poll())
		{
			if (e.getRecord() instanceof TradeRecord)
			{
				String id = ((TradeRecord) e.getRecord()).getId();
				String prev = followed.put(e.getPosition(), id);
				assertTrue("position reused for another line", prev == null || prev.equals(id));
			}
		}
	}

}
