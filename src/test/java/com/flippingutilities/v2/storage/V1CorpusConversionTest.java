package com.flippingutilities.v2.storage;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.storage.v1.ConversionReport;
import com.flippingutilities.v2.storage.v1.V1Converter;
import com.flippingutilities.v2.storage.v1.V1Mapping;
import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Converts the 4 real v1 files and checks the invariants: nothing lost or invented, every line readable, fills tile
 * their trades exactly, totals equal the v1 file's own (OfferEvent.getExactSpent through the real Gson load), and the
 * v1 file is byte-identical afterwards. Prints the report and timings.
 */
public class V1CorpusConversionTest
{
	@Test
	public void theFourCorpusFilesConvertWithTheInvariants() throws Exception
	{
		Corpus.assumePresent();
		StringBuilder summary = new StringBuilder();
		for (String account : Corpus.ACCOUNTS)
		{
			summary.append(convertAndCheck(account)).append('\n');
		}
		System.out.println(summary);
	}

	static String convertAndCheck(String account) throws Exception
	{
		Filepath root = Corpus.gameRootWith(account);
		Path v1File = TestRecords.path(root).resolve(account + ".json");
		String shaBefore = V1Converter.sha256(root.joinSegment(account + ".json"));
		long mtimeBefore = Files.getLastModifiedTime(v1File).toMillis();
		String hash = Corpus.hashOf(account);
		StoreOptions opts = StoreOptions.builder().fsync(false).build();

		ConversionReport report;
		try (ProfileStore profile = new ProfileStore(root, opts))
		{
			report = V1Converter.convert(profile, account + ".json", hash, account, "osrs", null);
		}
		assertEquals("v1 file untouched", shaBefore, V1Converter.sha256(root.joinSegment(account + ".json")));
		assertEquals(mtimeBefore, Files.getLastModifiedTime(v1File).toMillis());

		// independent totals through the real v1 model (Gson + OfferEvent.getExactSpent), unique ids
		long[] v1 = new long[4];
		int[] v1Offers = {0};
		Set<String> seen = new HashSet<>();
		try (BufferedReader r = Files.newBufferedReader(v1File))
		{
			AccountData data = RuneLiteAPI.GSON.fromJson(r, AccountData.class);
			for (FlippingItem item : data.getTrades())
			{
				for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
				{
					v1Offers[0]++;
					if (o.getUuid() != null && !seen.add(o.getUuid()))
					{
						continue;
					}
					if (o.isBuy())
					{
						v1[0] += o.getCurrentQuantityInTrade();
						v1[1] += o.getExactSpent();
					}
					else
					{
						v1[2] += o.getCurrentQuantityInTrade();
						v1[3] += o.getExactSpent();
					}
				}
			}
		}
		assertEquals(v1Offers[0], report.offersRead);
		assertEquals(report.offersRead - report.duplicateSnapshots - report.skippedTotal(), report.tradesWritten);

		// read everything back through a fresh store
		Map<String, TradeRecord> trades = new HashMap<>();
		Map<String, long[]> fillSums = new HashMap<>();
		long[] back = new long[4];
		int[] counts = new int[3];
		long loadStart = System.nanoTime();
		try (ProfileStore profile = new ProfileStore(root, opts))
		{
			AccountStore s = profile.account(hash);
			s.loadAll(e ->
			{
				LedgerRecord r = e.getRecord();
				if (r instanceof TradeRecord)
				{
					TradeRecord t = (TradeRecord) r;
					assertNull("one line per converted trade", trades.put(t.getId(), t));
					counts[0]++;
				}
				else if (r instanceof FillRecord)
				{
					FillRecord f = (FillRecord) r;
					assertEquals(Quality.LEGACY, f.getQuality());
					assertTrue(f.getAtMin() <= f.getAtMax());
					long[] sum = fillSums.computeIfAbsent(f.getTradeId(), k -> new long[2]);
					sum[0] += f.getQty();
					sum[1] += f.getSpent();
					back[f.isBuy() ? 0 : 2] += f.getQty();
					back[f.isBuy() ? 1 : 3] += f.getSpent();
					counts[1]++;
				}
				else
				{
					counts[2]++;
				}
			});
			assertEquals("no corruption", 0, s.health().corruptionEvents());
			assertEquals(0, s.health().get(StorageHealth.Event.UNKNOWN_KIND));
		}
		long fullLoadMs = (System.nanoTime() - loadStart) / 1_000_000;
		assertEquals(report.tradesWritten, counts[0]);
		assertEquals(report.fillsWritten, counts[1]);
		assertEquals("only the account record besides facts", 1, counts[2]);
		for (TradeRecord t : trades.values())
		{
			long[] sum = fillSums.getOrDefault(t.getId(), new long[2]);
			assertEquals(t.getId(), t.getFilledQty(), sum[0]);
			assertEquals(t.getId(), t.getSpent(), sum[1]);
			assertTrue(t.getCreatedAt() <= t.getUpdatedAt());
			if (V1Mapping.isEstimate(t.getExtra()))
			{
				assertTrue(t.getFilledQty() > 1);
			}
		}
		// totals: the v1 model counts GE-history duplicates; the converter keeps them (excluded), so totals agree
		assertEquals("buy qty", v1[0], back[0]);
		assertEquals("buy spent", v1[1], back[1]);
		assertEquals("sell qty", v1[2], back[2]);
		assertEquals("sell spent", v1[3], back[3]);
		assertEquals(report.buySpent, back[1]);
		assertEquals(report.sellSpent, back[3]);

		String timings = timings(root, hash, opts);
		return String.format("%-12s offers=%d trades=%d fills=%d dupSnap=%d stuck=%d geDup=%d est=%d genIds=%d skipped=%s"
				+ " enc=%d months=%d sealed=%d v1=%.1fMB v2=%.1fMB (raw %.1fMB) convert=%dms fullLoad=%dms %s",
			account, report.offersRead, report.tradesWritten, report.fillsWritten, report.duplicateSnapshots,
			report.stuckClosed, report.geImportDuplicates, report.estimates, report.generatedIds, report.skipped,
			report.encodings, report.months, report.sealedMonths, report.fileBytes / 1e6, report.bytesOnDisk / 1e6,
			report.uncompressedBytes / 1e6, report.millis, fullLoadMs, timings);
	}

