package com.flippingutilities.v2.recipes;

import com.flippingutilities.controller.RecipeHandler;
import com.flippingutilities.utilities.Recipe;
import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The packed catalog holds and finds exactly what the file says, as if every recipe were kept as an object. */
public class PackedRecipesTest
{
	private static final Gson GSON = new Gson();

	/** The file as Gson reads it, and the rules the catalog had before it was packed: the reference. */
	private static final class Plain
	{
		private List<CatalogRecipe> recipes;
		private transient List<String> problems = new ArrayList<>();

		/** Null when the text isn't JSON of this shape. */
		static Plain read(String json)
		{
			Plain p;
			try
			{
				p = GSON.fromJson(json, Plain.class);
			}
			catch (JsonParseException | IllegalStateException | NumberFormatException e)
			{
				return null;
			}
			if (p == null || p.recipes == null || p.recipes.isEmpty())
			{
				return null;
			}
			p.problems = new ArrayList<>();
			Set<String> ids = new HashSet<>();
			List<CatalogRecipe> valid = new ArrayList<>();
			for (CatalogRecipe r : p.recipes)
			{
				List<String> bad = r == null ? Collections.singletonList("null recipe") : r.problems();
				if (bad.isEmpty() && !ids.add(r.getId()))
				{
					bad = Collections.singletonList("duplicate id " + r.getId());
				}
				if (bad.isEmpty())
				{
					valid.add(r);
				}
				else
				{
					p.problems.add(bad.get(0));
				}
			}
			p.recipes = valid;
			return p;
		}
	}

