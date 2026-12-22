package com.flippingutilities.v2.unresolved;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.sync.Trade;
import com.flippingutilities.sync.TradeMapper;
import com.flippingutilities.v2.ledger.FileTestStore;
import com.flippingutilities.v2.ledger.IdSource;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.ledger.PriceSource;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Assume;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Review B5/B6 on the real v1 files (read-only, never committed), each file as its own profile: "Accept N sure guesses"
 * (live) and "Use each sure guess" over the whole backlog move profit by exactly the batch preview, pair at least the
 * sales they answer, add no missing buy and no unknown profit, journal exactly what a rebuild derives, and undo restores
 * every position, lot and total.
 * Opt-in:
 * <pre>LEDGER_DATA_DIR=../../../scratch/v2-poc/data LEDGER_CACHE_DIR=../../../scratch/v2-poc/analysis/cache \
 *   LEDGER_OUT=build/w4-sure.txt ./gradlew unresolvedData --tests '*RealDataSure*'</pre>
 * Prints aggregates only (no player names, no per-trade rows).
 */
public class RealDataSureTest
{
	/** One page of backlog guesses, for the timing. */
	static final int PAGE = 20;
	private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
	private final PrintStream out = new PrintStream(buffer, true);

	private void p(String fmt, Object... args)
	{
		String s = String.format(fmt, args);
		System.out.println(s);
		out.println(s);
	}

	@Test
	public void sureGuessesMoveProfitByThePreview() throws Exception
	{
		String dir = System.getenv("LEDGER_DATA_DIR");
		Assume.assumeTrue("set LEDGER_DATA_DIR", dir != null);
		PriceSource ps = prices();
		List<AccountData> files = filesLargestFirst(dir);
		p("# Sure guesses on the real files (one profile per file, largest first)");
		for (int i = 0; i < files.size(); i++)
		{
			String acct = String.valueOf(1000000000000000001L + i);
			runFile("acc" + (i + 1), acct, files.get(i), ps);
			files.set(i, null);
		}
		String path = System.getenv("LEDGER_OUT");
		if (path != null)
		{
			Files.write(Paths.get(path), buffer.toByteArray());
		}
	}

	/** Wiki latest prices from {@code LEDGER_CACHE_DIR} (mid of high and low), or none. */
	static PriceSource prices() throws java.io.IOException
	{
		Map<Integer, Long> prices = new HashMap<>();
		String cache = System.getenv("LEDGER_CACHE_DIR");
		if (cache != null)
		{
			JsonObject l = new JsonParser().parse(new String(Files.readAllBytes(Paths.get(cache, "latest.json")), StandardCharsets.UTF_8))
				.getAsJsonObject().getAsJsonObject("data");
			for (Map.Entry<String, JsonElement> e : l.entrySet())
			{
				JsonObject o = e.getValue().getAsJsonObject();
				long hi = o.has("high") && !o.get("high").isJsonNull() ? o.get("high").getAsLong() : 0;
				long lo = o.has("low") && !o.get("low").isJsonNull() ? o.get("low").getAsLong() : 0;
				long v = hi > 0 && lo > 0 ? (hi + lo) / 2 : Math.max(hi, lo);
				if (v > 0)
				{
					prices.put(Integer.parseInt(e.getKey()), v);
				}
			}
		}
		return (item, at) -> prices.get(item);
	}

	/** The corpus's 1.x files, largest first. */
	static List<AccountData> filesLargestFirst(String dir) throws java.io.IOException
	{
		TradePersister persister = new TradePersister(RuneLiteAPI.GSON, Filepath.Unchecked.getRooted(Paths.get(dir)));
		Map<String, AccountData> accounts = persister.loadAllAccounts();
		List<String> order = new ArrayList<>(accounts.keySet());
		Map<String, Integer> sizes = new HashMap<>();
		for (String a : order)
		{
			sizes.put(a, accounts.get(a).getTrades().stream().mapToInt(i -> i.getHistory().getCompressedOfferEvents().size()).sum());
		}
		order.sort((a, b) -> Integer.compare(sizes.get(b), sizes.get(a)));
		List<AccountData> out = new ArrayList<>();
		order.forEach(a -> out.add(accounts.get(a)));
		return out;
	}

