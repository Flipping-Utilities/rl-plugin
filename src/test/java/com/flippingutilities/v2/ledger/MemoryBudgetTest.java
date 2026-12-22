package com.flippingutilities.v2.ledger;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.Origin;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * Memory budgets (PLAN.md): an account shaped like the largest real one (179k orders, 2,069 items) must retain at
 * most 30 MB after login and replay fully within an 80 MB heap; a median account (~8k orders) at most 5 MB. The
 * history is synthetic (same rank curve as the real file) and written to a disk store, so the heap holds only what
 * the engine keeps. The 80 MB check runs in a child JVM with {@code -Xmx80m}: finishing proves the live set fits.
 */
@Category(SlowTests.class)
public class MemoryBudgetTest
{
	static final long MB = 1024 * 1024;
	static Path dir;
	static Path medianDir;
	static SyntheticHistory.Result big;
	static SyntheticHistory.Result median;
	static final IdSource IDS = IdSource.random();

	@BeforeClass
	public static void write() throws Exception
	{
		dir = Files.createTempDirectory("ledger-mem");
		big = SyntheticHistory.write(new FileTestStore(dir), "big", 2069, 179_429, 42, IDS);
		medianDir = Files.createTempDirectory("ledger-mem-median");
		median = SyntheticHistory.write(new FileTestStore(medianDir), "median", 120, 7_920, 7, IDS);
		System.out.printf("[memory] synthetic big: %,d orders, %,d items, top item %,d orders, journal %,d MB, written in %,d ms "
				+ "(%,d hot commands, %,d component builds)%n", big.orders, big.items, big.topItemOrders,
			new FileTestStore(dir).journalBytes("big") / MB, big.writeMillis, big.hotCommands, big.componentBuilds);
	}

	@AfterClass
	public static void cleanup() throws Exception
	{
		for (Path p : new Path[]{dir, medianDir})
		{
			if (p != null)
			{
				try (Stream<Path> s = Files.walk(p))
				{
					s.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
				}
			}
		}
	}

	static long usedHeap() throws InterruptedException
	{
		for (int i = 0; i < 4; i++)
		{
			System.gc();
			Thread.sleep(30);
		}
		return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
	}

	private static long retainedAfterLogin(Path d, long now) throws Exception
	{
		FileTestStore store = new FileTestStore(d);
		long before = usedHeap();
		LedgerEngine e = new LedgerEngine(store, LedgerEngine.Options.builder().inline(true).clock(() -> now).ids(IDS).build());
		long t0 = System.nanoTime();
		e.open().join();
		long ms = (System.nanoTime() - t0) / 1_000_000;
		long after = usedHeap();
		System.out.printf("[memory] %s: login %,d ms, retained %.1f MB (%,d open lots, %,d hot transactions)%n",
			d.getFileName(), ms, (after - before) / (double) MB, e.hotLedger().openLots().size(), e.snapshot().getRecent().size());
		assertEquals(0, e.stats.componentBuilds);
		assertTrue(e.snapshot().getGeneration() > 0); // keeps e reachable until here
		return after - before;
	}

	@Test
	public void bigAccountRetainsAtMost30MbAfterLogin() throws Exception
	{
		long retained = retainedAfterLogin(dir, big.lastTime + Ledger.DAY_MS);
		assertTrue("retained " + retained / MB + " MB", retained <= 30 * MB);
	}

	@Test
	public void medianAccountRetainsAtMost5MbAfterLogin() throws Exception
	{
		long retained = retainedAfterLogin(medianDir, median.lastTime + Ledger.DAY_MS);
		assertTrue("retained " + retained / MB + " MB", retained <= 5 * MB);
	}

	@Test
	public void bigAccountFullReplayFitsIn80MbHeap() throws Exception
	{
		String line = probe("rebuild", dir, big.lastTime + Ledger.DAY_MS, "-Xmx80m");
		assertTrue(line, line.contains("repairs=0"));
		System.out.println("[memory] full replay in an 80 MB heap: " + line);
	}

	@Test
	public void bigAccountLoginFitsIn40MbHeap() throws Exception
	{
		String line = probe("login", dir, big.lastTime + Ledger.DAY_MS, "-Xmx40m");
		System.out.println("[memory] login in a 40 MB heap: " + line);
	}

	/** Preview latency of a decision on the largest item (every one of its orders is replayed). */
	@Test
	public void previewLatencyOnTheLargestItem() throws Exception
	{
		FileTestStore store = new FileTestStore(dir);
		long now = big.lastTime + Ledger.DAY_MS;
		LedgerEngine e = new LedgerEngine(store, LedgerEngine.Options.builder().inline(true).clock(() -> now).ids(IDS).build());
		e.open().join();
		DecisionRecord d = DecisionRecord.builder().id("del-first").type(DecisionType.EDIT).op(DecisionOp.DELETE_TRADE)
			.account("big").tradeId(big.topItemFirstBuy).madeAt(now).origin(Origin.USER).build();
		List<Long> total = new ArrayList<>();
		Preview p = null;
		for (int i = 0; i < 7; i++)
		{
			p = e.preview("big", d, big.topItem).join();
			total.add(p.totalMicros());
		}
		long[] t = total.stream().mapToLong(Long::longValue).sorted().toArray();
		System.out.printf("[latency] preview on a %,d-order item: median %.1f ms (last: load %.1f ms, replay %.1f ms, apply+diff "
				+ "%.1f ms), min %.1f, max %.1f; %,d transactions changed, profit delta %,d gp; %,d lines replayed%n",
			big.topItemOrders, t[t.length / 2] / 1000.0, p.getLoadMicros() / 1000.0, p.getReplayMicros() / 1000.0,
			p.getApplyMicros() / 1000.0, t[0] / 1000.0,
			t[t.length - 1] / 1000.0, p.getAdded().size() + p.getRemoved().size(), p.getProfitDelta(),
			store.itemLines("big", big.topItem));
		assertTrue(!p.getAdded().isEmpty() || !p.getRemoved().isEmpty());
		long t0 = System.nanoTime();
		Preview a = e.apply("big", d, big.topItem).join();
		System.out.printf("[latency] apply of the same decision: %.1f ms%n", (System.nanoTime() - t0) / 1e6);
		assertEquals(p.getProfitDelta(), a.getProfitDelta());
	}

	static String probe(String mode, Path d, long now, String xmx) throws Exception
	{
		String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
		List<String> cmd = new ArrayList<>(Arrays.asList(java, xmx, "-cp", System.getProperty("java.class.path"),
			MemoryProbe.class.getName(), mode, d.toString(), Long.toString(now)));
		Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
		StringBuilder out = new StringBuilder();
		String result = null;
		try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)))
		{
			String line;
			while ((line = r.readLine()) != null)
			{
				out.append(line).append('\n');
				if (line.startsWith("PROBE "))
				{
					result = line;
				}
			}
		}
		assertTrue("probe timed out", p.waitFor(10, TimeUnit.MINUTES));
		assertEquals("probe " + mode + " " + xmx + " failed:\n" + out, 0, p.exitValue());
		return result;
	}
}
