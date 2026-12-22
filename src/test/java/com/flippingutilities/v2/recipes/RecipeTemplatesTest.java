package com.flippingutilities.v2.recipes;

import com.flippingutilities.v2.ledger.RecipeCatalog.Template;
import com.flippingutilities.v2.runtime.CatalogRecipes;
import java.util.Arrays;
import java.util.Optional;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The one recipe → batch builder: what the Unresolved guesses and the engine's recipe seam both use. */
public class RecipeTemplatesTest
{
	private static final RecipeCatalog BUNDLED = RecipeCatalogService.loadBundled(RuneLiteAPI.GSON);

	private static CatalogRecipe recipe(RecipeComponent[] in, RecipeComponent... out)
	{
		return new CatalogRecipe("c:test", "Test", "custom", Arrays.asList(in), Arrays.asList(out), false, null, null);
	}

	@Test
	public void wholeBatchesAreTheSmallest()
	{
		// 2 bars make 2 swords: one bar per sword
		Template t = RecipeTemplates.template(recipe(new RecipeComponent[]{RecipeComponent.of(100, 2)}, RecipeComponent.of(200, 2)), 200);
		assertEquals(1, t.getMakes());
		assertEquals(1, t.getComponents().get(0).getQty());
		// 2.5 A + 100 coins make 1 B: 5 A + 200 coins for 2 B
		t = RecipeTemplates.template(recipe(new RecipeComponent[]{RecipeComponent.of(100, Qty.of(5, 2)),
			RecipeComponent.of(RecipeComponent.COINS, 100)}, RecipeComponent.of(200, 1)), 200);
		assertEquals(2, t.getMakes());
		assertEquals(5, t.getComponents().get(0).getQty());
		assertEquals(200, t.getOtherCost());
	}

	@Test
	public void otherOutputsAreCoProductsAndByProductsAreLeftOut()
	{
		CatalogRecipe set = recipe(new RecipeComponent[]{RecipeComponent.of(100, 1)}, RecipeComponent.of(201, 1), RecipeComponent.of(202, 1),
			RecipeComponent.byproduct(203, Qty.of(1)));
		Template byUnits = RecipeTemplates.template(set, 202);
		assertEquals(202, byUnits.getProductItemId());
		assertEquals(1, byUnits.getCoProducts().size());
		assertEquals(201, byUnits.getCoProducts().get(0).getItemId());
		assertEquals(byUnits.getWeight(), byUnits.getCoProducts().get(0).getWeight());
		Template byValue = RecipeTemplates.template(set, 202, i -> i == 201 ? 3_000L : i == 202 ? 1_000L : null);
		assertEquals(3 * byValue.getWeight(), byValue.getCoProducts().get(0).getWeight());
		// without a value for every output: by units
		Template partial = RecipeTemplates.template(set, 202, i -> i == 201 ? 3_000L : null);
		assertEquals(partial.getWeight(), partial.getCoProducts().get(0).getWeight());
		// the main template makes the first output
		assertEquals(201, RecipeTemplates.mainTemplate(set).get().getProductItemId());
		assertFalse(RecipeTemplates.mainTemplate(recipe(new RecipeComponent[]{RecipeComponent.of(RecipeComponent.COINS, 5)},
			RecipeComponent.of(200, 1))).isPresent());
		assertFalse(RecipeTemplates.mainTemplate(recipe(new RecipeComponent[]{RecipeComponent.of(100, 1)},
			RecipeComponent.of(RecipeComponent.COINS, 5))).isPresent());
	}

	/** A recipe id means one batch: the engine's seam gives exactly the guesses' template for the recipe's main product. */
	@Test
	public void theEngineSeamAndTheGuessesAgreeOnEveryBundledRecipe()
	{
		CatalogRecipes seam = new CatalogRecipes(() -> BUNDLED, id -> Optional.empty());
		int multi = 0;
		for (CatalogRecipe r : BUNDLED.getRecipes())
		{
			Optional<Template> t = seam.recipe(r.getId());
			Optional<Template> main = RecipeTemplates.mainTemplate(r);
			assertEquals(r.getId(), main, t);
			if (t.isPresent())
			{
				assertEquals(r.getId(), RecipeTemplates.template(r, t.get().getProductItemId()), t.get());
				assertTrue(r.getId(), t.get().getMakes() > 0);
				multi += t.get().getCoProducts().isEmpty() ? 0 : 1;
			}
		}
		assertTrue("sets and dismantles keep their other pieces", multi > 0);
	}
}
