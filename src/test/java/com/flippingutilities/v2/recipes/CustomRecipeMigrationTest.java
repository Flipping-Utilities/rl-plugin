package com.flippingutilities.v2.recipes;

import com.flippingutilities.utilities.Recipe;
import com.flippingutilities.utilities.RecipeItem;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** v1 custom recipes -> v2, and the v1 mirror for 1.x installs. */
public class CustomRecipeMigrationTest
{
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
}
