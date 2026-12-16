package com.flippingutilities.v2.migration;

import com.flippingutilities.v2.ledger.IdSource;
import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerException;
import com.flippingutilities.v2.ledger.PriceSource;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;
import static com.flippingutilities.v2.migration.V1Json.DAY;
import static com.flippingutilities.v2.migration.V1Json.T0;
import static com.flippingutilities.v2.migration.V1Json.parts;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * How a recalculation imports 1.x recipe flips (docs/v2/recalc-gap.md): each flip becomes recipe decisions on its
 * exact buys, so the engine's recipe transactions use the units v1 recorded and make v1's profit for the flip.
 * Before tax existed (2020), so v1's and 2.0's numbers compare exactly.
 */
public class RecipeImportTest
{
	static final int HERB = 257, VIAL = 227, POT = 99, SET = 12873, HELM = 4716, BODY = 4720, LEGS = 4722;
	static final String KEY = "227:1,257:1|99:1";

	static final class Run
	{
		V1Baseline.Result v1;
		MigrationBuild.Summary build;
		Ledger plain;
		long engineTotal;
		long repairs;
		long refused;
		final List<DecisionRecord> decisions = new ArrayList<>();

		List<TransactionRecord> recipes()
		{
			List<TransactionRecord> out = new ArrayList<>();
			for (TransactionRecord x : plain.transactions())
			{
				if (x.getType() == TxKind.RECIPE)
				{
					out.add(x);
				}
			}
			return out;
		}

		long profit(TxKind kind)
		{
			long p = 0;
			for (TransactionRecord x : plain.transactions())
			{
				if (x.getType() == kind && x.getProfit() != null)
				{
					p += x.getProfit();
				}
			}
			return p;
		}
	}

	static Run run(V1Json file) throws Exception
	{
		Path root = Files.createTempDirectory("recipe-import-");
		Files.write(root.resolve("Acc.json"), file.json().getBytes(StandardCharsets.UTF_8));
		String hash = "4242";
		Run out = new Run();
		try (ProfileStore profile = new ProfileStore(MigrationCorpus.fp(root), StoreOptions.defaults()))
		{
			Migrator.Baseline base = Migrator.baseline(profile, "Acc.json", RuneLiteAPI.GSON);
			out.v1 = base.getResult();
			Migrator.Outcome o = Migrator.migrate(profile, "Acc.json", hash, "Acc", "osrs", MigrationMode.RECALC,
				Collections.emptyMap(), T0 + 100 * DAY, RuneLiteAPI.GSON, base, false);
			out.build = o.build;
			out.plain = new Ledger(Ledger.DAY_MS, IdSource.random(), PriceSource.NONE);
			profile.account(hash).loadAll(e ->
			{
				LedgerRecord r = e.getRecord();
				if (r instanceof DecisionRecord)
				{
					out.decisions.add((DecisionRecord) r);
				}
				if (!(r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() != Method.LEGACY)
					&& !(r instanceof VoidRecord))
				{
					try
					{
						out.plain.apply(hash, r, e.getArrivedAt());
					}
					catch (LedgerException ex)
					{
						out.refused++;
					}
				}
			});
			assertTrue(out.plain.checkInvariants().toString(), out.plain.checkInvariants().isEmpty());
			LedgerEngine engine = new LedgerEngine(new JournalLedgerStore(profile), LedgerEngine.Options.builder().inline(true).build());
			engine.open().join();
			out.repairs = engine.stats.repairs;
			out.engineTotal = engine.totals(0, Long.MAX_VALUE, Collections.singleton(hash)).join().getTotal().getProfit();
			engine.close();
		}
		assertEquals("refused choices", 0, out.refused);
		assertEquals("repairs on the engine's first open", 0, out.repairs);
		assertEquals("engine == one plain ledger", out.plain.profit(), out.engineTotal);
		return out;
	}

	static long units(TransactionRecord x, String tradeId)
	{
		long n = 0;
		for (Leg l : x.getInputs())
		{
			if (l.getRef().equals("f:" + tradeId + ":0"))
			{
				n += l.getTo() - l.getFrom();
			}
		}
		return n;
	}

