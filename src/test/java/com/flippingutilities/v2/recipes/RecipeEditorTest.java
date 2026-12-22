package com.flippingutilities.v2.recipes;

import com.flippingutilities.v2.settings.ProfileOptions;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.RecipeEditorSource.RecipeDraft;
import com.google.gson.Gson;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/** The custom recipe screen's source: drafts validated, saved through RecipeService, kept ids, and undo. */
public class RecipeEditorTest
{
	private static final Gson GSON = new Gson();
	private Path dir;
	private RecipeService service;
	private RecipeEditor editor;

	@Before
	public void setUp() throws Exception
	{
		dir = Files.createTempDirectory("recipe-editor-");
		service = new RecipeService(RecipeCatalogTest.CATALOG, GSON);
		service.load(ProfileOptions.load(Filepath.Unchecked.getRooted(dir), GSON, null));
		editor = new RecipeEditor(service, id -> id == 566 ? "Soul rune" : null);
	}

	@After
	public void tearDown() throws Exception
	{
		try (Stream<Path> files = Files.walk(dir))
		{
			files.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> p.toFile().delete());
		}
	}

	private static RecipeDraft.Line line(int id, String name, String qty)
	{
		return new RecipeDraft.Line(id, name, qty);
	}

	private static RecipeDraft draft(String id, String name, String outQty)
	{
		return new RecipeDraft(id, name, Arrays.asList(line(7936, "Pure essence", "1"), line(566, "Soul rune", "2/3")),
			Collections.singletonList(line(30843, "Aether rune", outQty)), false);
	}

	@Test
	public void problemsAreShortAndUserFacing()
	{
		assertEquals("Give it a name", RecipeEditor.problem(draft(null, " ", "1")));
		assertEquals("It needs at least one input and one output", RecipeEditor.problem(new RecipeDraft(null, "x",
			Collections.singletonList(line(1, "A", "1")), Collections.emptyList(), false)));
		assertTrue(RecipeEditor.problem(draft(null, "Aether", "abc")).contains("isn't an amount"));
		assertTrue(RecipeEditor.problem(draft(null, "Aether", "0")).contains("more than 0"));
		assertTrue(RecipeEditor.problem(new RecipeDraft(null, "Loop", Collections.singletonList(line(1, "A", "1")),
			Collections.singletonList(line(1, "A", "2")), false)).contains("both an input and an output"));
		assertNull(RecipeEditor.problem(draft(null, "Aether", "1.5")));
		assertEquals("1 x Pure essence + 2/3 x Soul rune -> 1.5 x Aether rune", RecipeEditor.summary(draft(null, "Aether", "1.5")));
	}

	@Test
	public void addEditRemoveWithUndo()
	{
		ActionResult added = editor.save(draft(null, "Aether", "1"));
		assertTrue(added.getMessage(), added.isOk());
		assertEquals(1, editor.recipes().size());
		RecipeDraft saved = editor.recipes().get(0);
		assertTrue(saved.getId().startsWith(CatalogRecipe.CUSTOM_PREFIX));
		assertEquals("names come from the item names, quantities as typed", "Soul rune", saved.getInputs().get(1).getItemName());
		assertEquals("2/3", saved.getInputs().get(1).getQty());

		// an edit keeps the id (transactions made with it still point at it); undo puts the old one back
		ActionResult edited = editor.save(draft(saved.getId(), "Aether runes", "3/2"));
		assertTrue(edited.isOk());
		assertEquals(1, editor.recipes().size());
		assertEquals(saved.getId(), editor.recipes().get(0).getId());
		assertEquals("Aether runes", service.custom(saved.getId()).get().getName());
		edited.getUndo().run();
		assertEquals("Aether", service.custom(saved.getId()).get().getName());

		ActionResult removed = editor.remove(saved.getId());
		assertTrue(removed.isOk());
		assertTrue(editor.recipes().isEmpty());
		assertFalse("removing twice", editor.remove(saved.getId()).isOk());
		removed.getUndo().run();
		assertEquals(1, editor.recipes().size());

		added.getUndo().run();
		assertTrue(editor.recipes().isEmpty());
		assertFalse(editor.save(draft(null, "", "1")).isOk());
		assertTrue(editor.recipes().isEmpty());
	}

	@Test
	public void draftsRoundTripThroughTheCatalogRecipe()
	{
		RecipeDraft d = draft(null, "Aether", "1.5");
		CatalogRecipe r = RecipeEditor.recipe(d, "c:1");
		assertTrue(r.problems().toString(), r.problems().isEmpty());
		RecipeDraft back = RecipeEditor.draft(r, id -> id == 7936 ? "Pure essence" : id == 566 ? "Soul rune" : "Aether rune");
		assertEquals(new RecipeDraft("c:1", "Aether", d.getInputs(), d.getOutputs(), false), back);
	}
}
