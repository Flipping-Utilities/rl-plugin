package com.flippingutilities.v2.recipes;

import com.flippingutilities.controller.RecipeHandler;
import com.flippingutilities.model.AccountWideData;
import com.flippingutilities.utilities.Recipe;
import com.flippingutilities.utilities.RecipeItem;
import com.google.gson.Gson;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** v1 custom recipes -> v2, the v1 mirror for 1.x installs, and the account-wide file round trip. */
public class CustomRecipeMigrationTest
{
	private static final Gson GSON = new Gson();

	private static Recipe v1(String name, int[][] in, int[][] out)
	{
		List<RecipeItem> i = new ArrayList<>();
		for (int[] x : in)
		{
			i.add(new RecipeItem(x[0], x[1]));
		}
		List<RecipeItem> o = new ArrayList<>();
		for (int[] x : out)
		{
			o.add(new RecipeItem(x[0], x[1]));
		}
		return new Recipe(i, o, name);
	}

	@Test
	public void migratesV1CustomRecipesWithStableIds()
	{
		Recipe alch = v1("Alch", new int[][]{{1127, 1}, {561, 1}}, new int[][]{{995, 39000}});
		Recipe broken = v1("Broken", new int[][]{}, new int[][]{{1, 1}});
		List<CatalogRecipe> m = V1Recipes.migrate(Arrays.asList(alch, broken), null);
		assertEquals(1, m.size());
		CatalogRecipe r = m.get(0);
		assertTrue(r.isCustom());
		assertEquals("Alch", r.getName());
		assertEquals(Qty.of(39000), r.coinsOut());
		// the same file on another PC migrates to the same id; migrating again changes nothing
		assertEquals(r.getId(), V1Recipes.migrate(Collections.singletonList(alch), null).get(0).getId());
		assertEquals(m, V1Recipes.migrate(V1Recipes.v1Mirror(m), m));
	}

	@Test
	public void recipesAddedBy1xAfterMigrationAreKept()
	{
		Recipe a = v1("A", new int[][]{{1, 2}}, new int[][]{{2, 1}});
		List<CatalogRecipe> migrated = V1Recipes.migrate(Collections.singletonList(a), null);
		List<Recipe> mirror = new ArrayList<>(V1Recipes.v1Mirror(migrated));
		mirror.add(v1("Added in 1.x", new int[][]{{3, 1}}, new int[][]{{4, 1}}));
		List<CatalogRecipe> again = V1Recipes.migrate(mirror, migrated);
		assertEquals(Arrays.asList("A", "Added in 1.x"), again.stream().map(CatalogRecipe::getName).collect(Collectors.toList()));
	}

	@Test
	public void fractionalCustomRecipesAreMirroredAsWholeNumbers()
	{
		CatalogRecipe body = new CatalogRecipe("c:0123456789", "Body", "custom",
			Arrays.asList(RecipeComponent.of(1745, 3), RecipeComponent.of(1734, Qty.parse("0.2"))),
			Collections.singletonList(RecipeComponent.of(1135, 1)), false, null, null);
		Recipe mirror = V1Recipes.v1Mirror(Collections.singletonList(body)).get(0);
		assertEquals(Arrays.asList(new RecipeItem(1745, 15), new RecipeItem(1734, 1)), mirror.getInputs());
		assertNull("the mirror is a plain v1 recipe", mirror.getSource());
	}

	@Test
	public void accountWideDataRoundTripsBothLists()
	{
		AccountWideData data = new AccountWideData();
		data.getLocalRecipes().add(v1("Old", new int[][]{{1, 1}}, new int[][]{{2, 3}}));
		RecipeHandler handler = new RecipeHandler(RecipeCatalogTest.CATALOG);
		assertTrue(handler.loadCustomRecipes(data));
		CatalogRecipe flexible = new CatalogRecipe(V1Recipes.newCustomId(), "Runes", "custom",
			Arrays.asList(RecipeComponent.of(7936, 1), RecipeComponent.of(566, 1)),
			Arrays.asList(RecipeComponent.of(30843, Qty.parse("1.5")), RecipeComponent.byproduct(995, Qty.of(1, 3))), true, null, null);
		handler.addCustomRecipe(flexible);
		handler.storeCustomRecipes(data);

		String json = GSON.toJson(data);
		assertTrue(json, json.contains("\"q\":1.5"));
		assertTrue(json, json.contains("\"q\":\"1/3\""));
		assertFalse("v1 views never serialize their source", json.contains("\"source\""));
		AccountWideData back = GSON.fromJson(json, AccountWideData.class);
		assertEquals(data.getCustomRecipes(), back.getCustomRecipes());
		assertEquals(2, back.getLocalRecipes().size());

		RecipeHandler reloaded = new RecipeHandler(RecipeCatalogTest.CATALOG);
		assertFalse("nothing to migrate the second time", reloaded.loadCustomRecipes(back));
		assertEquals(2, reloaded.getLocalRecipes().size());
		assertTrue(reloaded.getLocalRecipes().stream().allMatch(r -> r.getSource() != null));
	}

	@Test
	public void editingKeepsTheIdAndRemoveWorks()
	{
		RecipeHandler handler = new RecipeHandler(RecipeCatalogTest.CATALOG);
		CatalogRecipe r = new CatalogRecipe("c:aaaaaaaaaa", "A", "custom",
			Collections.singletonList(RecipeComponent.of(1, 1)), Collections.singletonList(RecipeComponent.of(2, 1)), false, null, null);
		handler.addCustomRecipe(r);
		CatalogRecipe edited = new CatalogRecipe("c:aaaaaaaaaa", "A2", "custom",
			Collections.singletonList(RecipeComponent.of(1, 2)), Collections.singletonList(RecipeComponent.of(2, 1)), false, null, null);
		handler.addCustomRecipe(edited);
		assertEquals(1, handler.getCustomRecipes().size());
		assertEquals("A2", handler.getCustomRecipes().get(0).getName());
		assertTrue(handler.getApplicableRecipes(2, false).stream().anyMatch(x -> "A2".equals(x.getName())));
		assertTrue(handler.removeCustomRecipe("c:aaaaaaaaaa"));
		assertTrue(handler.getCustomRecipes().isEmpty());
	}
}
