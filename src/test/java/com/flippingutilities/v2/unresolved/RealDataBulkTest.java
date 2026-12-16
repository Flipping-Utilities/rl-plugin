package com.flippingutilities.v2.unresolved;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.ledger.PriceSource;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.OlderGroup;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.Assume;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Review N5 on the real v1 files (read-only, never committed), each file as its own profile: every bulk button the
 * sidebar offers, on every group, is check-then-apply. "Accept N sure guesses" (inbox) and, for each "Older than 2.0"
 * group, "Use each sure guess", "Use each guess" and every shared answer (leave, Investments, Kept, Used up, Mark as
 * gone…). Each one, applied then undone, must:
 * <ul>
 *   <li>write exactly what its check previewed (and the ledger moves by that much);</li>
 *   <li>add no unknown profit and no missing buy;</li>
 *   <li>undo exactly.</li>
 * </ul>
 * Opt-in:
 * <pre>LEDGER_DATA_DIR=../../../scratch/v2-poc/data LEDGER_CACHE_DIR=../../../scratch/v2-poc/analysis/cache \
 *   LEDGER_OUT=build/w4-bulk.txt ./gradlew unresolvedData --tests '*RealDataBulk*'</pre>
 * Prints aggregates only (no player names, no per-trade rows). {@code LEDGER_FILES=1} limits it to the largest files,
 * {@code LEDGER_SKIP=1} skips the largest ones,
 * {@code LEDGER_BULK_SKIP=LONG_HELD|2} skips groups by key.
 */
public class RealDataBulkTest
{
	/** Group keys to skip, comma-separated (the engine is quadratic in a component's decisions, see w4-unresolved.md). */
	private static final List<String> SKIP_GROUPS = System.getenv("LEDGER_BULK_SKIP") == null ? new ArrayList<>()
		: java.util.Arrays.asList(System.getenv("LEDGER_BULK_SKIP").split(","));
	private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
	private final PrintStream out = new PrintStream(buffer, true);

	private void p(String fmt, Object... args)
	{
		String s = String.format(fmt, args);
		System.out.println(s);
		out.println(s);
	}

	@Test
	public void everyBulkButtonWritesWhatItPreviewed() throws Exception
	{
		String dir = System.getenv("LEDGER_DATA_DIR");
		Assume.assumeTrue("set LEDGER_DATA_DIR", dir != null);
		PriceSource ps = RealDataSureTest.prices();
		List<AccountData> files = RealDataSureTest.filesLargestFirst(dir);
		int max = System.getenv("LEDGER_FILES") == null ? files.size() : Integer.parseInt(System.getenv("LEDGER_FILES"));
		int skip = System.getenv("LEDGER_SKIP") == null ? 0 : Integer.parseInt(System.getenv("LEDGER_SKIP"));
		p("# Every bulk button on the real files (one profile per file, largest first)");
		p("| file | button | group | rows | asked | written | left for a look | refused | preview | ledger moved | missing units | unknown | check+apply | undo exact |");
		p("|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|");
		for (int i = skip; i < Math.min(max, files.size()); i++)
		{
			String acct = String.valueOf(1000000000000000001L + i);
			try (RealDataSureTest.Profile pr = new RealDataSureTest.Profile(acct, files.get(i), ps))
			{
				runFile("acc" + (i + 1), pr);
			}
			files.set(i, null);
		}
		String path = System.getenv("LEDGER_OUT");
		if (path != null)
		{
			Files.write(Paths.get(path), buffer.toByteArray());
		}
	}

