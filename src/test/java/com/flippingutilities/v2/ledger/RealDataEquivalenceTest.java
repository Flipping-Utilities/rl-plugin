package com.flippingutilities.v2.ledger;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.flips.FlipReport;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.sync.Trade;
import com.flippingutilities.sync.TradeMapper;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.SuggestionRecord;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import static org.junit.Assert.assertEquals;
import org.junit.Assume;
import org.junit.Test;

/**
 * The equivalence suite on real v1 files (read-only, never committed). Opt-in:
 * <pre>LEDGER_DATA_DIR=../../../scratch/v2-poc/data LEDGER_OUT=build/w2-real.txt ./gradlew ledgerData</pre>
 * Prints aggregates only (no item names, no raw records).
 */
public class RealDataEquivalenceTest
{
	private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
	private final PrintStream out = new PrintStream(buffer, true);

	private void p(String fmt, Object... args)
	{
		String s = String.format(fmt, args);
		System.out.println(s);
		out.println(s);
	}

	@Test
	public void realData() throws Exception
	{
		String dir = System.getenv("LEDGER_DATA_DIR");
		Assume.assumeTrue("set LEDGER_DATA_DIR", dir != null);
		long t0 = System.nanoTime();
		TradePersister persister = new TradePersister(RuneLiteAPI.GSON, Filepath.Unchecked.getRooted(Paths.get(dir)));
		Map<String, AccountData> accounts = persister.loadAllAccounts();
		p("loaded %d accounts in %d ms", accounts.size(), ms(t0));
		Map<String, List<Trade>> byAccount = new TreeMap<>();
		Map<String, Integer> sizes = new TreeMap<>();
		for (Map.Entry<String, AccountData> e : accounts.entrySet())
		{
			List<Trade> trades = new ArrayList<>();
			Set<String> seen = new HashSet<>();
			int skipped = 0;
			for (FlippingItem item : e.getValue().getTrades())
			{
				item.hydrate(0);
				for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
				{
					if (o.getUuid() == null || o.getTime() == null || !seen.add(o.getUuid()))
					{
						skipped++;
						continue;
					}
					trades.add(TradeMapper.toTrade(o, "acc", "osrs"));
				}
			}
			sizes.put(e.getKey(), trades.size());
			byAccount.put(e.getKey(), trades);
			if (skipped > 0)
			{
				p("(%d records skipped: no id/time or duplicate id)", skipped);
			}
		}
		accounts.clear();
		int n = 0;
		List<String> names = new ArrayList<>(byAccount.keySet());
		names.sort((a, b) -> Integer.compare(sizes.get(b), sizes.get(a)));
		for (String name : names)
		{
			account("acc" + (++n), byAccount.get(name));
		}
		String path = System.getenv("LEDGER_OUT");
		if (path != null)
		{
			Files.write(Paths.get(path), buffer.toByteArray());
		}
	}

