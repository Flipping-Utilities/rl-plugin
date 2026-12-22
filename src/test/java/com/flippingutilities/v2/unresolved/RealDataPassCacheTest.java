package com.flippingutilities.v2.unresolved;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.v2.ledger.PriceSource;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.Assume;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The pass cache on the real v1 files (read-only, never committed), each file as its own profile: a second start takes
 * phase 1's results from the cache and shows exactly what the first one showed, and after new trades the cached start
 * shows exactly what a fresh scan shows. Prints aggregates only.
 * <pre>LEDGER_DATA_DIR=../../../scratch/v2-poc/data LEDGER_CACHE_DIR=../../../scratch/v2-poc/analysis/cache \
 *   ./gradlew test --tests '*RealDataPassCache*'</pre>
 */
public class RealDataPassCacheTest
{
	@Test
	public void cachedStartsShowWhatAFreshScanShows() throws Exception
	{
		String dir = System.getenv("LEDGER_DATA_DIR");
		Assume.assumeTrue("set LEDGER_DATA_DIR", dir != null);
		PriceSource ps = RealDataSureTest.prices();
		List<AccountData> files = RealDataSureTest.filesLargestFirst(dir);
		for (int i = 0; i < files.size(); i++)
		{
			String acct = String.valueOf(1000000000000000001L + i);
			try (RealDataSureTest.Profile pr = new RealDataSureTest.Profile(acct, files.get(i), ps))
			{
				run("acc" + (i + 1), acct, pr, ps);
			}
			files.set(i, null);
		}
	}

	private static UnresolvedService pass(RealDataSureTest.Profile pr, PriceSource ps, PassCache.Store cache)
	{
		UnresolvedService s = new UnresolvedService(pr.engine, UnresolvedService.Options.builder().recipes(RecipeIndex.of(UnresolvedKit.CATALOG))
			.prices(ps).zone(ZoneOffset.UTC).clock(pr.clock::get).inline(true).passCache(cache).build());
		s.fullPass();
		return s;
	}

	private void run(String label, String acct, RealDataSureTest.Profile pr, PriceSource ps) throws Exception
	{
		PassCache.Store cache = PassCache.memory(pr.store);
		UnresolvedService first = pass(pr, ps, cache);
		UnresolvedService second = pass(pr, ps, cache);
		UnresolvedService.PassStats a = first.getPassStats(), b = second.getPassStats();
		System.out.printf("%s: %,d account+items, %,d suggestions; first start %,d ms (%,d loads), second start %,d ms: %,d from the cache, "
				+ "%,d scanned (%,d loads), cache read %,d ms%n", label, a.getItems(), first.view().getSuggestions().size(), a.getMs(),
			a.getLoads(), b.getMs(), b.getCached(), b.getScanned(), b.getLoads(), b.getCacheReadMs());
		assertNull(label, b.getCacheMiss());
		assertEquals(label + ": cached == fresh", UnresolvedPassCacheTest.describe(first), UnresolvedPassCacheTest.describe(second));
		assertEquals(label, 0, second.scanErrors.get());
		long live = first.view().getSuggestions().stream().filter(Suggestion::isLive).map(s -> s.getAccount() + "|" + s.getItemId())
			.distinct().count();
		assertTrue(label + ": only items with 2.0-era or broken-order rows are scanned: " + b.getScanned() + " vs " + live,
			b.getScanned() <= live + first.view().getSuggestions().stream().filter(s -> Det.BROKEN.equals(s.getDetector())).count());

		// new trades on the item with most rows: the cached start rescans what they concern and equals a fresh scan
		Map.Entry<Integer, Long> top = first.view().getSuggestions().stream()
			.collect(java.util.stream.Collectors.groupingBy(Suggestion::getItemId, java.util.stream.Collectors.counting()))
			.entrySet().stream().max(Map.Entry.comparingByValue()).get();
		long at = pr.clock.get() + 60_000;
		pr.clock.set(at);
		for (boolean buy : new boolean[]{false, true})
		{
			String id = "pc-" + (buy ? "b" : "s");
			List<LedgerRecord> rs = Arrays.asList(
				TradeRecord.builder().id(id).account(acct).itemId(top.getKey()).buy(buy).totalQty(1).filledQty(1).spent(1_000_000L)
					.state(TradeState.COMPLETE).createdAt(at - 60_000).updatedAt(at).slot(1).build(),
				FillRecord.builder().tradeId(id).seq(0).account(acct).itemId(top.getKey()).buy(buy).qty(1).spent(1_000_000L).atMin(at)
					.atMax(at).quality(Quality.LIVE).build());
			pr.engine.append(acct, rs).join();
		}
		pr.clock.set(at + 60_000);
		UnresolvedService third = pass(pr, ps, cache);
		UnresolvedService fresh = pass(pr, ps, null);
		System.out.printf("%s after 2 trades on one item: cached start %,d ms (%,d scanned), fresh %,d ms%n", label,
			third.getPassStats().getMs(), third.getPassStats().getScanned(), fresh.getPassStats().getMs());
		assertTrue(label, third.lastScanned.get(top.getKey()));
		assertEquals(label + ": cached == fresh after new trades", UnresolvedPassCacheTest.describe(fresh),
			UnresolvedPassCacheTest.describe(third));
	}
}