	/** Fresh store: last 3 data months, and the full history of the most traded item. */
	static String timings(Filepath root, String hash, StoreOptions opts) throws Exception
	{
		try (ProfileStore profile = new ProfileStore(root, opts))
		{
			AccountStore s = profile.account(hash);
			List<YearMonth> months = s.months();
			YearMonth last = months.get(months.size() - 1);
			long t0 = System.nanoTime();
			int[] n = {0};
			s.loadMonths(last.minusMonths(2), last, e -> n[0]++);
			long recentMs = (System.nanoTime() - t0) / 1_000_000;
			// most traded item from the index (no journal read)
			Map<Integer, Integer> lines = new HashMap<>();
			for (YearMonth m : months)
			{
				MonthIndex idx = s.indexOf(m);
				idx.items().forEach((item, e) -> lines.merge(item, e.lines(), Integer::sum));
			}
			lines.remove(0);
			int top = lines.entrySet().stream().max(Map.Entry.comparingByValue()).get().getKey();
			long t1 = System.nanoTime();
			int[] k = {0};
			s.loadItem(top, e -> k[0]++);
			long itemMs = (System.nanoTime() - t1) / 1_000_000;
			assertEquals((int) lines.get(top), k[0]);
			return String.format("last3months=%d lines in %dms; item %d history=%d lines in %dms", n[0], recentMs, top,
				k[0], itemMs);
		}
	}
}
