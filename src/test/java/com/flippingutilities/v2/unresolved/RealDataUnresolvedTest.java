package com.flippingutilities.v2.unresolved;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.model.PartialOffer;
import com.flippingutilities.model.RecipeFlip;
import com.flippingutilities.model.RecipeFlipGroup;
import com.flippingutilities.sync.Trade;
import com.flippingutilities.sync.TradeMapper;
import com.flippingutilities.v2.ledger.FileTestStore;
import com.flippingutilities.v2.ledger.IdSource;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.PriceSource;
import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.recipes.PotionDoses;
import com.flippingutilities.v2.recipes.RecipeCatalog;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Assume;
import org.junit.Test;

/**
 * W4 detectors on the 4 real v1 files (read-only, never committed), loaded as one profile on the disk test store.
 * Opt-in:
 * <pre>LEDGER_DATA_DIR=../../../scratch/v2-poc/data LEDGER_CACHE_DIR=../../../scratch/v2-poc/analysis/cache \
 *   LEDGER_OUT=build/w4-real.txt ./gradlew unresolvedData</pre>
 * Prints aggregates only (no player names, no per-trade rows). Orders in each file's last 30 days are treated as
 * 2.0 (live) data, older ones as converted pre-2.0 history.
 */
public class RealDataUnresolvedTest
{
	static final long DAY = 86_400_000L;
	static final int LIVE_DAYS = 30;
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
		String cache = System.getenv("LEDGER_CACHE_DIR");
		Map<Integer, String> names = new HashMap<>();
		Map<Integer, Integer> limits = new HashMap<>();
		Map<Integer, Long> prices = new HashMap<>();
		if (cache != null)
		{
			JsonArray m = new JsonParser().parse(new String(Files.readAllBytes(Paths.get(cache, "mapping.json")), StandardCharsets.UTF_8)).getAsJsonArray();
			for (JsonElement e : m)
			{
				JsonObject o = e.getAsJsonObject();
				names.put(o.get("id").getAsInt(), o.get("name").getAsString());
				if (o.has("limit"))
				{
					limits.put(o.get("id").getAsInt(), o.get("limit").getAsInt());
				}
			}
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
		TradePersister persister = new TradePersister(RuneLiteAPI.GSON, Filepath.Unchecked.getRooted(Paths.get(dir)));
		Map<String, AccountData> accounts = persister.loadAllAccounts();
		// anonymous account ids, largest first
		List<String> order = new ArrayList<>(accounts.keySet());
		Map<String, Integer> sizes = new HashMap<>();
		for (String a : order)
		{
			sizes.put(a, accounts.get(a).getTrades().stream().mapToInt(i -> i.getHistory().getCompressedOfferEvents().size()).sum());
		}
		order.sort((a, b) -> Integer.compare(sizes.get(b), sizes.get(a)));
		Map<String, String> ids = new LinkedHashMap<>();
		for (int i = 0; i < order.size(); i++)
		{
			ids.put(order.get(i), String.valueOf(1000000000000000001L + i));
		}
		Path tmp = Files.createTempDirectory("w4-real");
		FileTestStore store = new FileTestStore(tmp);
		AtomicLong clock = new AtomicLong();
		PriceSource ps = (item, at) -> prices.get(item);
		LedgerEngine engine = new LedgerEngine(store, LedgerEngine.Options.builder().inline(true).clock(clock::get)
			.ids(IdSource.random()).prices(ps).build());
		engine.open().join();
		Map<String, Long> cutover = new HashMap<>();
		Map<String, List<Label>> labels = new HashMap<>();
		long maxTime = 0;
		Map<String, List<Line>> held = new HashMap<>();
		for (String a : order)
		{
			String acct = ids.get(a);
			AccountData data = accounts.get(a);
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
			long last = trades.stream().mapToLong(Trade::getUpdatedAt).max().orElse(0);
			maxTime = Math.max(maxTime, last);
			long cut = last - LIVE_DAYS * DAY;
			cutover.put(acct, cut);
			List<Line> lines = lines(trades, slots, cut);
			// hold back the last day for the incremental measurement (largest account only)
			if (a.equals(order.get(0)))
			{
				long dayStart = last - DAY;
				held.put(acct, lines.stream().filter(x -> x.arrivedAt > dayStart).collect(Collectors.toList()));
				lines = lines.stream().filter(x -> x.arrivedAt <= dayStart).collect(Collectors.toList());
			}
			long t0 = System.nanoTime();
			feed(engine, clock, acct, lines);
			p("%s: %,d orders journaled in %,d ms (%,d MB journal); live from %s", anon(ids, a), trades.size(), ms(t0),
				store.journalBytes(acct) / (1 << 20), Instant.ofEpochMilli(cut).atOffset(ZoneOffset.UTC).toLocalDate());
			labels.put(acct, labels(data));
		}
		engine.flush().join();
		accounts.clear();
		RecipeCatalog catalog = UnresolvedKit.CATALOG;
		clock.set(maxTime - DAY + 1);
		UnresolvedService service = new UnresolvedService(engine, UnresolvedService.Options.builder().recipes(RecipeIndex.of(catalog))
			.itemNames(i -> names.getOrDefault(i, "Item " + i)).accountNames(x -> "account " + x.substring(x.length() - 1))
			.prices(ps).limits(limits::get).zone(ZoneOffset.UTC).clock(clock::get).inline(true).build());
		System.gc();
		long heap0 = used();
		long t0 = System.nanoTime();
		service.fullPass();
		long fullMs = ms(t0);
		System.gc();
		long heap1 = used();
		UnresolvedService.View v = service.view();
		p("%n## Full pass");
		p("%,d items scanned in %,d ms (%,d item loads, %,d ms loading); suggestions retained ~%.1f MB", v.getLastFullPassItems(), fullMs,
			service.loads, service.loadMicros / 1000, (heap1 - heap0) / 1e6);
		p("raised per detector (before dismissals): %s; produced sales skipped: %,d", service.detectorCounts, service.producedSkipped);
		report(v, ids, cutover);
		precision(v, labels, catalog);
		// incremental: the held-back last day of the largest account
		String big = ids.get(order.get(0));
		clock.set(maxTime + 1);
		long t1 = System.nanoTime();
		feed(engine, clock, big, held.get(big));
		long feedMs = ms(t1);
		long t2 = System.nanoTime();
		service.incremental(engine.snapshot());
		long incMs = ms(t2);
		p("%n## Incremental");
		p("last day of the largest account (%,d lines) journaled in %,d ms; incremental detector pass %,d ms; open suggestions %,d -> %,d",
			held.get(big).size(), feedMs, incMs, v.getSuggestions().size(), service.view().getSuggestions().size());
		// "accept N sure guesses" on the inbox of the largest account
		List<Suggestion> sure = service.sure(AccountScope.of(big), true);
		if (System.getenv("LEDGER_DIAG") != null)
		{
			// each sure guess previewed alone: where does the profit change come from?
			List<String> rows = new ArrayList<>();
			long sum = 0;
			for (Suggestion s : sure)
			{
				com.flippingutilities.v2.ledger.Preview pv = service.preview(s.getKey(), s.getGuessChoice(), null);
				if (pv == null)
				{
					continue;
				}
				sum += pv.getProfitDelta();
				long addedProfit = pv.getAdded().stream().mapToLong(t -> t.getProfit() == null ? 0 : t.getProfit()).sum();
				long removedProfit = pv.getRemoved().stream().mapToLong(t -> t.getProfit() == null ? 0 : t.getProfit()).sum();
				StringBuilder kinds = new StringBuilder();
				pv.getAdded().forEach(t -> kinds.append('+').append(t.getType()).append(t.getProfit() == null ? "?" : "").append(' '));
				pv.getRemoved().forEach(t -> kinds.append('-').append(t.getType()).append(t.getProfit() == null ? "?" : "").append(' '));
				rows.add(String.format("%,16d | %s x%d sold %s | est %s | added %,d removed %,d | unres %+,d | %s", pv.getProfitDelta(),
					s.getItemName(), s.getQty(), com.flippingutilities.v2.ui.UiFormat.gp(s.getStake()),
					s.guess().getProfitDelta(), addedProfit, removedProfit, pv.getUnresolvedValueDelta(), kinds));
			}
			rows.sort(Comparator.comparingLong(r -> Long.parseLong(r.substring(0, 16).trim().replace(",", ""))));
			p("%n## Diagnostic: sure guesses previewed one by one (sum %+,d)", sum);
			rows.stream().limit(15).forEach(r -> p("    %s", r));
			p("    ...");
			rows.stream().skip(Math.max(0, rows.size() - 5)).forEach(r -> p("    %s", r));
			// the worst one in detail (aggregates and refs only)
			Suggestion worst = null;
			long worstDelta = Long.MAX_VALUE;
			com.flippingutilities.v2.ledger.Preview wp = null;
			for (Suggestion s : sure)
			{
				com.flippingutilities.v2.ledger.Preview pv = service.preview(s.getKey(), s.getGuessChoice(), null);
				if (pv != null && pv.getProfitDelta() < worstDelta)
				{
					worstDelta = pv.getProfitDelta();
					worst = s;
					wp = pv;
				}
			}
			if (worst != null)
			{
				p("worst: %s group=%s records=%s", worst.getKey(), worst.getGroup(), worst.guess().getRecords());
				for (com.flippingutilities.v2.model.TransactionRecord t : wp.getAdded())
				{
					p("  + %s in=%s out=%s mk=%s cost=%s proceeds=%s profit=%s tree=%s", t.getType(), t.getInputs(), t.getOutputs(), t.getMakes(),
						t.getCost(), t.getProceeds(), t.getProfit(), t.getTree());
				}
				for (com.flippingutilities.v2.model.TransactionRecord t : wp.getRemoved())
				{
					p("  - %s in=%s out=%s cost=%s proceeds=%s profit=%s", t.getType(), t.getInputs(), t.getOutputs(), t.getCost(), t.getProceeds(),
						t.getProfit());
				}
				for (com.flippingutilities.v2.ledger.Preview.LotDelta l : wp.getLots())
				{
					p("  lot %s", l);
				}
			}
		}
		long t3 = System.nanoTime();
		UnresolvedService.Applied applied = service.bulk(sure, Suggestion::getGuessChoice, "sure");
		long bulkMs = ms(t3);
		p("accept %d sure guesses (largest account, live): %,d ms, profit %+,d gp; undo %s", sure.size(), bulkMs, applied.getProfitDelta(),
			undoMs(service, applied));
		String path = System.getenv("LEDGER_OUT");
		if (path != null)
		{
			Files.write(Paths.get(path), buffer.toByteArray());
		}
		try (java.util.stream.Stream<Path> w = Files.walk(tmp))
		{
			w.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
		}
	}

