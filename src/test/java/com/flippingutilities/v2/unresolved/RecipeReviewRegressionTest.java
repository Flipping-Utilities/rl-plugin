package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.RecordValidator;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.recipes.CatalogRecipe;
import com.flippingutilities.v2.recipes.RecipeCatalog;
import com.flippingutilities.v2.ui.model.AccountScope;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.A;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.D;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.H;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.T;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Regression tests for the recipe findings of the v2.0 correctness review (scratch/v2-poc/REVIEW-V2-CODE.md: M22 set and
 * dismantle co-products, M23 catalog validation, the reversed Arcane sigil recipe). Each started as the reviewer's probe.
 */
public class RecipeReviewRegressionTest
{
	static final int DHAROK_SET = 12877, HELM = 4716, BODY = 4720, LEGS = 4722, AXE = 4718;

	static long held(UnresolvedKit k, int item)
	{
		LedgerPosition p = k.engine.snapshot().position(A, item);
		return p == null ? 0 : p.getHeldQty();
	}

	static PeriodTotals.Row totals(UnresolvedKit k)
	{
		return k.engine.totals(0, LedgerEngine.MAX_TOTALS_MS, null).join().getTotal();
	}

	// ------------------------------------------------------------------ M22

	/**
	 * M22: a set bought and its 4 pieces sold one by one. Accepting the sure guesses breaks the set once: the first
	 * piece's recipe makes the other 3 pieces as craft lots of their own items, which pay their sales. No phantom
	 * helms, nothing left missing, profit = the 4 sales - tax - the set.
	 */
	@Test
	public void setBreakMakesEveryPiece()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, DHAROK_SET, 1, 4_000_000L, T);
		k.sell(A, HELM, 1, 1_000_000L, T + D);
		k.sell(A, BODY, 1, 1_200_000L, T + D + H);
		k.sell(A, LEGS, 1, 1_100_000L, T + D + 2 * H);
		k.sell(A, AXE, 1, 900_000L, T + D + 3 * H);
		k.scan();
		List<Suggestion> sure = k.service.sure(AccountScope.ALL, true);
		assertEquals(4, sure.size());
		PeriodTotals.Row t0 = totals(k);
		UnresolvedService.SureBatch b = k.service.checkSure(sure);
		assertEquals("the first piece breaks the set", 1, b.getAccepted().size());
		UnresolvedService.Applied a = k.service.acceptSure(b, "sure");
		PeriodTotals.Row t1 = totals(k);
		assertEquals(b.getProfitDelta(), t1.getProfit() - t0.getProfit());
		assertEquals("every piece's sale is paired", 0, t1.getMissingQty());
		assertEquals("no unknown profit", 0, t1.getUnknownCount());
		for (int piece : new int[]{HELM, BODY, LEGS, AXE, DHAROK_SET})
		{
			assertEquals("nothing held of " + piece, 0, held(k, piece));
		}
		long tax = t1.getTax();
		assertEquals(4_200_000L - tax - 4_000_000L, t1.getProfit());
		assertEquals(1, a.getSuggestions());
		k.scan();
		assertTrue("the other pieces aren't asked any more", k.service.view().getSuggestions().isEmpty());
	}

	/** M22: a two-output dismantle (Toxic staff (u) -> magic fang + Staff of the dead): the other part is held, not a phantom fang. */
	@Test
	public void dismantleKeepsTheOtherPart()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 12902, 1, 9_000_000L, T);
		k.sell(A, 12932, 1, 8_000_000L, T + D);
		k.scan();
		Suggestion s = null;
		for (Suggestion x : k.service.view().getSuggestions())
		{
			if (x.getItemId() == 12932 && Det.RECIPE.equals(x.getDetector()))
			{
				s = x;
			}
		}
		assertNotNull(s);
		k.service.accept(s.getKey(), s.getGuessChoice(), null, false, false);
		assertEquals("no phantom fang", 0, held(k, 12932));
		assertTrue("the other part is held", held(k, 11791) + held(k, 12934) > 0);
		assertEquals(0, totals(k).getMissingQty());
	}

	/** M22: co-products round-trip through the codec, and the validator checks their lots. */
	@Test
	public void coProductsAreRecorded()
	{
		RecipeNode tree = RecipeNode.builder().itemId(HELM).qty(1).weight(1)
			.coProduct(new RecipeNode.CoProduct(BODY, 1, "m:d1.co0", 1)).coProduct(new RecipeNode.CoProduct(LEGS, 1, "m:d1.co1", 1))
			.child(RecipeNode.builder().itemId(DHAROK_SET).qty(1).leg(0).build()).build();
		TransactionRecord x = TransactionRecord.builder().id("t1").account(A).type(TxKind.RECIPE)
			.method(com.flippingutilities.v2.model.Method.USER).input(new Leg("f:b1:0", 0, 1)).output(new Leg("f:s1:0", 0, 1))
			.make(new Leg("m:d1.co0", 0, 1)).make(new Leg("m:d1.co1", 0, 1)).cost(3_000L).proceeds(2_000L).tax(0L).retained(2_000L)
			.profit(1_000L).tree(tree).closedAt(T).createdAt(T).build();
		assertEquals(Collections.emptyList(), RecordValidator.problems(x));
		TransactionRecord back = (TransactionRecord) RecordCodec.decode(RecordCodec.encode(x));
		assertEquals(tree, back.getTree());
		// a co-product lot the transaction doesn't make
		TransactionRecord bad = x.toBuilder().clearMakes().make(new Leg("m:d1.co0", 0, 1)).build();
		assertFalse(RecordValidator.problems(bad).isEmpty());
	}

	// ------------------------------------------------------------------ M23

	/**
	 * M23: a downloaded catalog with an overflowing quantity and an absurd output keeps its valid recipes; the bad ones
	 * are dropped one by one, never the whole catalog. Bad potion groups are dropped too.
	 */
	@Test
	public void badCatalogEntriesAreDroppedOneByOne() throws Exception
	{
		String json = "{\"format\":1,\"game\":\"osrs\",\"version\":99,\"potions\":["
			+ "{\"name\":\"Ok\",\"doses\":[{\"id\":113,\"dose\":4},{\"id\":115,\"dose\":3}]},"
			+ "{\"name\":\"Bad\",\"doses\":[{\"id\":2434,\"dose\":0},{\"id\":139,\"dose\":3}]},"
			+ "{\"name\":\"Twice\",\"doses\":[{\"id\":113,\"dose\":4},{\"id\":117,\"dose\":2}]}],\"recipes\":["
			+ "{\"id\":\"r:554.561>4151\",\"name\":\"Bad\",\"family\":\"make\",\"in\":[{\"id\":561,\"q\":\"1/4294967311\"},{\"id\":554,\"q\":\"1/4294967357\"}],\"out\":[{\"id\":4151,\"q\":1}]},"
			+ "{\"id\":\"r:12922>12924\",\"name\":\"Huge\",\"family\":\"make\",\"in\":[{\"id\":12922,\"q\":1}],\"out\":[{\"id\":12924,\"q\":4000000000000000000}]},"
			+ "{\"id\":\"r:1>2\",\"name\":\"Fine\",\"family\":\"make\",\"in\":[{\"id\":1,\"q\":1}],\"out\":[{\"id\":2,\"q\":1}]},"
			+ "{\"id\":\"r:1>2\",\"name\":\"Duplicate\",\"family\":\"make\",\"in\":[{\"id\":1,\"q\":2}],\"out\":[{\"id\":2,\"q\":1}]}"
			+ "]}";
		RecipeCatalog c = RecipeCatalog.parse(RuneLiteAPI.GSON, json);
		assertEquals(1, c.size());
		assertEquals("Fine", c.resolve("r:1>2").get().getName());
		assertEquals(5, c.getProblems().size());
		assertEquals(1, c.getPotions().size());
		// the detectors run on what is left: an unrelated missing buy is still suggested, the pass completes
		UnresolvedKit k = new UnresolvedKit();
		UnresolvedService svc = new UnresolvedService(k.engine, UnresolvedService.Options.builder().recipes(RecipeIndex.of(c))
			.zone(ZoneOffset.UTC).clock(k.clock::get).inline(true).build());
		k.buy(A, 561, 1, 100, T);
		k.buy(A, 554, 1, 5, T);
		String whip = k.buy(A, 4151, 1, 1_900_000L, T);
		k.move(A, 4151, whip, 1, com.flippingutilities.v2.model.Pool.PERSONAL, T + H);
		k.sell(A, 4151, 1, 2_000_000L, T + D);
		svc.start();
		assertTrue(svc.view().isComplete());
		assertEquals("the Kept whip is suggested", 1, svc.view().getSuggestions().stream().filter(x -> x.getItemId() == 4151).count());
	}

	/** M23: the bounds themselves. */
	@Test
	public void recipeBounds()
	{
		assertFalse(problems("{\"id\":\"r:1>2\",\"name\":\"x\",\"family\":\"make\",\"in\":[{\"id\":1,\"q\":\"1/20000\"}],\"out\":[{\"id\":2,\"q\":1}]}").isEmpty());
		assertFalse(problems("{\"id\":\"r:1>2\",\"name\":\"x\",\"family\":\"make\",\"in\":[{\"id\":1,\"q\":2000000}],\"out\":[{\"id\":2,\"q\":1}]}").isEmpty());
		assertFalse(problems("{\"id\":\"r:1>2\",\"name\":\"x\",\"family\":\"make\",\"in\":[{\"id\":1,\"q\":\"1/9973\"},{\"id\":3,\"q\":\"1/9967\"}],\"out\":[{\"id\":2,\"q\":1}]}").isEmpty());
		assertFalse(problems("{\"id\":\"r:1>2\",\"name\":\"x\",\"family\":\"make\",\"in\":[{\"id\":1,\"q\":1}],\"out\":[{\"id\":2000000,\"q\":1}]}").isEmpty());
		assertTrue(problems("{\"id\":\"r:995.1>2\",\"name\":\"x\",\"family\":\"make\",\"in\":[{\"id\":1,\"q\":\"1/5\"},{\"id\":995,\"q\":1500000}],\"out\":[{\"id\":2,\"q\":150000}]}").isEmpty());
	}

	static List<String> problems(String recipe)
	{
		return RuneLiteAPI.GSON.fromJson(recipe, CatalogRecipe.class).problems();
	}

	/**
	 * "Creating Arcane sigil" is real: Abbot Langley takes a sigil off its spirit shield (the blessed spirit shield is
	 * destroyed). The bundled catalog has it in that direction (shield in, sigil out) for all three sigil shields, and
	 * never the other way round (a sigil doesn't give a shield).
	 */
	@Test
	public void sigilsComeOffTheirShields()
	{
		RecipeCatalog c = UnresolvedKit.CATALOG;
		int[][] pairs = {{12825, 12827}, {12817, 12819}, {12821, 12823}};
		for (int[] p : pairs)
		{
			CatalogRecipe r = c.resolve("r:" + p[0] + ">" + p[1]).orElseThrow(AssertionError::new);
			assertEquals("dismantle", r.getFamily());
			assertTrue(r.getId(), r.isInput(p[0]));
			assertFalse(r.getId(), r.isInput(p[1]));
			assertEquals(1, r.getInputs().size());
			assertEquals(1, r.getOutputs().size());
			assertEquals(p[1], r.getOutputs().get(0).getItemId());
		}
		assertEquals("Creating Arcane sigil", c.resolve("r:12825>12827").get().getName());
		assertFalse(c.getAliases().containsKey("r:12825>12827"));
		assertTrue(c.getProblems().isEmpty());
	}
}
