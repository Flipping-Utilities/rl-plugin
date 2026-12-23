package com.flippingutilities.v2.recipes;

import com.flippingutilities.utilities.Recipe;
import com.flippingutilities.utilities.RecipeItem;
import com.flippingutilities.v2.settings.ProfileOptions;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/** Custom recipes saved in the profile options, in the v2 list and the 1.x mirror. */
public class RecipeServiceTest
{
	private static final Gson GSON = new Gson();
	private Path dir;
	private Filepath root;

	@Before
	public void setUp() throws Exception
	{
		dir = Files.createTempDirectory("recipes-");
		root = Filepath.Unchecked.getRooted(dir);
	}

	@After
	public void tearDown() throws Exception
	{
		try (Stream<Path> files = Files.walk(dir))
		{
			files.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> p.toFile().delete());
		}
	}

	private String file() throws Exception
	{
		return new String(Files.readAllBytes(dir.resolve("accountwide.json")), StandardCharsets.UTF_8);
	}

	private static CatalogRecipe flexible(String id, String name)
	{
		return new CatalogRecipe(id, name, "custom",
			Arrays.asList(RecipeComponent.of(7936, 1), RecipeComponent.of(566, 1)),
			Arrays.asList(RecipeComponent.of(30843, Qty.parse("1.5")), RecipeComponent.byproduct(995, Qty.of(1, 3))), true, null, null);
	}

	/** The recipe lists of accountwide.json, as 1.x reads them ({@code customRecipes}: a 2.0 beta's 1.x). */
	private static final class In1x
	{
		List<Recipe> localRecipes = new java.util.ArrayList<>();
		List<CatalogRecipe> customRecipes = new java.util.ArrayList<>();
	}

	private RecipeService load()
	{
		RecipeService s = new RecipeService(RecipeCatalogTest.CATALOG, GSON);
		s.load(ProfileOptions.load(root, GSON, null));
		return s;
	}

	@Test
	public void recipesA1xInstallSavedAreTakenInAndBothListsWritten() throws Exception
	{
		// a 1.x install's file: localRecipes only, in its format
		In1x v1 = new In1x();
		v1.localRecipes.add(new Recipe(Collections.singletonList(new RecipeItem(1, 1)),
			Collections.singletonList(new RecipeItem(2, 3)), "Old"));
		Files.write(dir.resolve("accountwide.json"), GSON.toJson(v1).replace("{", "{\"jwt\":\"keep\",").getBytes(StandardCharsets.UTF_8));

		RecipeService s = load();
		assertEquals(1, s.customRecipes().size());
		assertEquals("Old", s.customRecipes().get(0).getName());
		assertTrue(s.customRecipes().get(0).isCustom());

		assertTrue(s.save(flexible(V1Recipes.newCustomId(), "Runes")));
		String json = file();
		assertTrue("the rest of the file stays", json.contains("\"jwt\":\"keep\""));
		assertTrue(json, json.contains("\"q\":1.5"));
		assertTrue(json, json.contains("\"q\":\"1/3\""));
		assertFalse("v1 views never serialize their source", json.contains("\"source\""));

		// 1.x reads its list from the same file: both recipes, as whole numbers
		In1x as1x = GSON.fromJson(json, In1x.class);
		assertEquals(2, as1x.localRecipes.size());
		assertEquals(2, as1x.customRecipes.size());

		RecipeService back = load();
		assertEquals(s.customRecipes(), back.customRecipes());
	}

	/** A released 1.x client's save: its own fields only (no customRecipes), optionally with one more 1.x recipe. */
	private void saveAs1x(Recipe added) throws Exception
	{
		com.google.gson.JsonObject f = new JsonParser().parse(file()).getAsJsonObject();
		f.remove(RecipeService.CUSTOM);
		f.remove("shouldAddV2Options");
		if (added != null)
		{
			f.getAsJsonArray(RecipeService.LOCAL).add(GSON.toJsonTree(added));
		}
		Files.write(dir.resolve("accountwide.json"), GSON.toJson(f).getBytes(StandardCharsets.UTF_8));
		dir.resolve("accountwide.json").toFile().setLastModified(System.currentTimeMillis() + 5_000);
	}

	@Test
	public void a1xSaveNeverWipesTheCustomRecipes() throws Exception
	{
		ProfileOptions options = ProfileOptions.load(root, GSON, null);
		RecipeService s = new RecipeService(RecipeCatalogTest.CATALOG, GSON);
		s.load(options);
		CatalogRecipe runes = flexible("c:aaaaaaaaaa", "Runes");
		assertTrue(s.save(runes));
		assertTrue(s.save(flexible("c:bbbbbbbbbb", "More runes")));

		// a 1.x client saves the file (and added a recipe of its own); this client's watcher takes it in
		saveAs1x(new Recipe(Collections.singletonList(new RecipeItem(1, 2)), Collections.singletonList(new RecipeItem(2, 1)), "From 1.x"));
		assertTrue(options.reloadIfChanged());
		assertEquals("kept, plus the 1.x one", 3, s.customRecipes().size());
		assertEquals("ids and fractional, flexible details kept", runes, s.custom("c:aaaaaaaaaa").get());

		// an edit afterwards persists every recipe, not just the edited one
		assertTrue(s.remove("c:bbbbbbbbbb"));
		String json = file();
		In1x as1x = GSON.fromJson(json, In1x.class);
		assertEquals(2, as1x.customRecipes.size());
		assertEquals(2, as1x.localRecipes.size());

		// and the next start has the same recipes, with their ids
		RecipeService back = load();
		assertEquals(s.customRecipes(), back.customRecipes());
		assertEquals(runes, back.custom("c:aaaaaaaaaa").get());
	}

	/** A 1.x client that was open all along: it saves the recipes it read at its start. */
	private void saveAsStale1x(String readAtItsStart) throws Exception
	{
		JsonObject f = new JsonParser().parse(readAtItsStart).getAsJsonObject();
		f.entrySet().removeIf(e -> !Arrays.asList(RecipeService.LOCAL, "options", "shouldMakeNewAdditions").contains(e.getKey()));
		Files.write(dir.resolve("accountwide.json"), GSON.toJson(f).getBytes(StandardCharsets.UTF_8));
		dir.resolve("accountwide.json").toFile().setLastModified(System.currentTimeMillis() + 5_000);
	}

	@Test
	public void aRecipeRemovedOrEditedHereDoesntComeBackFromA1xClientStillOpen() throws Exception
	{
		ProfileOptions options = ProfileOptions.load(root, GSON, null);
		RecipeService s = new RecipeService(RecipeCatalogTest.CATALOG, GSON);
		s.load(options);
		assertTrue(s.save(flexible("c:aaaaaaaaaa", "Removed")));
		assertTrue(s.save(flexible("c:bbbbbbbbbb", "Edited")));
		assertTrue(s.save(flexible("c:cccccccccc", "Kept")));
		String read1x = file();
		assertTrue(s.remove("c:aaaaaaaaaa"));
		assertTrue(s.save(flexible("c:bbbbbbbbbb", "Edited since")));
		java.util.List<CatalogRecipe> mine = s.customRecipes();

		saveAsStale1x(read1x);
		assertTrue(options.reloadIfChanged());
		assertEquals("2.0 open", mine, s.customRecipes());
		assertEquals("the 1.x list follows, for its next start", 2,
			GSON.fromJson(file(), In1x.class).localRecipes.size());

		saveAsStale1x(read1x);
		assertEquals("2.0 closed", mine, load().customRecipes());
		assertEquals(2, GSON.fromJson(file(), In1x.class).localRecipes.size());

		// made again here: it is wanted again
		RecipeService again = load();
		assertTrue(again.save(flexible("c:dddddddddd", "Removed")));
		saveAsStale1x(read1x);
		assertEquals(again.customRecipes(), load().customRecipes());
	}

	@Test
	public void a1xSaveWhile20WasClosedDoesntLoseTheDetails() throws Exception
	{
		RecipeService s = load();
		CatalogRecipe runes = flexible("c:aaaaaaaaaa", "Runes");
		assertTrue(s.save(runes));
		saveAs1x(null);

		RecipeService back = load();
		assertEquals(Collections.singletonList(runes), back.customRecipes());
		assertTrue("written back", file().contains("\"customRecipes\""));
	}

	@Test
	public void aFileWithNothingToTakeInIsNotRewritten() throws Exception
	{
		load().save(flexible("c:aaaaaaaaaa", "A"));
		String before = file();
		long modified = Files.getLastModifiedTime(dir.resolve("accountwide.json")).toMillis();
		Thread.sleep(20);
		RecipeService again = load();
		assertEquals(1, again.customRecipes().size());
		assertEquals(before, file());
		assertEquals(modified, Files.getLastModifiedTime(dir.resolve("accountwide.json")).toMillis());
	}

	@Test
	public void editKeepsTheIdRemoveAndInvalidRecipes() throws Exception
	{
		RecipeService s = load();
		AtomicInteger fired = new AtomicInteger();
		s.addListener(fired::incrementAndGet);
		assertTrue(s.save(flexible("c:aaaaaaaaaa", "A")));
		assertTrue(s.save(flexible("c:aaaaaaaaaa", "A2")));
		assertEquals(1, s.customRecipes().size());
		assertEquals("A2", s.custom("c:aaaaaaaaaa").get().getName());

		CatalogRecipe noInputs = new CatalogRecipe("c:bbbbbbbbbb", "Bad", "custom", Collections.emptyList(),
			Collections.singletonList(RecipeComponent.of(2, 1)), false, null, null);
		assertFalse("invalid", s.save(noInputs));
		assertFalse("not a custom recipe", s.save(RecipeCatalogTest.CATALOG.getRecipes().get(0)));

		assertTrue(s.remove("c:aaaaaaaaaa"));
		assertFalse(s.remove("c:aaaaaaaaaa"));
		assertTrue(s.customRecipes().isEmpty());
		assertEquals(3, fired.get());
		JsonObject f = new JsonParser().parse(file()).getAsJsonObject();
		assertEquals(0, f.getAsJsonArray(RecipeService.CUSTOM).size());
		assertEquals(0, f.getAsJsonArray(RecipeService.LOCAL).size());
	}

	@Test
	public void anotherClientsRecipesAreSeen() throws Exception
	{
		RecipeService a = load();
		RecipeService b = load();
		b.save(flexible("c:cccccccccc", "From B"));
		ProfileOptions options = (ProfileOptions) getOptions(a);
		assertTrue(options.reloadIfChanged());
		assertEquals("From B", a.customRecipes().get(0).getName());
	}

	private static Object getOptions(RecipeService s) throws Exception
	{
		java.lang.reflect.Field f = RecipeService.class.getDeclaredField("options");
		f.setAccessible(true);
		return f.get(s);
	}
}