	private static String undoMs(UnresolvedService s, UnresolvedService.Applied a)
	{
		long t = System.nanoTime();
		s.undo(a);
		return ms(t) + " ms";
	}

	private void report(UnresolvedService.View v, Map<String, String> ids, Map<String, Long> cutover)
	{
		p("%n## Suggestions per account (open, after the produced rule)");
		p("| account | detector | backlog (pre-2.0) | backlog at stake | inbox (last %d days) | inbox at stake | sure | likely | maybe | no guess |", LIVE_DAYS);
		p("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|");
		int n = 0;
		for (String acct : ids.values())
		{
			n++;
			Map<String, long[]> by = new TreeMap<>();
			for (Suggestion s : v.getSuggestions())
			{
				if (!s.getAccount().equals(acct))
				{
					continue;
				}
				long[] c = by.computeIfAbsent(s.getDetector(), k -> new long[8]);
				int i = s.isLive() ? 2 : 0;
				c[i]++;
				c[i + 1] += s.getStake();
				Confidence conf = s.getConfidence();
				c[conf == null ? 7 : conf == Confidence.SURE ? 4 : conf == Confidence.LIKELY ? 5 : 6]++;
			}
			for (Map.Entry<String, long[]> e : by.entrySet())
			{
				long[] c = e.getValue();
				p("| acc%d | %s | %,d | %s | %,d | %s | %,d | %,d | %,d | %,d |", n, e.getKey(), c[0], gp(c[1]), c[2], gp(c[3]), c[4], c[5], c[6],
					c[7]);
			}
			// inbox per day
			List<Suggestion> live = v.getSuggestions().stream().filter(s -> s.getAccount().equals(acct) && s.isLive())
				.collect(Collectors.toList());
			Map<Long, Integer> perDay = new TreeMap<>();
			Map<Long, Integer> perDayHigh = new TreeMap<>();
			for (Suggestion s : live)
			{
				long d = s.getAtMs() / DAY;
				perDay.merge(d, 1, Integer::sum);
				if (Math.abs(s.getStake()) >= Det.INBOX_MIN_GP)
				{
					perDayHigh.merge(d, 1, Integer::sum);
				}
			}
			List<Integer> counts = new ArrayList<>();
			for (long d = cutover.get(acct) / DAY + 1; d <= (cutover.get(acct) + LIVE_DAYS * DAY) / DAY; d++)
			{
				counts.add(perDay.getOrDefault(d, 0));
			}
			Collections.sort(counts);
			List<Integer> high = new ArrayList<>();
			for (long d = cutover.get(acct) / DAY + 1; d <= (cutover.get(acct) + LIVE_DAYS * DAY) / DAY; d++)
			{
				high.add(perDayHigh.getOrDefault(d, 0));
			}
			Collections.sort(high);
			long backlog = v.getSuggestions().stream().filter(s -> s.getAccount().equals(acct) && !s.isLive()).count();
			p("| acc%d | **inbox per day** | | | median %d, p90 %d, max %d (>= 1M gp: median %d, max %d) | | | | | |", n,
				counts.isEmpty() ? 0 : counts.get(counts.size() / 2), counts.isEmpty() ? 0 : counts.get((int) (counts.size() * 0.9)),
				counts.isEmpty() ? 0 : counts.get(counts.size() - 1), high.isEmpty() ? 0 : high.get(high.size() / 2),
				high.isEmpty() ? 0 : high.get(high.size() - 1));
			p("| acc%d | **backlog total** | %,d | | | | | | | |", n, backlog);
		}
	}

