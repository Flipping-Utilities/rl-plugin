package com.flippingutilities.v2.storage;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.export.BackupService;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import com.flippingutilities.v2.storage.v1.ConversionReport;
import com.flippingutilities.v2.storage.v1.V1Converter;
import com.flippingutilities.v2.storage.v1.V1Sync;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Timings and sizes on the real corpus (skipped without it): save latency with fsync, cold reads in a fresh JVM,
 * coalesced fill flushes, the v1 dual-write rewrite and a backup. Prints a report; asserts only the budgets
 * that matter to the client thread budget (generous, machine-independent margins).
 */
@Category(SlowTests.class)
public class StorageTimingsTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	@Test
	public void timingsOnTheCorpus() throws Exception
	{
		Corpus.assumePresent();
		StringBuilder report = new StringBuilder("\n=== W1 storage timings (corpus) ===\n");
		for (String account : Corpus.ACCOUNTS)
		{
			report.append(measure(account)).append('\n');
		}
		System.out.println(report);
	}

	private static String measure(String account) throws Exception
	{
		Filepath root = Corpus.gameRootWith(account);
		String hash = Corpus.hashOf(account);
		StoreOptions convertOpts = StoreOptions.builder().fsync(false).build();
		ConversionReport conv;
		try (ProfileStore p = new ProfileStore(root, convertOpts))
		{
			conv = V1Converter.convert(p, account + ".json", hash, account, "osrs", null);
		}
		StringBuilder r = new StringBuilder(String.format("%-12s v1 %.1f MB -> journal %.1f MB on disk (%d months, %d sealed),"
				+ " convert %d ms%n", account, conv.fileBytes / 1e6, conv.bytesOnDisk / 1e6, conv.months, conv.sealedMonths,
			conv.millis));

		// cold reads in a fresh JVM
		String probe = runProbe(root, hash);
		r.append("  cold (fresh JVM): ").append(probe).append('\n');

		// writes, with fsync as shipped
		try (ProfileStore p = new ProfileStore(root, StoreOptions.builder().build()))
		{
			AccountStore s = p.account(hash);
			assertTrue(s.tryAcquireLease());
			long now = System.currentTimeMillis();
			List<Long> appendUs = new ArrayList<>();
			for (int i = 0; i < 200; i++)
			{
				TradeRecord t = TradeRecord.builder().id("timing-" + i).itemId(4151).buy(true).slot(1).offerPrice(100L)
					.totalQty(10).filledQty(10).spent(1000).state(TradeState.COMPLETE).createdAt(now).updatedAt(now)
					.source("plugin").build();
				FillRecord f = FillRecord.builder().tradeId(t.getId()).seq(0).itemId(4151).buy(true).qty(10).spent(1000)
					.atMin(now).atMax(now).quality(Quality.LIVE).build();
				long t0 = System.nanoTime();
				s.append(Arrays.asList(t, f));
				appendUs.add((System.nanoTime() - t0) / 1000);
			}
			Collections.sort(appendUs);
			long p50 = appendUs.get(100);
			long p95 = appendUs.get(190);
			r.append(String.format("  save (trade + fill, one fsync'd append): p50 %.2f ms, p95 %.2f ms%n", p50 / 1000.0,
				p95 / 1000.0));
			assertTrue("append p50 under 50 ms", p50 < 50_000);

			FillCoalescer c = new FillCoalescer(s);
			c.recover();
			long t1 = System.nanoTime();
			for (int i = 1; i <= 50; i++)
			{
				c.observe(TradeRecord.builder().id("coalesce").itemId(4151).buy(true).slot(2).offerPrice(100L)
					.totalQty(1000).filledQty(i * 10).spent(i * 1000).state(TradeState.ACTIVE).createdAt(now)
					.updatedAt(now + i).source("plugin").build(), now + i, now + i, Quality.LIVE);
			}
			long observeUs = (System.nanoTime() - t1) / 1000 / 50;
			long t2 = System.nanoTime();
			int flushed = c.flushAll().size();
			long flushUs = (System.nanoTime() - t2) / 1000;
			r.append(String.format("  fill coalescing: observe (slots.json rewrite) %.2f ms avg, 50 partial fills -> %d"
				+ " journal lines, flush %.2f ms%n", observeUs / 1000.0, flushed, flushUs / 1000.0));

			// dual-write: the 1.x rewrite of the whole v1 file
			V1Sync sync = new V1Sync(s, root, RuneLiteAPI.GSON);
			long t3 = System.nanoTime();
			assertTrue(sync.writeNow(false));
			long flushMs = (System.nanoTime() - t3) / 1_000_000;
			long t4 = System.nanoTime();
			assertFalse(sync.writeNow(false));
			long idleUs = (System.nanoTime() - t4) / 1000;
			r.append(String.format("  v1 dual-write: rewrite %d ms (same work as a 1.x save), nothing-new check %.2f ms%n",
				flushMs, idleUs / 1000.0));

			// backup
			Path out = Files.createTempFile("w1-backup-", ".jsonl.gz");
			long t5 = System.nanoTime();
			try (OutputStream o = new GZIPOutputStream(Files.newOutputStream(out), 1 << 16))
			{
				BackupService.backup(p, Collections.singletonList(hash), o);
			}
			long backupMs = (System.nanoTime() - t5) / 1_000_000;
			r.append(String.format("  backup: %.1f MB gzip in %d ms%n", Files.size(out) / 1e6, backupMs));
			Files.delete(out);
			assertEquals(0, s.health().corruptionEvents());
		}
		return r.toString().trim();
	}

	private static String runProbe(Filepath root, String hash) throws Exception
	{
		String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
		Process p = new ProcessBuilder(java, "-Xmx512m", "-cp", System.getProperty("java.class.path"),
			TimingProbe.class.getName(), TestRecords.path(root).toString(), hash).redirectErrorStream(true).start();
		String line = null;
		try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)))
		{
			String l;
			while ((l = r.readLine()) != null)
			{
				if (l.startsWith("PROBE "))
				{
					line = l.substring(6);
				}
			}
		}
		assertTrue(p.waitFor(120, TimeUnit.SECONDS));
		assertEquals(0, p.exitValue());
		assertNotNull(line);
		return line;
	}
}
