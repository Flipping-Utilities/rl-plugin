package com.flippingutilities.v2.recipes;

import com.google.gson.Gson;
import org.junit.Test;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** The compiled-in catalog and the catalog parser's validation. */
public class RecipeCatalogTest
{
	static final Gson GSON = new Gson();
	static final RecipeCatalog CATALOG = RecipeCatalogService.loadBundled(GSON);

	@Test
	public void bundledCatalogIsValidAndVersioned()
	{
		assertEquals(RecipeCatalog.SUPPORTED_FORMAT, CATALOG.getFormat());
		assertEquals("osrs", CATALOG.getGame());
		assertTrue(CATALOG.getVersion() >= 1);
		assertTrue(CATALOG.size() > 3000);
		assertTrue(CATALOG.getPotions().size() > 80);
		Map<String, Integer> families = CATALOG.familyCounts();
		for (String f : new String[]{"decant", "potion", "torva", "sigil", "rune", "make", "set", "repair"})
		{
			assertTrue("family " + f, families.getOrDefault(f, 0) > 0);
		}
	}

	@Test
	public void catalogIdsFollowTheItemSetScheme()
	{
		Set<String> ids = new HashSet<>();
		for (CatalogRecipe r : CATALOG.getRecipes())
		{
			assertTrue(r.getId(), ids.add(r.getId()));
			assertEquals(r.getName(), CatalogRecipe.catalogId(r.getInputs(), r.getOutputs()), r.getId());
			assertTrue(r.getId() + " " + r.problems(), r.problems().isEmpty());
			assertTrue("v1 view of " + r.getId(), V1Recipes.toV1(r) != null);
		}
	}

	@Test
	public void lookups()
	{
		assertTrue(CATALOG.producersOf(26384).stream().anyMatch(r -> r.getId().equals("r:26378.26394>26384")));
		assertTrue(CATALOG.consumersOf(26394).size() >= 3);
		assertEquals("Prayer potion", CATALOG.potionOf(2434).get().getName());
		assertFalse(CATALOG.resolve("r:does-not-exist").isPresent());
	}

	@Test
	public void aliasesResolveRetiredIds() throws Exception
	{
		RecipeCatalog c = RecipeCatalog.parse(GSON, "{\"format\":1,\"game\":\"osrs\",\"version\":3,"
			+ "\"aliases\":{\"r:old\":\"r:1>2\",\"r:older\":\"r:old\",\"r:gone\":null,\"r:loop\":\"r:loop\"},"
			+ "\"recipes\":[{\"id\":\"r:1>2\",\"name\":\"A\",\"family\":\"make\",\"in\":[{\"id\":1,\"q\":1}],\"out\":[{\"id\":2,\"q\":1}]}]}");
		assertEquals("r:1>2", c.resolve("r:older").get().getId());
		assertFalse(c.resolve("r:gone").isPresent());
		assertFalse(c.resolve("r:loop").isPresent());
	}

	@Test
	public void rejectsCatalogsItMustNotUse()
	{
		String recipe = "{\"id\":\"r:1>2\",\"name\":\"A\",\"family\":\"make\",\"in\":[{\"id\":1,\"q\":1}],\"out\":[{\"id\":2,\"q\":1}]}";
		rejects("{\"format\":2,\"game\":\"osrs\",\"version\":1,\"recipes\":[" + recipe + "]}");
		rejects("{\"format\":1,\"game\":\"rs3\",\"version\":1,\"recipes\":[" + recipe + "]}");
		rejects("{\"format\":1,\"game\":\"osrs\",\"version\":0,\"recipes\":[" + recipe + "]}");
		rejects("{\"format\":1,\"game\":\"osrs\",\"version\":1,\"recipes\":[]}");
		rejects("{\"format\":1,\"game\":\"osrs\",\"version\":1,\"recipes\":[" + recipe.replace("\"q\":1}]}", "\"q\":0}]}") + "]}");
		rejects("{\"format\":1,\"game\":\"osrs\",\"version\":1,\"recipes\":[" + recipe.replace("{\"id\":2", "{\"id\":1") + "]}");
		rejects("{\"format\":1,\"game\":\"osrs\",\"version\":1,\"recipes\":[" + recipe.replace("\"q\":1}]}", "\"q\":\"x\"}]}") + "]}");
		rejects("<html>Cloudflare</html>");
		// a duplicate is dropped on its own, the rest stays usable (review M23)
		try
		{
			RecipeCatalog c = RecipeCatalog.parse(GSON, "{\"format\":1,\"game\":\"osrs\",\"version\":1,\"recipes\":[" + recipe + "," + recipe + "]}");
			assertEquals(1, c.size());
			assertEquals(1, c.getProblems().size());
		}
		catch (RecipeCatalog.CatalogException e)
		{
			fail(e.getMessage());
		}
		rejects("");
	}

	private static void rejects(String json)
	{
		try
		{
			RecipeCatalog.parse(GSON, json);
			fail("accepted " + json);
		}
		catch (RecipeCatalog.CatalogException expected)
		{
		}
	}
}
