package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.RecipeCatalog;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.recipes.CatalogRecipe;
import com.flippingutilities.v2.recipes.Qty;
import com.flippingutilities.v2.recipes.RecipeCatalogService;
import com.flippingutilities.v2.recipes.RecipeComponent;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Arrays;
import java.util.Collections;
import java.util.Optional;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CatalogRecipesTest
{
	private static final com.flippingutilities.v2.recipes.RecipeCatalog BUNDLED = RecipeCatalogService.loadBundled(RuneLiteAPI.GSON);

	@Test
	public void everyBundledRecipeWithAProductIsAWholeBatch()
	{
		CatalogRecipes recipes = new CatalogRecipes(() -> BUNDLED, id -> Optional.empty());
		int templates = 0;
		for (CatalogRecipe r : BUNDLED.getRecipes())
		{
			Optional<RecipeCatalog.Template> t = recipes.recipe(r.getId());
			if (!t.isPresent())
			{
				continue;
			}
			templates++;
			assertTrue(r.getId(), t.get().getMakes() > 0);
			assertFalse(r.getId(), t.get().getComponents().isEmpty());
			t.get().getComponents().forEach(c -> assertTrue(r.getId(), c.getQty() > 0 && c.getItemId() != RecipeComponent.COINS));
		}
		assertTrue("most recipes map: " + templates + "/" + BUNDLED.size(), templates > BUNDLED.size() * 0.9);
	}

	@Test
	public void fractionalRecipesScaleAndCoinsBecomeCost()
	{
		// 2.5 of A + 100 coins make 1 B: the smallest whole batch is 5 A + 200 coins for 2 B
		CatalogRecipe r = new CatalogRecipe("c:test", "Test", "custom",
			Arrays.asList(RecipeComponent.of(100, Qty.of(5, 2)), RecipeComponent.of(RecipeComponent.COINS, 100)),
			Collections.singletonList(RecipeComponent.of(200, 1)), false, null, null);
		CatalogRecipes recipes = new CatalogRecipes(() -> BUNDLED, id -> id.equals("c:test") ? Optional.of(r) : Optional.empty());
		RecipeCatalog.Template t = recipes.recipe("c:test").get();
		assertEquals(200, t.getProductItemId());
		assertEquals(2, t.getMakes());
		assertEquals(5, t.getComponents().get(0).getQty());
		assertEquals(200, t.getOtherCost());
	}

	@Test
	public void decisionsCarryTheRecipeIdAndCatalogVersionThroughTheCodec()
	{
		CatalogRecipe any = BUNDLED.getRecipes().stream()
			.filter(r -> CatalogRecipes.template(r).isPresent()).findFirst().get();
		CatalogRecipes recipes = new CatalogRecipes(() -> BUNDLED, id -> Optional.empty());
		RecipeCatalog.Template t = recipes.recipe(any.getId()).get();
		DecisionRecord d = recipes.decision("d1", "acct", any.getId(), "f:sale.0", 0, t.getMakes(), 1L).get();
		DecisionRecord back = (DecisionRecord) RecordCodec.decode(RecordCodec.encode(d));
		JsonObject extra = new JsonParser().parse(back.getExtra()).getAsJsonObject();
		assertEquals(any.getId(), extra.get("rid").getAsString());
		assertEquals(BUNDLED.getVersion(), extra.get("cv").getAsInt());
		assertEquals(t.getProductItemId(), (int) back.getTree().getItemId());
		assertFalse(recipes.decision("d2", "acct", "r:does-not-exist", "f:sale.0", 0, 1, 1L).isPresent());
	}
}