	/** One corpus file loaded into its own profile (temp file store, inline engine, inline Unresolved service). */
	static final class Profile implements AutoCloseable
	{
		final Path tmp;
		final LedgerEngine engine;
		final FileTestStore store;
		final UnresolvedService service;
		final int orders;
		final AtomicLong clock = new AtomicLong();

		Profile(String acct, AccountData data, PriceSource ps) throws Exception
		{
			List<Trade> trades = new ArrayList<>();
			Set<String> seen = new HashSet<>();
			Map<String, Integer> slots = new HashMap<>();
			for (FlippingItem item : data.getTrades())
			{
				item.hydrate(0);
				for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
				{
					if (o.getUuid() == null || o.getTime() == null || !seen.add(o.getUuid()))
					{
						continue;
					}
					trades.add(TradeMapper.toTrade(o, acct, "osrs"));
					slots.put(o.getUuid(), o.getSlot());
				}
			}
			orders = trades.size();
			long last = trades.stream().mapToLong(Trade::getUpdatedAt).max().orElse(0);
			long cut = last - RealDataUnresolvedTest.LIVE_DAYS * RealDataUnresolvedTest.DAY;
			tmp = Files.createTempDirectory("w4-sure");
			store = new FileTestStore(tmp);
			engine = new LedgerEngine(store, LedgerEngine.Options.builder().inline(true).clock(clock::get)
				.ids(IdSource.random()).prices(ps).build());
			engine.open().join();
			RealDataUnresolvedTest.feed(engine, clock, acct, RealDataUnresolvedTest.lines(trades, slots, cut));
			engine.flush().join();
			clock.set(last + 1);
			service = new UnresolvedService(engine, UnresolvedService.Options.builder()
				.recipes(RecipeIndex.of(UnresolvedKit.CATALOG)).prices(ps).zone(ZoneOffset.UTC).clock(clock::get).inline(true).build());
		}

		@Override
		public void close() throws java.io.IOException
		{
			engine.close();
			try (java.util.stream.Stream<Path> w = Files.walk(tmp))
			{
				w.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
			}
		}
	}