	private void account(String acc, List<Trade> trades)
	{
		p("%n=== %s: %d orders ===", acc, trades.size());
		FlipReport noMargin = EquivalenceKit.fifoNoMargin(trades);
		FlipReport shipped = EquivalenceKit.fifoV2(trades);
		List<EquivalenceKit.Line> lines = EquivalenceKit.lines(trades, false);

		System.gc();
		long heap0 = usedHeap();
		long t0 = System.nanoTime();
		Ledger l = EquivalenceKit.feed(new Ledger(Ledger.DAY_MS, IdSource.random(), PriceSource.NONE), lines);
		long buildNs = System.nanoTime() - t0;
		System.gc();
		long heap1 = usedHeap();
		List<String> want = EquivalenceKit.report(noMargin);
		List<String> got = EquivalenceKit.report(l);
		p("engine == fifo_v2 without margin pairing (flips + unmatched, exact): %s  [%d fills, %d transactions]",
			want.equals(got), lines.size() / 2, l.transactionCount());
		if (!want.equals(got))
		{
			Set<String> a = new HashSet<>(want);
			Set<String> b = new HashSet<>(got);
			want.stream().filter(x -> !b.contains(x)).limit(5).forEach(x -> p("  only fifo: %s", x));
			got.stream().filter(x -> !a.contains(x)).limit(5).forEach(x -> p("  only engine: %s", x));
		}
		List<String> inv = l.checkInvariants();
		p("invariants: %s", inv.isEmpty() ? "ok" : inv.size() + " " + inv.subList(0, Math.min(3, inv.size())));
		p("full in-order replay: %d ms (%.2f us/fill), retained heap of the full ledger %.1f MB", buildNs / 1_000_000,
			buildNs / 1000.0 / Math.max(1, lines.size() / 2), (heap1 - heap0) / 1e6);

		List<String> shippedReport = EquivalenceKit.report(shipped);
		Set<String> engineSet = new HashSet<>(got);
		long differing = shippedReport.stream().filter(x -> !x.startsWith("U ") && !engineSet.contains(x)).count();
		p("vs shipped fifo_v2 (margin pairs first): %d of %d flips differ; profit %,d vs %,d (diff %,d); unmatched qty %,d vs %,d",
			differing, shipped.getFlips().size(), EquivalenceKit.profit(shipped), l.profit(),
			l.profit() - EquivalenceKit.profit(shipped), EquivalenceKit.unmatchedQty(shipped), EquivalenceKit.unmatchedQty(noMargin));

		Ledger legacy = EquivalenceKit.feed(new Ledger(Ledger.DAY_MS, IdSource.random(), PriceSource.NONE),
			EquivalenceKit.lines(trades, true));
		long legacyUnfunded = legacy.unfunded().stream().mapToLong(Ledger.OpenUnits::qty).sum();
		p("legacy time ranges (buy available from tradeStartedAt): profit %,d (%+,d), missing-buy units %,d (vs %,d); invariants %s",
			legacy.profit(), legacy.profit() - l.profit(), legacyUnfunded, EquivalenceKit.unmatchedQty(noMargin),
			legacy.checkInvariants().isEmpty() ? "ok" : "FAIL");
		legacy = null;

		// late data: 1% of fills up to 6 h late, window 0 (locked), then accept the rematch suggestions
		List<EquivalenceKit.Line> arrival = EquivalenceKit.delay(lines, new Random(7), 0.01, 6 * 3_600_000L);
		Ledger late = EquivalenceKit.feed(new Ledger(0, IdSource.random(), PriceSource.NONE), arrival);
		long drift = Math.abs(late.profit() - l.profit());
		List<SuggestionRecord> sugs = late.suggestions();
		long at = Long.MAX_VALUE / 4;
		long t1 = System.nanoTime();
		int i = 0;
		for (SuggestionRecord s : sugs)
		{
			DecisionRecord d = s.getGuess().toBuilder().id("d" + (i++)).madeAt(at).origin(Origin.USER).build();
			late.apply(null, d, at++);
		}
		long applyMs = ms(t1);
		boolean equal = want.equals(EquivalenceKit.report(late));
		p("late 1%% up to 6 h, locked: %d late facts, %d gap fills, |profit drift| %,d gp; %d suggestions applied in %d ms -> equal: %s",
			late.stats.lateLocked, late.stats.gapFills, drift, sugs.size(), applyMs, equal);
		assertEquals(acc + " late data after suggestions", want, EquivalenceKit.report(late));
		late = null;
		// late within the 24 h window: automatic
		long t2 = System.nanoTime();
		Ledger auto = EquivalenceKit.feed(new Ledger(Ledger.DAY_MS, IdSource.random(), PriceSource.NONE), arrival);
		p("late 1%% up to 6 h, 24 h window: %d auto recalculations, %d ms total, equal: %s", auto.stats.lateAuto, ms(t2),
			want.equals(EquivalenceKit.report(auto)));
		assertEquals(acc, want, got);
		assertEquals(acc, "[]", inv.toString());
	}

	static long usedHeap()
	{
		Runtime r = Runtime.getRuntime();
		return r.totalMemory() - r.freeMemory();
	}

	static long ms(long t0)
	{
		return (System.nanoTime() - t0) / 1_000_000;
	}
}