	/** Labeled: sales the user linked to a recorded 1.x recipe flip. */
	static final class Label
	{
		final String uuid;
		final int item;
		final Set<Integer> in;
		final Set<Integer> outs;

		Label(String uuid, int item, Set<Integer> in, Set<Integer> outs)
		{
			this.uuid = uuid;
			this.item = item;
			this.in = in;
			this.outs = outs;
		}
	}

	private static List<Label> labels(AccountData data)
	{
		List<Label> out = new ArrayList<>();
		for (RecipeFlipGroup g : data.getRecipeFlipGroups())
		{
			String key = g.getRecipeKey();
			if (key == null || !key.contains("|"))
			{
				continue;
			}
			Set<Integer> in = ids(key.split("\\|")[0]);
			Set<Integer> outs = ids(key.split("\\|")[1]);
			for (RecipeFlip f : g.getRecipeFlips())
			{
				if (f.getOutputs() == null)
				{
					continue;
				}
				for (Map.Entry<Integer, Map<String, PartialOffer>> e : f.getOutputs().entrySet())
				{
					for (Map.Entry<String, PartialOffer> po : e.getValue().entrySet())
					{
						String uuid = po.getValue().getOfferUuid() != null ? po.getValue().getOfferUuid() : po.getKey();
						if (po.getValue().getAmountConsumed() > 0)
						{
							out.add(new Label(uuid, e.getKey(), in, outs));
						}
					}
				}
			}
		}
		return out;
	}