	private void runFile(String label, String acct, AccountData data, PriceSource ps) throws Exception
	{
		try (Profile pr = new Profile(acct, data, ps))
		{
			LedgerEngine engine = pr.engine;
			UnresolvedService service = pr.service;
			long t0 = System.nanoTime();
			service.fullPass();
			p("%n## %s: %,d orders; full pass %,d ms (%,d suggestions); live engine check: %,d sure kept, %,d demoted to likely; "
					+ "%,d backlog guesses left to check; %,d items skipped",
				label, pr.orders, RealDataUnresolvedTest.ms(t0), service.view().getSuggestions().size(), service.verifiedSure.get(),
				service.demotedSure.get(), service.uncheckedCount(AccountScope.ALL, false), service.scanErrors.get());
			assertEquals(label + ": no detector failure", 0, service.scanErrors.get());
			assertTrue(label + ": nothing unchecked is sure", service.view().getSuggestions().stream()
				.noneMatch(s -> s.isUnchecked() && s.getConfidence() == com.flippingutilities.v2.model.Confidence.SURE));
			List<String> why = new ArrayList<>();
			service.suggestions(AccountScope.ALL, true).stream().filter(Suggestion::isUnchecked).forEach(s -> why.add(service.whyUnchecked(s.getKey())));
			assertTrue(label + ": live guesses are checked by the scan: " + why, why.isEmpty());
			// the backlog is checked when it is shown: one page first (what the Older screen's first chunks do), then the rest
			long kept0 = service.verifiedSure.get(), demoted0 = service.demotedSure.get();
			long tp = System.nanoTime();
			int page = service.checkUpTo(AccountScope.ALL, false, PAGE);
			long pageMs = RealDataUnresolvedTest.ms(tp);
			long tb = System.nanoTime();
			int rest = service.checkAll(AccountScope.ALL, false);
			long restMs = RealDataUnresolvedTest.ms(tb);
			p("%s backlog checks: first page of %,d in %,d ms; the other %,d in %,d ms; %,d sure kept, %,d demoted to likely",
				label, page, pageMs, rest, restMs, service.verifiedSure.get() - kept0, service.demotedSure.get() - demoted0);
			assertEquals(label + ": the whole backlog is checked", 0, service.uncheckedCount(AccountScope.ALL, false));
			for (boolean live : new boolean[]{true, false})
			{
				List<Suggestion> sure = service.sure(AccountScope.ALL, live);
				if (sure.isEmpty())
				{
					p("%s %s: no sure guess", label, live ? "inbox" : "backlog");
					continue;
				}
				long estimate = 0;
				long uncovered = 0;
				for (Suggestion s : sure)
				{
					estimate += s.guess().getProfitDelta();
				}
				String before = state(engine);
				PeriodTotals.Row t1 = totals(engine);
				long tc = System.nanoTime();
				// what the button shows before the click (review m1), and then writes
				UnresolvedService.SureBatch b = service.sureBatch(sure);
				assertTrue(label + ": the button's batch check is ready", b != null);
				long checkMs = RealDataUnresolvedTest.ms(tc);
				for (Suggestion s : b.getAccepted())
				{
					uncovered += s.getUncovered();
				}
				long ta = System.nanoTime();
				UnresolvedService.Applied a = service.acceptSure(b, "sure");
				long applyMs = RealDataUnresolvedTest.ms(ta);
				PeriodTotals.Row t2 = totals(engine);
				p("%s %s: %,d sure (rows say %s); batch check %,d ms: %,d accepted, %,d need a look, preview %s; applied %,d (%,d failed) "
						+ "in %,d ms: profit %s, missing units %,d -> %,d (paired at least %,d), unknown-profit %,d -> %,d",
					label, live ? "inbox" : "backlog", sure.size(), RealDataUnresolvedTest.gp(estimate), checkMs, b.getAccepted().size(),
					b.getNeedsLook().size(), RealDataUnresolvedTest.gp(b.getProfitDelta()), a.getSuggestions(), a.getFailed(), applyMs,
					RealDataUnresolvedTest.gp(t2.getProfit() - t1.getProfit()), t1.getMissingQty(), t2.getMissingQty(), uncovered,
					t1.getUnknownCount(), t2.getUnknownCount());
				assertEquals(label + ": every accepted guess written", b.getAccepted().size(), a.getSuggestions());
				assertEquals(label + ": profit moves by exactly the preview", b.getProfitDelta(), t2.getProfit() - t1.getProfit());
				assertEquals(label + ": the toast's profit is the ledger's", b.getProfitDelta(), a.getProfitDelta());
				assertTrue(label + ": no new missing buy", t2.getMissingQty() <= t1.getMissingQty() - uncovered);
				assertTrue(label + ": no new unknown profit", t2.getUnknownCount() <= t1.getUnknownCount());
				// what was journaled is what a replay derives: a rebuild repairs nothing
				long repairs = engine.stats.repairs;
				long tr = System.nanoTime();
				engine.rebuild(acct).join();
				p("%s %s: rebuild %,d ms, %,d repairs", label, live ? "inbox" : "backlog", RealDataUnresolvedTest.ms(tr),
					engine.stats.repairs - repairs);
				assertEquals(label + ": the journal is what a rebuild derives", repairs, engine.stats.repairs);
				long tu = System.nanoTime();
				service.undo(a);
				p("%s %s: undo %,d ms, exact: %s", label, live ? "inbox" : "backlog", RealDataUnresolvedTest.ms(tu),
					before.equals(state(engine)));
				assertEquals(label + ": undo restores everything", before, state(engine));
			}
		}
	}

	static PeriodTotals.Row totals(LedgerEngine e)
	{
		return e.totals(0, LedgerEngine.MAX_TOTALS_MS, null).join().getTotal();
	}

	/** Positions with every open lot, unresolved figures and all-time totals, as text. */
	static String state(LedgerEngine e)
	{
		LedgerSnapshot snap = e.snapshot();
		StringBuilder sb = new StringBuilder();
		snap.getPositions().forEach((acct, items) -> items.forEach((item, p) -> {
			sb.append(acct).append('#').append(item).append(' ').append(p.getHeldQty()).append(' ').append(p.getCostTotal());
			p.getOpenLots().forEach(u -> sb.append(' ').append(u.ref).append('[').append(u.from).append(',').append(u.to).append(')')
				.append(u.pool).append('=').append(u.value()));
			sb.append('\n');
		}));
		snap.getUnresolved().forEach((acct, u) -> sb.append(acct).append(" unresolved ").append(Arrays.toString(u)).append('\n'));
		sb.append(totals(e));
		return sb.toString();
	}
}