	private void runFile(String label, RealDataSureTest.Profile pr)
	{
		UnresolvedService service = pr.service;
		service.fullPass();
		service.checkAll(AccountScope.ALL, false);
		UnresolvedSidebar sidebar = new UnresolvedSidebar(service, pr.engine, UnresolvedSidebar.Options.builder().zone(ZoneOffset.UTC)
			.clock(pr.clock::get).build());
		// the inbox button
		List<Suggestion> inbox = service.sure(AccountScope.ALL, true);
		if (!inbox.isEmpty())
		{
			run(label, pr, "Accept N sure guesses", "inbox", inbox.size(), () -> {
				UnresolvedService.SureBatch b = service.sureBatch(service.sure(AccountScope.ALL, true));
				return service.acceptSure(b != null ? b : service.checkSure(service.sure(AccountScope.ALL, true)), "sure");
			});
		}
		// every Older group's every answer, as the screen lists them (each applied, checked, then undone)
		Map<String, List<String>> buttons = new LinkedHashMap<>();
		for (OlderGroup g : sidebar.older(AccountScope.ALL).getGroups())
		{
			List<String> ids = new ArrayList<>();
			g.getAnswers().forEach(a -> ids.add(a.getId()));
			buttons.put(g.getKey(), ids);
		}
		for (Map.Entry<String, List<String>> e : buttons.entrySet())
		{
			for (String id : e.getValue())
			{
				List<Suggestion> group = sidebar.olderGroup(AccountScope.ALL, e.getKey());
				if (SKIP_GROUPS.contains(e.getKey()))
				{
					p("%s: %s %s skipped (%,d rows, in LEDGER_BULK_SKIP)", label, id, e.getKey(), group.size());
					continue;
				}
				if (group.isEmpty())
				{
					continue;
				}
				run(label, pr, id, e.getKey(), group.size(), () -> {
					if (UnresolvedSidebar.SURE.equals(id))
					{
						List<Suggestion> sure = UnresolvedSidebar.sureOf(group);
						UnresolvedService.SureBatch b = service.sureBatch(sure);
						return service.acceptSure(b != null ? b : service.checkSure(sure), "sure");
					}
					Function<Suggestion, String> pick = UnresolvedSidebar.GUESS.equals(id)
						? s -> UnresolvedSidebar.bulkGuess(s) ? s.getGuessChoice() : null
						: s -> s.choice(id) == null ? null : id;
					return service.bulk(group, pick, id);
				});
			}
		}
		p("%s: %d groups, every button applied and undone", label, buttons.size());
	}

	private void run(String label, RealDataSureTest.Profile pr, String button, String group, int rows,
		java.util.function.Supplier<UnresolvedService.Applied> click)
	{
		LedgerEngine engine = pr.engine;
		String before = RealDataSureTest.state(engine);
		PeriodTotals.Row t0 = RealDataSureTest.totals(engine);
		long ta = System.nanoTime();
		UnresolvedService.Applied a = click.get();
		long applyMs = RealDataUnresolvedTest.ms(ta);
		PeriodTotals.Row t1 = RealDataSureTest.totals(engine);
		System.out.printf("  %s %s %s: %,d rows, check+apply %,d ms, undoing%n", label, button, group, rows, applyMs);
		long tu = System.nanoTime();
		pr.service.undo(a);
		long undoMs = RealDataUnresolvedTest.ms(tu);
		boolean exact = before.equals(RealDataSureTest.state(engine));
		p("| %s | %s | %s | %,d | %,d | %,d | %,d | %,d | %s | %s | %,d -> %,d | %,d -> %,d | %,d ms | %s (%,d ms) |", label, button, group, rows,
			a.getAsked(), a.getSuggestions(), a.getNeedsLook(), a.getFailed(), RealDataUnresolvedTest.gp(a.getPreviewed()),
			RealDataUnresolvedTest.gp(t1.getProfit() - t0.getProfit()), t0.getMissingQty(), t1.getMissingQty(), t0.getUnknownCount(),
			t1.getUnknownCount(), applyMs, exact ? "yes" : "NO", undoMs);
		String what = label + " " + button + " " + group;
		assertEquals(what + ": nothing refused at apply time (the ledger didn't change)", 0, a.getFailed());
		assertEquals(what + ": written = previewed", a.getPreviewed(), a.getProfitDelta());
		assertEquals(what + ": the ledger moved by the preview", a.getPreviewed(), t1.getProfit() - t0.getProfit());
		assertTrue(what + ": no new missing buy", t1.getMissingQty() <= t0.getMissingQty());
		assertTrue(what + ": no new unknown profit", t1.getUnknownCount() <= t0.getUnknownCount());
		assertTrue(what + ": undo is exact", exact);
	}
}
