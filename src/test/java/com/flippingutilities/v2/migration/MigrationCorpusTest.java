package com.flippingutilities.v2.migration;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.v2.ledger.IdSource;
import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.PriceSource;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Definition of done, corpus part: every real file converts in every mode with the invariants passing (a plain
 * ledger replaying the whole journal, and a rebuild from the journal alone giving the engine's numbers) and the v1
 * file byte-identical. Hybrid keeps v1's all-time number exactly. Skipped without the corpus.
 */
@Category(SlowTests.class)
public class MigrationCorpusTest
{
	static final long CUTOVER = 1_797_000_000_000L; // 2026-12-14
	/**
	 * Recalculated all-time profit and missing-buy units of each corpus account (docs/v2/recalc-gap.md): 1.x recipe
	 * flips imported on their exact buys. Of two recipe flips that could be made at the same moment the one with the lower id gets the
	 * lot, and ids are made from the account's: under another account id than this test's a file can total a little more or less. Before that import Novitas recalculated to 4,078,488,945 (v1 25,542,626,410).
	 */
	static final Map<String, long[]> RECALC = new HashMap<>();

	static
	{
		RECALC.put("Novitas", new long[]{29_288_833_245L, 2_625_249L});
		RECALC.put("TakinaInoue", new long[]{1_615_117_202L, 1_064_248L});
		RECALC.put("A big flip", new long[]{596_996_323L, 5_501_470L});
		RECALC.put("Pak hem", new long[]{0L, 2_232_018_397L});
	}

	@Test
	public void everyFileEveryMode() throws Exception
	{
		MigrationCorpus.assumePresent();
		String only = System.getProperty("w3.only", System.getenv("W3_ONLY"));
		List<String> names = new java.util.ArrayList<>(MigrationCorpus.ACCOUNTS);
		Collections.reverse(names); // small files first, Novitas last
		for (String name : names)
		{
			if (only != null && !only.equals(name))
			{
				continue;
			}
			for (MigrationMode mode : MigrationMode.values())
			{
				run(name, mode);
			}
		}
	}

	/**
	 * Answers at upgrade time (W4): each corpus file recalculated with "used up", then "keep as stock", for the items
	 * bought over a year ago never sold. Same invariants as every upgrade (the kept derivation == the journal alone, no
	 * repair, one plain ledger's profit), and what the answer adds to the upgrade is printed.
	 */
	/** The upgrade-time answer's own time, on any corpus file (Novitas, used up: ~4.6 s alone; 35 to 59 s before). */
	static final long OLD_STOCK_CAP_MS = 10_000;

	@Test
	public void everyFileWithTheOldStockAnswer() throws Exception
	{
		MigrationCorpus.assumePresent();
		String only = System.getProperty("w3.only", System.getenv("W3_ONLY"));
		List<String> names = new java.util.ArrayList<>(MigrationCorpus.ACCOUNTS);
		Collections.reverse(names);
		for (String name : names)
		{
			if (only != null && !only.equals(name))
			{
				continue;
			}
			for (OldStock.Answer a : new OldStock.Answer[]{OldStock.Answer.USED, OldStock.Answer.KEEP, OldStock.Answer.CLOSE})
			{
				Map<String, Long> out = run(MigrationCorpus.rootWith(name), name, MigrationMode.RECALC, a);
				long[] pinned = RECALC.get(name);
				if ((a == OldStock.Answer.KEEP || a == OldStock.Answer.CLOSE) && pinned != null)
				{
					assertEquals(name + ": " + a + " changes no profit", pinned[0], (long) out.get("v2"));
				}
				if (a == OldStock.Answer.USED && pinned != null)
				{
					assertTrue(name + ": used up is a loss", out.get("v2") <= pinned[0]);
				}
				// written on each component's ledger as the first derivation replays it (no second read or replay): a few
				// seconds even on the largest history, where it answers 1,411 items (~4.6 s for used up, ~0.7 s for keep,
				// measured by the engine from the first item asked to the last line journaled)
				assertTrue(name + " " + a + ": the answer adds a few seconds to the upgrade: " + out.get("oldStockMs") + " ms",
					out.get("oldStockMs") <= OLD_STOCK_CAP_MS);
			}
		}
	}

	/**
	 * The fuzz part: generated 1.x files with every quirk the generator knows (duplicates, partial offers, cancels,
	 * recipe flips, stale data...) convert in every mode under the same invariants. No corpus needed.
	 */
	@Test
	public void fuzzFilesEveryMode() throws Exception
	{
		int files = Integer.getInteger("w3.fuzz", 24);
		for (int seed = 1; seed <= files; seed++)
		{
			com.flippingutilities.v2.fixtures.V1FuzzGenerator.Result r =
				com.flippingutilities.v2.fixtures.V1FuzzGenerator.generate(seed, 40 + seed * 17);
			for (MigrationMode mode : MigrationMode.values())
			{
				Path root = Files.createTempDirectory("w3-fuzz-");
				String name = "Fuzz" + seed;
				Files.write(root.resolve(name + ".json"), r.json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
				run(root, name, mode);
			}
		}
	}

	static Map<String, Long> run(String name, MigrationMode mode) throws Exception
	{
		return run(MigrationCorpus.rootWith(name), name, mode);
	}

	static Map<String, Long> run(Path root, String name, MigrationMode mode) throws Exception
	{
		return run(root, name, mode, OldStock.Answer.LATER);
	}

	static Map<String, Long> run(Path root, String name, MigrationMode mode, OldStock.Answer oldStock) throws Exception
	{
		Path v1 = root.resolve(name + ".json");
		byte[] before = sha(v1);
		long mtime = Files.getLastModifiedTime(v1).toMillis();
		String hash = Long.toUnsignedString(name.hashCode() * 1_000_003L + 77);
		Map<String, Long> out = new HashMap<>();
		try (ProfileStore profile = new ProfileStore(MigrationCorpus.fp(root), StoreOptions.defaults()))
		{
			Migrator.Baseline base = Migrator.baseline(profile, name + ".json", RuneLiteAPI.GSON);
			V1Baseline.Result b = base.getResult();
			Map<Integer, MigrationBuild.CarryIn> carry = new HashMap<>();
			if (mode != MigrationMode.RECALC)
			{
				// tick the first unsold item, the way a user would carry in one holding
				b.getUnsold().keySet().stream().findFirst()
					.ifPresent(it -> carry.put(it, new MigrationBuild.CarryIn(b.unsoldQty(it), Pool.MERCH)));
			}
			Migrator.Outcome o = Migrator.migrate(profile, name + ".json", hash, name, "osrs", mode, carry, CUTOVER,
				RuneLiteAPI.GSON, base, false, null, true, oldStock);
			com.google.gson.JsonObject mig = profile.account(hash).state().section("migration");
			long oldItems = mig.has(Migrator.OLD_STOCK_ITEMS) ? mig.get(Migrator.OLD_STOCK_ITEMS).getAsLong() : 0;
			long oldMs = mig.has(Migrator.OLD_STOCK_MS) ? mig.get(Migrator.OLD_STOCK_MS).getAsLong() : 0;
			out.put("oldStockItems", oldItems);
			out.put("oldStockMs", oldMs);
			assertEquals(name + " " + mode + ": nothing invalid", 0, o.build.invalid);

			JournalLedgerStore store = new JournalLedgerStore(profile);
			boolean derived = store.loadDerived(hash).isPresent();
			// the journal alone (the derived state hidden): a rebuild adopts every stored transaction where it was filed
			LedgerEngine alone = new LedgerEngine(withoutDerived(store), LedgerEngine.Options.builder().inline(true).build());
			alone.open().join();
			assertEquals(name + " " + mode + ": open from the journal alone repairs", 0, alone.stats.repairs);
			String alonePositions = positions(alone);
			long aloneProfit = alone.totals(0, Long.MAX_VALUE, Collections.singleton(hash)).join().getTotal().getProfit();
			alone.close();

			long t0 = System.currentTimeMillis();
			LedgerEngine engine = new LedgerEngine(store, LedgerEngine.Options.builder().inline(true).build());
			engine.open().join();
			long openMs = System.currentTimeMillis() - t0;
			// the upgrade keeps its first derivation's state under the repartitioned positions: this open adopts it
			assertTrue(name + " " + mode + ": derived state kept by the conversion", mode == MigrationMode.FRESH || derived);
			if (derived)
			{
				assertEquals(name + " " + mode + ": first open derives nothing again", 0, engine.stats.rebuiltAccounts);
				assertEquals(name + " " + mode + ": first open component builds", 0, engine.stats.componentBuilds);
			}
			assertEquals(name + " " + mode + ": first open repairs", 0, engine.stats.repairs);
			assertEquals(name + " " + mode + ": kept state == the journal alone", alonePositions, positions(engine));
			assertEquals(name + " " + mode + ": kept totals == the journal alone", aloneProfit,
				(long) engine.totals(0, Long.MAX_VALUE, Collections.singleton(hash)).join().getTotal().getProfit());
			long skipped = engine.stats.skippedChoices;
			long v2 = engine.totals(0, Long.MAX_VALUE, Collections.singleton(hash)).join().getTotal().getProfit();
			if (mode == MigrationMode.RECALC && oldStock == OldStock.Answer.LATER)
			{
				// the wizard's old-stock row, as the dry run computes it (recipe parts of products sold without a buy left out)
				OldStock.Summary s = oldStockRow(engine, hash);
				if (s != null)
				{
					System.out.printf("old stock %-12s group %,d items, %,d units, cost %,d (used up %s against all time %,d);"
							+ " recipe parts left out: %,d items, %,d units, cost %,d%n", name, s.getItems(), s.getQty(), s.getCost(),
						s.usedUpOutOfScale(v2) ? "not offered" : "offered", v2, s.getPartsItems(), s.getPartsQty(), s.getPartsCost());
					out.put("oldStockCost", s.getCost());
				}
			}
			engine.close();

			// a plain ledger replaying the whole journal in arrival order: invariants and the same profit
			Ledger plain = new Ledger(Ledger.DAY_MS, IdSource.random(), PriceSource.NONE);
			AccountStore acct = profile.account(hash);
			long[] lines = {0};
			long[] refused = {0};
			acct.loadAll(e ->
			{
				LedgerRecord r = e.getRecord();
				if (!(r instanceof com.flippingutilities.v2.model.TransactionRecord
					&& ((com.flippingutilities.v2.model.TransactionRecord) r).getMethod() != com.flippingutilities.v2.model.Method.LEGACY)
					&& !(r instanceof com.flippingutilities.v2.model.VoidRecord))
				{
					try
					{
						plain.apply(hash, r, e.getArrivedAt());
					}
					catch (com.flippingutilities.v2.ledger.LedgerException ex)
					{
						refused[0]++; // the engine skips the same choices (stats.skippedChoices)
					}
				}
				lines[0]++;
			});
			List<String> problems = plain.checkInvariants();
			assertTrue(name + " " + mode + " invariants: " + problems, problems.isEmpty());
			assertEquals(name + " " + mode + ": engine == one plain ledger", plain.profit(), v2);

			// reopen from the saved derived state: no repairs
			LedgerEngine again = new LedgerEngine(store, LedgerEngine.Options.builder().inline(true).build());
			again.open().join();
			assertEquals(name + " " + mode + ": reopen repairs", 0, again.stats.repairs);
			again.close();

			long[] pinned = RECALC.get(name);
			if (mode == MigrationMode.RECALC && pinned != null && !name.startsWith("Fuzz") && oldStock == OldStock.Answer.LATER)
			{
				assertEquals(name + ": recalculated all time", pinned[0], v2);
				long missing = 0;
				for (Ledger.OpenUnits u : plain.unfunded())
				{
					missing += u.to - u.from;
				}
				System.out.printf("recalc %s: missing buys %,d units%n", name, missing);
				if (pinned[1] >= 0)
				{
					assertEquals(name + ": missing-buy units", pinned[1], missing);
				}
			}
			if (mode == MigrationMode.HYBRID)
			{
				assertEquals(name + ": hybrid all time == v1 header + carried-in sales after the cutover (none)",
					b.getAllTime(), v2);
			}
			System.out.printf("migrate %-12s %-11s v1 %,18d  v2 %,18d  build %s  convert+build %,d ms, engine open %,d ms,"
					+ " %,d journal lines, refused choices %d (engine %d)%s%n", name, mode.wire(), b.getAllTime(), v2, summary(o.build), o.millis, openMs, lines[0], refused[0], skipped,
				oldStock == OldStock.Answer.LATER ? "" : String.format(", old stock %s: %,d items in %,d ms", oldStock, oldItems, oldMs));
			out.put("v1", b.getAllTime());
			out.put("v2", v2);
			out.put("millis", o.millis);
		}
		assertTrue(name + " " + mode + ": v1 file byte-identical", MessageDigest.isEqual(before, sha(v1)));
		assertEquals(name + " " + mode + ": v1 mtime unchanged", mtime, Files.getLastModifiedTime(v1).toMillis());
		return out;
	}

	static String summary(MigrationBuild.Summary s)
	{
		return "lf=" + s.legacyFlips + "(" + s.legacyNumbersOnly + " no legs) lr=" + s.legacyRecipes + " rd=" + s.recipeDecisions
			+ " rskip=" + s.recipeFlipsSkipped + " rdrop=" + s.recipeOutputsDropped + " rfifo=" + s.recipeFifoUnits
			+ " rcycle=" + s.recipeCycleUnits + " redir=" + s.redirectedImports + " lp=" + s.legacyProfit + " closes=" + s.closes + " moves=" + s.moves;
	}

	static byte[] sha(Path p) throws Exception
	{
		return MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p));
	}

	/** A store whose derived state is never found and never saved (an open from the journal alone). */
	static com.flippingutilities.v2.ledger.LedgerStore withoutDerived(com.flippingutilities.v2.ledger.LedgerStore s)
	{
		return (com.flippingutilities.v2.ledger.LedgerStore) java.lang.reflect.Proxy.newProxyInstance(
			MigrationCorpusTest.class.getClassLoader(), new Class<?>[]{com.flippingutilities.v2.ledger.LedgerStore.class},
			(p, m, a) ->
			{
				if (m.getName().equals("loadDerived"))
				{
					return java.util.Optional.empty();
				}
				if (m.getName().equals("saveDerived"))
				{
					return null;
				}
				try
				{
					return m.invoke(s, a);
				}
				catch (java.lang.reflect.InvocationTargetException e)
				{
					throw e.getCause();
				}
			});
	}

	/** Every open position (held, cost, unknown-cost units, lots) of an engine's snapshot. */
	static final com.flippingutilities.v2.recipes.RecipeCatalog CATALOG =
		com.flippingutilities.v2.recipes.RecipeCatalogService.loadBundled(RuneLiteAPI.GSON);

	/** The wizard's old-stock row on a recalculated account, as {@code V2Runtime.preview} computes it. */
	static OldStock.Summary oldStockRow(LedgerEngine e, String hash)
	{
		Map<Integer, Long> missing = new HashMap<>();
		e.totals(0, Long.MAX_VALUE, Collections.singleton(hash)).join().getByItem().forEach((item, r) -> {
			if (r.getMissingQty() > 0)
			{
				missing.put(item, r.getMissingQty());
			}
		});
		return OldStock.summary(e.snapshot(), hash, System.currentTimeMillis(), OldStock.reserved(missing, CATALOG));
	}

	static String positions(LedgerEngine e)
	{
		StringBuilder sb = new StringBuilder();
		e.snapshot().getPositions().forEach((acct, items) -> items.forEach((item, p) ->
		{
			sb.append(acct).append('#').append(item).append(' ').append(p.getHeldQty()).append(' ').append(p.getCostTotal())
				.append(' ').append(p.getUnknownCostQty()).append(' ').append(p.getByPool());
			for (Ledger.OpenUnits u : p.getOpenLots())
			{
				sb.append(' ').append(u);
			}
			sb.append('\n');
		}));
		return sb.toString();
	}
}
