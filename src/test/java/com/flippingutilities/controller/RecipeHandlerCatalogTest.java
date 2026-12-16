package com.flippingutilities.controller;

import com.flippingutilities.utilities.Recipe;
import com.flippingutilities.utilities.RecipeItem;
import com.flippingutilities.v2.recipes.RecipeCatalog;
import com.flippingutilities.v2.recipes.RecipeCatalogService;
import com.google.gson.Gson;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The recipe flip screens on the v2 catalog. */
public class RecipeHandlerCatalogTest
{
	private static final RecipeCatalog CATALOG = RecipeCatalogService.loadBundled(new Gson());
	private final RecipeHandler handler = new RecipeHandler(CATALOG);

	@Test
	public void sellingAFourDosePotionListsDecantsFirstThenMaking()
	{
		List<Recipe> recipes = handler.getApplicableRecipes(2434, false);
		List<String> names = recipes.stream().map(Recipe::getName).collect(Collectors.toList());
		assertTrue(names.toString(), names.get(0).startsWith("Decanting Prayer potion"));
		assertTrue(names.toString(), names.contains("Making Prayer potion(4) from the unfinished potion"));
		// buying the unfinished potion offers the same chain recipe
		assertTrue(handler.getApplicableRecipes(99, true).stream()
			.anyMatch(r -> r.getName().equals("Making Prayer potion(4) from the unfinished potion")));
	}

	@Test
	public void oldRecipeKeysKeepTheirQuantitiesButGetTheFixedName()
	{
		// green d'hide body was 1 thread per body in 1.x
		Recipe old = handler.findRecipeByKey("1734:1,1745:3|1135:1").get();
		assertEquals(Arrays.asList(new RecipeItem(1734, 1), new RecipeItem(1745, 3)), old.getInputs());
		assertEquals("Making Green d'hide body", old.getName());
		// a key the catalog has today
		Recipe now = handler.findRecipeByKey("1734:1,1745:15|1135:5").get();
		assertEquals("r:1734.1745>1135", now.getSource().getId());
		assertFalse(handler.findRecipeByKey("1:1|2:1").isPresent());
	}

	@Test
	public void amountsFitFixedFractionalAndFlexibleRecipes()
	{
		Recipe torvaBody = handler.findRecipeByKey("26378:1,26394:2|26384:1").get();
		assertTrue(RecipeHandler.amountsFitRecipe(torvaBody, amounts(26378, 3, 26394, 6, 26384, 3)));
		assertFalse(RecipeHandler.amountsFitRecipe(torvaBody, amounts(26378, 3, 26394, 5, 26384, 3)));
		Recipe aether = handler.getApplicableRecipes(30843, false).stream()
			.filter(r -> r.getSource() != null && r.getSource().isFlexible()).findFirst().get();
		assertTrue(RecipeHandler.amountsFitRecipe(aether, amounts(7936, 1240, 566, 1240, 30771, 2000, 30843, 2000)));
		// a synthetic recipe from an unknown key is judged by the 1.x rule (null)
		assertNull(RecipeHandler.amountsFitRecipe(RecipeHandler.createRecipeFromKey("|2:1"), amounts(2, 1)));
	}

	@Test
	public void swappingTheCatalogRebuildsTheLookups() throws Exception
	{
		RecipeCatalog tiny = RecipeCatalog.parse(new Gson(), "{\"format\":1,\"game\":\"osrs\",\"version\":99,\"recipes\":["
			+ "{\"id\":\"r:1>2\",\"name\":\"Tiny\",\"family\":\"make\",\"in\":[{\"id\":1,\"q\":1}],\"out\":[{\"id\":2,\"q\":1}]}]}");
		handler.setCatalog(tiny);
		assertTrue(handler.getApplicableRecipes(2434, false).isEmpty());
		assertEquals("Tiny", handler.getApplicableRecipes(2, false).get(0).getName());
	}

	private static Map<Integer, Long> amounts(long... kv)
	{
		Map<Integer, Long> m = new HashMap<>();
		for (int i = 0; i < kv.length; i += 2)
		{
			m.put((int) kv[i], kv[i + 1]);
		}
		return m;
	}
}
