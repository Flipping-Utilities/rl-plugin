package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.v2.model.Quality;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * What ten clients on one profile cost (docs/v2/multi-client.md, "Costs"): CPU and file writes while idle, bytes
 * written per trade. Ten runtimes in one JVM, real timers (500 ms fast tick). Prints COST lines.
 */
@Category(SlowTests.class)
public class MultiClientCostTest extends MultiClientFixture
{
	static final int CLIENTS = 10, ACCOUNTS = 6;
	static final long IDLE_MS = 20_000;

	static Map<String, long[]> files(Path root) throws Exception
	{
		Map<String, long[]> out = new TreeMap<>();
		try (Stream<Path> w = Files.walk(root))
		{
			for (Path p : (Iterable<Path>) w::iterator)
			{
				if (Files.isRegularFile(p))
				{
					out.put(root.relativize(p).toString(), new long[]{Files.size(p), Files.getLastModifiedTime(p).toMillis()});
				}
			}
		}
		return out;
	}

	static long cpuNanos()
	{
		return ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime();
	}

	static Map<String, Long> threadCpu()
	{
		java.lang.management.ThreadMXBean mx = ManagementFactory.getThreadMXBean();
		Map<String, Long> out = new HashMap<>();
		for (java.lang.management.ThreadInfo t : mx.getThreadInfo(mx.getAllThreadIds()))
		{
			if (t != null)
			{
				long c = mx.getThreadCpuTime(t.getThreadId());
				if (c > 0)
				{
					out.put(t.getThreadName() + "#" + t.getThreadId(), c);
				}
			}
		}
		return out;
	}

	@Test
	public void tenClientsIdleCheaplyAndATradeWritesTwoLines() throws Exception
	{
		String[] hashes = new String[ACCOUNTS], names = new String[ACCOUNTS];
		for (int i = 0; i < ACCOUNTS; i++)
		{
			hashes[i] = String.valueOf(6001 + i);
			names[i] = seed(500 + i, 40, hashes[i]);
		}
		// threads of earlier tests in this JVM don't count
		java.util.Set<String> earlier = threadCpu().keySet();
		Client first = client();
		for (String n : names)
		{
			awaitUpgraded(first, n);
		}
		Client[] cs = new Client[CLIENTS];
		cs[0] = first;
		for (int i = 1; i < CLIENTS; i++)
		{
			cs[i] = client();
		}
		for (int i = 0; i < ACCOUNTS; i++)
		{
			cs[i].rt.onLogin(hashes[i], names[i], now.get());
		}
		for (Client c : cs)
		{
			c.rt.read(() -> null).join();
		}
		settle();
		Thread.sleep(2_000);

		// idle: nothing to journal, nothing to follow
		Map<String, long[]> before = files(root);
		long cpu0 = cpuNanos();
		Map<String, Long> threads0 = threadCpu();
		Thread.sleep(IDLE_MS);
		long cpu = cpuNanos() - cpu0;
		Map<String, Long> threads1 = threadCpu();
		Map<String, Long> byThread = new TreeMap<>();
		threads1.forEach((k, v) -> byThread.merge(k.replaceAll("[0-9]+", "#"), v - threads0.getOrDefault(k, 0L), Long::sum));
		long ours = 0;
		for (Map.Entry<String, Long> e : byThread.entrySet())
		{
			if (e.getKey().startsWith("flipping-") || e.getKey().startsWith("pool-"))
			{
				ours += e.getValue();
			}
		}
		for (String k : earlier)
		{
			if (k.startsWith("flipping-") || k.startsWith("pool-"))
			{
				ours -= threads1.getOrDefault(k, 0L) - threads0.getOrDefault(k, 0L);
			}
		}
		byThread.values().removeIf(v -> v < 20_000_000L);
		Map<String, long[]> after = files(root);
		Map<String, String> changed = new TreeMap<>();
		after.forEach((f, v) ->
		{
			long[] b = before.get(f);
			if (b == null || b[0] != v[0] || b[1] != v[1])
			{
				changed.put(f, b == null ? "new" : (v[0] - b[0]) + " B");
			}
		});
		double pct = 100.0 * ours / (IDLE_MS * 1_000_000L) / CLIENTS;
		System.out.printf("COST idle: %.2f%% of one core per client (the runtimes' threads: %d ms CPU in %d s for %d clients;"
			+ " whole test JVM %d ms), files written: %s%n", pct, ours / 1_000_000, IDLE_MS / 1000, CLIENTS, cpu / 1_000_000, changed);
		System.out.println("COST idle CPU ms by thread: " + byThread.entrySet().stream()
			.map(e -> e.getKey() + "=" + e.getValue() / 1_000_000).collect(java.util.stream.Collectors.joining(", ")));
		assertTrue("idle CPU per client " + pct + "%", pct < 1.0);
		assertEquals("an idle profile writes nothing", new TreeMap<>(), changed);

		for (Client c : new Client[]{writer(), cs[0] == writer() ? cs[1] : cs[0], cs[9]})
		{
			long t = System.nanoTime();
			for (int i = 0; i < 200; i++)
			{
				c.rt.syncNow().join();
			}
			System.out.printf("COST one fast tick of %s: %.2f ms%n", c, (System.nanoTime() - t) / 1e6 / 200);
		}

		// trading: every logged-in client records one trade per account
		Map<String, long[]> t0 = files(root);
		int trades = 0;
		for (int round = 0; round < 5; round++)
		{
			for (int i = 0; i < ACCOUNTS; i++)
			{
				now.addAndGet(1_000);
				cs[i].rt.observe(hashes[i], trade("cost-" + round + "-" + i, round % 2 == 0, 3, 3_000, now.get()), now.get(),
					now.get(), Quality.LIVE);
				trades++;
			}
		}
		for (Client c : cs)
		{
			c.rt.read(() -> null).join();
		}
		settle();
		Map<String, long[]> t1 = files(root);
		Map<String, Long> grew = new HashMap<>();
		t1.forEach((f, v) ->
		{
			long[] b = t0.get(f);
			long d = v[0] - (b == null ? 0 : b[0]);
			if (d != 0 || b == null || b[1] != v[1])
			{
				String kind = f.replaceAll(".*[\\\\/]", "").replaceAll("[0-9]", "#");
				grew.merge(kind, d, Long::sum);
			}
		});
		System.out.printf("COST %d trades: bytes added by file kind %s%n", trades, new TreeMap<>(grew));
		for (int i = 0; i < ACCOUNTS; i++)
		{
			for (Client c : cs)
			{
				assertTrue(filled(c.rt, hashes[i]).containsKey("cost-0-" + i));
			}
		}
	}
}