	/**
	 * The Torva case: the recipe used the buys v1 recorded (cheap, recent), not the oldest open lots of the ingredient
	 * (expensive, years earlier). Before, the decision's ingredient nodes took FIFO lots and the recipe lost money.
	 */
	@Test
	public void aRecipeUsesTheBuysV1Recorded() throws Exception
	{
		V1Json f = new V1Json()
			.offer("old-herbs", HERB, true, 10, 9_000, T0)
			.offer("new-herbs", HERB, true, 10, 5_000, T0 + 10 * DAY)
			.offer("vials", VIAL, true, 10, 5, T0 + 10 * DAY)
			.offer("pots", POT, false, 10, 7_000, T0 + 11 * DAY)
			.recipeFlip(KEY, T0 + 11 * DAY, 0, parts(HERB, "new-herbs", 10, VIAL, "vials", 10), parts(POT, "pots", 10));
		Run r = run(f);
		assertEquals(70_000 - 50_000 - 50, r.v1.getRecipeProfit());
		assertEquals(1, r.recipes().size());
		TransactionRecord x = r.recipes().get(0);
		assertEquals(10, units(x, "new-herbs"));
		assertEquals(0, units(x, "old-herbs"));
		assertEquals(10, units(x, "vials"));
		assertEquals(r.v1.getRecipeProfit(), (long) x.getProfit());
		assertEquals(r.v1.getAllTime(), r.engineTotal);
		// the old herbs are still held, as in v1
		long held = 0;
		for (Ledger.OpenUnits u : r.plain.openLots())
		{
			held += u.itemId == HERB ? u.to - u.from : 0;
		}
		assertEquals(10, held);
	}

	/** Two flips share one buy, the rest of it is sold as is: each recipe takes only the units v1 consumed. */
	@Test
	public void flipsSharingABuyTakeOnlyTheirUnits() throws Exception
	{
		V1Json f = new V1Json()
			.offer("herbs", HERB, true, 10, 5_000, T0)
			.offer("vials", VIAL, true, 7, 5, T0)
			.offer("pots-a", POT, false, 3, 7_000, T0 + DAY)
			.offer("pots-b", POT, false, 4, 7_100, T0 + 2 * DAY)
			.offer("herbs-sold", HERB, false, 3, 6_000, T0 + 3 * DAY)
			.recipeFlip(KEY, T0 + DAY, 0, parts(HERB, "herbs", 3, VIAL, "vials", 3), parts(POT, "pots-a", 3))
			.recipeFlip(KEY, T0 + 2 * DAY, 0, parts(HERB, "herbs", 4, VIAL, "vials", 4), parts(POT, "pots-b", 4));
		Run r = run(f);
		assertEquals(2, r.recipes().size());
		long herbs = 0;
		for (TransactionRecord x : r.recipes())
		{
			herbs += units(x, "herbs");
			assertEquals(x.getOutputs().get(0).qty(), units(x, "herbs"));
		}
		assertEquals(7, herbs);
		assertEquals(r.v1.getRecipeProfit(), r.profit(TxKind.RECIPE));
		assertEquals(3 * 1_000, r.profit(TxKind.FLIP)); // the 3 herbs left, sold at 6,000 against 5,000
		assertEquals(r.v1.getAllTime(), r.engineTotal);
	}

	/**
	 * v1 consumed a GE-history import that repeats an order the plugin tracked; the converter keeps the tracked one
	 * only, so the recipe names it (before: the ingredient was missing and came from older lots).
	 */
	@Test
	public void aRecipeOnAGeHistoryImportUsesTheTrackedOrder() throws Exception
	{
		V1Json f = new V1Json()
			.offer("old-herbs", HERB, true, 10, 9_000, T0)
			.offer("tracked", HERB, true, 10, 5_000, T0 + 10 * DAY)
			.geImport("import", HERB, true, 10, 5_000, T0 + 10 * DAY + 60_000)
			.offer("vials", VIAL, true, 10, 5, T0 + 10 * DAY)
			.offer("pots", POT, false, 10, 7_000, T0 + 11 * DAY)
			.recipeFlip(KEY, T0 + 11 * DAY, 0, parts(HERB, "import", 10, VIAL, "vials", 10), parts(POT, "pots", 10));
		Run r = run(f);
		assertEquals(1, r.build.redirectedImports);
		assertEquals(0, r.build.recipeFifoUnits);
		TransactionRecord x = r.recipes().get(0);
		assertEquals(10, units(x, "tracked"));
		assertEquals(70_000 - 50_000 - 50, (long) x.getProfit());
	}

	/** v1 doesn't check time: ingredients bought after the sale still make the recipe (journaled after them). */
	@Test
	public void ingredientsBoughtAfterTheSale() throws Exception
	{
		V1Json f = new V1Json()
			.offer("pots", POT, false, 10, 7_000, T0)
			.offer("herbs", HERB, true, 10, 5_000, T0 + DAY)
			.offer("vials", VIAL, true, 10, 5, T0 + 2 * DAY)
			.recipeFlip(KEY, T0 + 2 * DAY, 0, parts(HERB, "herbs", 10, VIAL, "vials", 10), parts(POT, "pots", 10));
		Run r = run(f);
		assertEquals(1, r.recipes().size());
		assertEquals(r.v1.getRecipeProfit(), (long) r.recipes().get(0).getProfit());
		assertEquals(r.v1.getAllTime(), r.engineTotal);
	}