	private static Set<Integer> ids(String s)
	{
		Set<Integer> out = new HashSet<>();
		for (String x : s.split(","))
		{
			if (!x.isEmpty())
			{
				int id = Integer.parseInt(x.split(":")[0]);
				if (id != 995 && (id < 554 || id > 557))
				{
					out.add(id);
				}
			}
		}
		return out;
	}

	private void precision(UnresolvedService.View v, Map<String, List<Label>> labels, RecipeCatalog catalog)
	{
		Map<Integer, String> doseGroup = new HashMap<>();
		for (PotionDoses g : catalog.getPotions())
		{
			for (PotionDoses.Dose d : g.getDoses())
			{
				doseGroup.put(d.getId(), g.getName());
			}
		}
		p("%n## Recipe detector precision (labeled: sales linked to recorded 1.x recipe flips)");
		p("| account | labeled sales | sales the engine left unresolved or paired old | suggestion raised | strict precision | lenient precision |");
		p("|---|---:|---:|---:|---:|---:|");
		long[] tot = new long[5];
		int n = 0;
		for (Map.Entry<String, List<Label>> e : labels.entrySet())
		{
			n++;
			long sales = 0, fired = 0, strict = 0, lenient = 0;
			Set<String> done = new HashSet<>();
			for (Label l : e.getValue())
			{
				if (!done.add(l.uuid + "|" + l.item))
				{
					continue;
				}
				sales++;
				Suggestion s = null;
				for (String det : new String[]{Det.RECIPE, Det.DECANT})
				{
					Suggestion x = v.get(det + ":" + l.item + ":" + l.uuid);
					if (x != null)
					{
						s = x;
					}
				}
				if (s == null)
				{
					continue;
				}
				fired++;
				DecisionRecordView d = new DecisionRecordView(s);
				Set<String> groups = new HashSet<>();
				boolean allDoses = true;
				for (int i : union(l.in, l.outs))
				{
					if (doseGroup.containsKey(i))
					{
						groups.add(doseGroup.get(i));
					}
					else
					{
						allDoses = false;
					}
				}
				if (Det.DECANT.equals(s.getDetector()))
				{
					boolean ok = allDoses && groups.size() == 1 && groups.contains(doseGroup.get(l.item));
					strict += ok ? 1 : 0;
					lenient += ok ? 1 : 0;
				}
				else
				{
					Set<Integer> dins = d.inputs();
					strict += dins.equals(l.in) && l.outs.contains(l.item) ? 1 : 0;
					Set<Integer> shared = new HashSet<>(dins);
					shared.retainAll(l.in);
					lenient += l.outs.contains(l.item) && !shared.isEmpty() ? 1 : 0;
				}
			}
			tot[0] += sales;
			tot[1] += fired;
			tot[2] += strict;
			tot[3] += lenient;
			if (sales > 0)
			{
				p("| acc%d | %,d | | %,d (%s) | %s | %s |", n, sales, fired, pct(fired, sales), pct(strict, fired), pct(lenient, fired));
			}
		}
		p("| all | %,d | | %,d (%s) | %s | %s |", tot[0], tot[1], pct(tot[1], tot[0]), pct(tot[2], tot[1]), pct(tot[3], tot[1]));
		// unlabeled candidates
		Set<String> labeled = new HashSet<>();
		labels.values().forEach(ls -> ls.forEach(l -> labeled.add(l.uuid + "|" + l.item)));
		long count = 0, value = 0;
		Map<String, Long> byRecipe = new TreeMap<>();
		for (Suggestion s : v.getSuggestions())
		{
			if ((Det.RECIPE.equals(s.getDetector()) || Det.DECANT.equals(s.getDetector()))
				&& !labeled.contains(s.getRecord().getAnchors().get(0) + "|" + s.getItemId()))
			{
				count++;
				value += s.getStake();
				byRecipe.merge(s.getGroup(), s.getStake(), Long::sum);
			}
		}
		p("%nUnlabeled recipe/decant suggestions: %,d (%s sale value). Top recipes by value:", count, gp(value));
		byRecipe.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed()).limit(8)
			.forEach(e -> p("- %s: %s", e.getKey(), gp(e.getValue())));
	}

	private static Set<Integer> union(Set<Integer> a, Set<Integer> b)
	{
		Set<Integer> s = new HashSet<>(a);
		s.addAll(b);
		return s;
	}

	/** The input items of a recipe suggestion's guess (tree leaves). */
	static final class DecisionRecordView
	{
		final Suggestion s;

		DecisionRecordView(Suggestion s)
		{
			this.s = s;
		}

		Set<Integer> inputs()
		{
			Set<Integer> out = new HashSet<>();
			if (s.getRecord().getGuess() != null)
			{
				collect(s.getRecord().getGuess().getTree(), out, true);
			}
			out.removeIf(i -> i == 995 || (i >= 554 && i <= 557));
			return out;
		}

		private static void collect(RecipeNode n, Set<Integer> out, boolean root)
		{
			if (n == null)
			{
				return;
			}
			if (!root && n.getChildren().isEmpty())
			{
				out.add(n.getItemId());
			}
			for (RecipeNode c : n.getChildren())
			{
				collect(c, out, false);
			}
		}
	}

	// ------------------------------------------------------------------ feeding

	static final class Line
	{
		final LedgerRecord record;
		final long arrivedAt;

		Line(LedgerRecord record, long arrivedAt)
		{
			this.record = record;
			this.arrivedAt = arrivedAt;
		}
	}

	/** One trade line + one fill per trade, legacy time range; slot -1 orders are GE-history imports. */
	static List<Line> lines(List<Trade> trades, Map<String, Integer> slots, long cutover)
	{
		List<Trade> sorted = trades.stream().filter(t -> t.getFilledQty() > 0)
			.sorted(Comparator.comparingLong(Trade::getUpdatedAt).thenComparing(t -> t.isBuy() ? 0 : 1).thenComparing(Trade::getId))
			.collect(Collectors.toList());
		List<Line> out = new ArrayList<>();
		for (Trade t : sorted)
		{
			boolean legacy = t.getUpdatedAt() < cutover;
			Integer slot = slots.get(t.getId());
			TradeRecord tr = TradeRecord.builder().id(t.getId()).account(t.getAccountId()).itemId(t.getItemId()).buy(t.isBuy())
				.slot(slot != null && slot >= 0 && slot < 8 ? slot : null).source(slot != null && slot == -1 ? "import" : null)
				.totalQty(Math.max(t.getTotalQty(), t.getFilledQty())).filledQty(t.getFilledQty()).spent(t.getSpent())
				.state(TradeState.fromWire(t.getState())).createdAt(t.getCreatedAt()).updatedAt(t.getUpdatedAt())
				.excluded(t.isExcluded()).deleted(t.isDeleted()).build();
			long a0 = legacy ? Math.min(t.getCreatedAt() > 0 ? t.getCreatedAt() : t.getUpdatedAt(), t.getUpdatedAt()) : t.getUpdatedAt();
			FillRecord f = FillRecord.builder().tradeId(t.getId()).seq(0).account(t.getAccountId()).itemId(t.getItemId()).buy(t.isBuy())
				.qty(t.getFilledQty()).spent(t.getSpent()).atMin(a0).atMax(t.getUpdatedAt())
				.quality(legacy ? Quality.LEGACY : Quality.LIVE).build();
			out.add(new Line(tr, t.getUpdatedAt()));
			out.add(new Line(f, t.getUpdatedAt()));
		}
		return out;
	}

	/** Journals day by day at each day's end (in order: no late data). */
	static void feed(LedgerEngine e, AtomicLong clock, String account, List<Line> lines)
	{
		List<LedgerRecord> day = new ArrayList<>();
		long dayEnd = Long.MIN_VALUE;
		for (Line x : lines)
		{
			if (x.arrivedAt >= dayEnd)
			{
				if (!day.isEmpty())
				{
					e.append(account, day).join();
					day.clear();
				}
				dayEnd = (Math.floorDiv(x.arrivedAt, DAY) + 1) * DAY;
				clock.set(Math.max(clock.get(), dayEnd - 1));
			}
			day.add(x.record);
		}
		if (!day.isEmpty())
		{
			e.append(account, day).join();
		}
	}

	private static String anon(Map<String, String> ids, String name)
	{
		int i = new ArrayList<>(ids.keySet()).indexOf(name);
		return "acc" + (i + 1);
	}

	static String gp(long v)
	{
		return com.flippingutilities.v2.ui.UiFormat.gp(v);
	}

	static String pct(long a, long b)
	{
		return b == 0 ? "-" : String.format("%.1f%%", 100.0 * a / b);
	}

	static long ms(long t0)
	{
		return (System.nanoTime() - t0) / 1_000_000;
	}

	static long used()
	{
		Runtime r = Runtime.getRuntime();
		return r.totalMemory() - r.freeMemory();
	}
}