	private static String bundled() throws IOException
	{
		try (InputStream in = RecipeCatalogService.class.getResourceAsStream(RecipeCatalogService.RESOURCE))
		{
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	/** Every field, the ones {@code equals} leaves out too. */
	private static void assertSame(CatalogRecipe expected, CatalogRecipe actual)
	{
		assertEquals(expected, actual);
		assertEquals(expected.hashCode(), actual.hashCode());
		assertEquals(expected.getLegacy(), actual.getLegacy());
		assertEquals(expected.toString(), actual.toString());
		assertEquals(expected.integerMultiplier(), actual.integerMultiplier());
	}

	private static void assertSame(Plain expected, RecipeCatalog actual)
	{
		assertEquals(expected.problems, actual.getProblems());
		assertEquals(expected.recipes.size(), actual.size());
		assertEquals(expected.recipes.size(), actual.getRecipes().size());
		for (int i = 0; i < expected.recipes.size(); i++)
		{
			assertSame(expected.recipes.get(i), actual.getRecipes().get(i));
		}
		Map<String, Integer> families = new HashMap<>();
		Map<String, CatalogRecipe> legacy = new LinkedHashMap<>();
		Set<Integer> items = new HashSet<>(Arrays.asList(0, 995, 999_999));
		for (CatalogRecipe r : expected.recipes)
		{
			assertSame(r, actual.resolve(r.getId()).get());
			items.addAll(r.getItemIds());
			r.getLegacy().stream().filter(Objects::nonNull).forEach(k -> legacy.putIfAbsent(k, r));
			if (r.getFamily() != null)
			{
				families.merge(r.getFamily(), 1, Integer::sum);
			}
		}
		assertFalse(actual.resolve("r:1>").isPresent());
		assertFalse(actual.resolve(null).isPresent());
		assertFalse(actual.byLegacyKey("1:1|").isPresent());
		legacy.forEach((k, r) -> assertSame(r, actual.byLegacyKey(k).get()));
		if (families.values().stream().mapToInt(Integer::intValue).sum() == expected.recipes.size())
		{
			assertEquals(families, actual.familyCounts());
		}
		Map<Integer, List<CatalogRecipe>> producers = new HashMap<>();
		Map<Integer, List<CatalogRecipe>> consumers = new HashMap<>();
		Map<Integer, List<CatalogRecipe>> all = new HashMap<>();
		for (CatalogRecipe r : expected.recipes)
		{
			for (RecipeComponent c : r.getOutputs())
			{
				if (!c.isByproduct() && !c.isCoins())
				{
					producers.computeIfAbsent(c.getItemId(), k -> new ArrayList<>()).add(r);
				}
			}
			for (RecipeComponent c : r.getInputs())
			{
				if (!c.isCoins())
				{
					consumers.computeIfAbsent(c.getItemId(), k -> new ArrayList<>()).add(r);
				}
			}
			r.getItemIds().forEach(id -> all.computeIfAbsent(id, k -> new ArrayList<>()).add(r));
		}
		List<CatalogRecipe> none = Collections.emptyList();
		for (int item : items)
		{
			for (int i = 0; i < 2; i++) // made, then remembered
			{
				assertEquals(producers.getOrDefault(item, none), actual.producersOf(item));
				assertEquals(consumers.getOrDefault(item, none), actual.consumersOf(item));
			}
			assertEquals(producers.containsKey(item), actual.isProduct(item));
			assertEquals(consumers.containsKey(item), actual.isIngredient(item));
			assertEquals(all.getOrDefault(item, none), actual.recipesWith(item));
		}
	}

	@Test
	public void theBundledCatalogIsWhatTheFileSays() throws Exception
	{
		String json = bundled();
		Plain plain = Plain.read(json);
		assertTrue(plain.recipes.size() > 3000);
		assertTrue(plain.problems.isEmpty());
		assertSame(plain, RecipeCatalog.parse(GSON, json));
		assertSame(plain, RecipeCatalogService.loadBundled(GSON));
	}

	private static final String[] PIECES = {
		"{\"id\":\"r:1.3>2\",\"name\":\"Café → A\",\"family\":\"make\",\"in\":[{\"id\":3,\"q\":1},{\"id\":1,\"q\":2}],\"out\":[{\"id\":2,\"q\":1}],\"legacy\":[\"1:1|2:1\",\"3:3|2:1\"]}",
		"{\"out\":[{\"q\":5,\"id\":7},{\"id\":8,\"q\":2,\"byproduct\":true}],\"in\":[{\"id\":3,\"q\":0.2},{\"id\":995,\"q\":1500000}],\"family\":null,\"name\":\"B\",\"id\":\"r:3.995>7.8\",\"flexible\":true,\"note\":\"varies\"}",
		"{\"id\":\"my own id\",\"name\":\"C\",\"family\":\"set\",\"in\":[{\"id\":3,\"q\":\"2/3\"},{\"id\":3,\"q\":1}],\"out\":[{\"id\":1,\"q\":1}],\"legacy\":[\"1:1|2:1\"],\"extra\":{\"a\":[1,{}]}}",
		"{\"id\":\"r:4>2\",\"name\":\"D\",\"family\":\"make\",\"in\":[{\"id\":4,\"q\":1000000}],\"out\":[{\"id\":2,\"q\":1.075}],\"legacy\":[],\"flexible\":false}",
		"{\"id\":\"r:995>2\",\"name\":\"E\",\"family\":\"make\",\"in\":[{\"id\":995,\"q\":10}],\"out\":[{\"id\":2,\"q\":1},{\"id\":2,\"q\":2}]}"};
	private static final String[] SWAPS = {"1", "0", "-1", "null", "true", "\"\"", "\"x\"", "\"2\"", "1.0", "0.2", "1e3", "[]", "{}", "\"1/0\"", "1048577",
		"1000001", "99999999999", "3000000000", "\"id\"", "\" \"", ",", ""};

	/** Damaged files: every token of a small catalog swapped for something else, at random. */
	@Test
	public void oddFilesAreReadAsBefore()
	{
		Random random = new Random(11);
		int good = 0;
		int dropped = 0;
		int refused = 0;
		for (int k = 0; k < 12_000; k++)
		{
			List<String> pieces = new ArrayList<>(Arrays.asList(PIECES));
			if (k % 7 == 0)
			{
				pieces.add(PIECES[random.nextInt(PIECES.length)]);
			}
			Collections.shuffle(pieces, random);
			String recipes = String.join(",", pieces);
			for (int n = k == 0 ? 0 : 1 + random.nextInt(2); n > 0; n--)
			{
				List<int[]> tokens = tokens(recipes);
				int[] t = tokens.get(random.nextInt(tokens.size()));
				recipes = recipes.substring(0, t[0]) + SWAPS[random.nextInt(SWAPS.length)] + recipes.substring(t[1]);
			}
			String json = "{\"format\":1,\"game\":\"osrs\",\"version\":4,\"recipes\":[" + recipes + "]}";
			Plain plain;
			try
			{
				plain = Plain.read(json);
			}
			catch (NullPointerException e)
			{
				continue; // a null component used to fail with this; now its recipe is dropped
			}
			RecipeCatalog c;
			try
			{
				c = RecipeCatalog.parse(GSON, json);
			}
			catch (RecipeCatalog.CatalogException e)
			{
				assertTrue(e.getMessage() + " for " + json, plain == null || plain.recipes.isEmpty());
				refused++;
				continue;
			}
			assertTrue("accepted " + json, plain != null && !plain.recipes.isEmpty());
			assertSame(plain, c);
			good++;
			dropped += plain.problems.size();
		}
		assertTrue(good + " good, " + dropped + " dropped, " + refused + " refused", good > 2000 && dropped > 500 && refused > 500);
	}

	/** Where the values and names of a JSON text are. */
	private static List<int[]> tokens(String json)
	{
		List<int[]> out = new ArrayList<>();
		for (int i = 0; i < json.length(); i++)
		{
			int from = i;
			if (json.charAt(i) == '"')
			{
				i = json.indexOf('"', i + 1);
			}
			else if (Character.isLetterOrDigit(json.charAt(i)) || json.charAt(i) == '-')
			{
				while (Character.isLetterOrDigit(json.charAt(i + 1)) || json.charAt(i + 1) == '.')
				{
					i++;
				}
			}
			else
			{
				continue;
			}
			if (i < 0)
			{
				break;
			}
			out.add(new int[]{from, i + 1});
		}
		return out;
	}

	@Test
	public void aNullComponentDropsItsRecipeOnly() throws Exception
	{
		RecipeCatalog c = RecipeCatalog.parse(GSON, "{\"format\":1,\"game\":\"osrs\",\"version\":4,\"recipes\":[" + PIECES[0] + ","
			+ PIECES[3].replace("{\"id\":4,\"q\":1000000}", "null") + "]}");
		assertEquals(1, c.size());
		assertEquals(1, c.getProblems().size());
	}

	@Test
	public void manyRecipesAndAnEmptyCatalog() throws Exception
	{
		// more than the first arrays hold
		StringBuilder sb = new StringBuilder("{\"format\":1,\"game\":\"osrs\",\"version\":4,\"recipes\":[");
		for (int i = 0; i < 20_000; i++)
		{
			sb.append(i == 0 ? "" : ",").append(String.format("{\"id\":\"%s\",\"name\":\"Recipe %d\",\"family\":\"f%d\",\"in\":[{\"id\":%d,\"q\":%d}],"
				+ "\"out\":[{\"id\":%d,\"q\":1}]}", i % 3 == 0 ? "x" + i : "r:" + (i + 1000) + ">" + (i + 100_000), i, i % 9, i + 1000, i + 1, i + 100_000));
		}
		String json = sb.append("]}").toString();
		RecipeCatalog c = RecipeCatalog.parse(GSON, json);
		Plain plain = Plain.read(json);
		assertEquals(plain.recipes, c.getRecipes());
		for (CatalogRecipe r : plain.recipes)
		{
			assertEquals(r, c.resolve(r.getId()).get());
			assertEquals(Collections.singletonList(r), c.producersOf(r.getOutputs().get(0).getItemId()));
		}

		RecipeCatalog none = RecipeCatalog.empty();
		assertEquals(0, none.size());
		assertTrue(none.getRecipes().isEmpty());
		assertTrue(none.producersOf(2).isEmpty() && none.recipesWith(2).isEmpty());
		assertFalse(none.isProduct(2) || none.isIngredient(2) || none.resolve("r:1>2").isPresent() || none.byLegacyKey("1:1|2:1").isPresent());
		assertTrue(none.familyCounts().isEmpty());
		assertNull(none.getHash());
	}

	/** The recipe flip screens: the same recipes for every item, side and key as with a view of every recipe kept. */
	@Test
	public void theRecipeScreensFindTheSameRecipes()
	{
		RecipeCatalog catalog = RecipeCatalogTest.CATALOG;
		RecipeService service = new RecipeService(catalog, null);
		RecipeHandler handler = new RecipeHandler(service);
		CatalogRecipe known = catalog.producersOf(2434).get(0);
		List<CatalogRecipe> custom = Arrays.asList(
			new CatalogRecipe("c:1", "Mine", "custom", Arrays.asList(RecipeComponent.of(2436, 1), RecipeComponent.of(995, 5)),
				Collections.singletonList(RecipeComponent.of(2434, 3)), false, null, null),
			// the same key as a catalog recipe: the catalog's one is found
			new CatalogRecipe("c:2", "Copy", "custom", known.getInputs(), known.getOutputs(), false, null, null));
		service.replaceInMemory(custom);

		List<Recipe> views = catalog.getRecipes().stream().map(V1Recipes::toV1).collect(Collectors.toList());
		views.sort(Comparator.comparing((Recipe r) -> !"decant".equals(r.getSource().getFamily())));
		custom.forEach(r -> views.add(V1Recipes.toV1(r)));
		Map<Integer, List<Recipe>> byItem = new LinkedHashMap<>();
		Map<String, Recipe> byKey = new LinkedHashMap<>();
		for (Recipe r : views)
		{
			byKey.putIfAbsent(V1Recipes.key(r), r);
			r.getIds().forEach(id -> byItem.computeIfAbsent(id, k -> new ArrayList<>()).add(r));
		}
		assertTrue(byItem.size() > 2500);
		byItem.forEach((item, recipes) -> {
			for (boolean buy : new boolean[]{true, false})
			{
				List<Recipe> expected = recipes.stream().filter(r -> buy == r.isInput(item)).collect(Collectors.toList());
				List<Recipe> actual = handler.getApplicableRecipes(item, buy);
				assertEquals(expected, actual);
				assertEquals(sources(expected), sources(actual));
			}
		});
		byKey.forEach((key, r) -> {
			assertEquals(r, handler.findRecipeByKey(key).get());
			assertEquals(r.getSource(), handler.findRecipeByKey(key).get().getSource());
		});
		for (String key : new String[]{null, "", "|", "x:1|2:1", "1:1", ":|", "99999999999:1|2:1"})
		{
			assertFalse(key, handler.findRecipeByKey(key).isPresent());
		}
	}

	private static List<CatalogRecipe> sources(List<Recipe> views)
	{
		return views.stream().map(Recipe::getSource).collect(Collectors.toList());
	}
}