	/** One flip sold in two offers: two decisions, the buys shared out by units (6 + 4), coins too. */
	@Test
	public void aFlipSoldInSeveralOffers() throws Exception
	{
		V1Json f = new V1Json()
			.offer("herbs-1", HERB, true, 5, 5_000, T0)
			.offer("herbs-2", HERB, true, 5, 5_200, T0)
			.offer("vials", VIAL, true, 10, 5, T0)
			.offer("pots-1", POT, false, 6, 7_000, T0 + DAY)
			.offer("pots-2", POT, false, 4, 7_300, T0 + DAY)
			.recipeFlip(KEY, T0 + DAY, 1_000, parts(HERB, "herbs-1", 5, HERB, "herbs-2", 5, VIAL, "vials", 10),
				parts(POT, "pots-1", 6, POT, "pots-2", 4));
		Run r = run(f);
		assertEquals(2, r.decisions.size());
		List<TransactionRecord> xs = r.recipes();
		assertEquals(2, xs.size());
		for (TransactionRecord x : xs)
		{
			long sold = x.getOutputs().get(0).qty();
			assertEquals(sold, units(x, "herbs-1") + units(x, "herbs-2"));
			assertEquals(sold, units(x, "vials"));
		}
		assertEquals(r.v1.getRecipeProfit(), r.profit(TxKind.RECIPE));
		assertEquals(r.v1.getAllTime(), r.engineTotal);
	}

	/**
	 * A set taken apart and its pieces sold: one decision on the main sale with the other pieces as co-products, filed
	 * under every piece (before: a rebuild of a piece missed the decision making its lot and repaired the journal).
	 */
	@Test
	public void aSetTakenApartFilesItsCoProducts() throws Exception
	{
		V1Json f = new V1Json()
			.offer("set", SET, true, 1, 3_000_000, T0)
			.offer("helm", HELM, false, 1, 800_000, T0 + DAY)
			.offer("body", BODY, false, 1, 1_500_000, T0 + DAY)
			.offer("legs", LEGS, false, 1, 1_000_000, T0 + DAY)
			.recipeFlip("12873:1|4716:1,4720:1,4722:1", T0 + DAY, 0, parts(SET, "set", 1),
				parts(HELM, "helm", 1, BODY, "body", 1, LEGS, "legs", 1));
		Run r = run(f);
		assertEquals(1, r.decisions.size());
		RecipeNode tree = r.decisions.get(0).getTree();
		assertEquals(BODY, tree.getItemId());
		assertEquals(2, tree.getCoProducts().size());
		assertEquals(3_300_000 - 3_000_000, r.v1.getRecipeProfit());
		assertEquals(r.v1.getAllTime(), r.engineTotal);
		int[] tags = new MigrationBuild(MigrationMode.RECALC, r.v1, 0, null).tags(r.decisions.get(0), null);
		for (int item : new int[]{HELM, BODY, LEGS, SET})
		{
			assertTrue(item + " in " + java.util.Arrays.toString(tags), java.util.Arrays.stream(tags).anyMatch(t -> t == item));
		}
	}

	/** The decision names each buy once, with a leaf per buy holding exactly the units consumed from it. */
	@Test
	public void decisionsNameTheExactBuys() throws Exception
	{
		V1Json f = new V1Json()
			.offer("herbs-1", HERB, true, 5, 5_000, T0)
			.offer("herbs-2", HERB, true, 5, 5_200, T0)
			.offer("vials", VIAL, true, 10, 5, T0)
			.offer("pots", POT, false, 8, 7_000, T0 + DAY)
			.recipeFlip(KEY, T0 + DAY, 0, parts(HERB, "herbs-1", 5, HERB, "herbs-2", 3, VIAL, "vials", 8), parts(POT, "pots", 8));
		Run r = run(f);
		DecisionRecord d = r.decisions.get(0);
		assertEquals(DecisionOp.RECIPE, d.getOp());
		assertEquals(3, d.getRefs().size());
		Map<String, Long> byRef = new java.util.HashMap<>();
		for (RecipeNode c : d.getTree().getChildren())
		{
			assertEquals(1, c.getLegs().size());
			byRef.put(d.getRefs().get(c.getLegs().get(0)), c.getQty());
		}
		assertEquals(Long.valueOf(5), byRef.get("f:herbs-1:0"));
		assertEquals(Long.valueOf(3), byRef.get("f:herbs-2:0"));
		assertEquals(Long.valueOf(8), byRef.get("f:vials:0"));
		assertEquals(r.v1.getAllTime(), r.engineTotal);
	}
}
