package com.flippingutilities.v2.ui.recipes;

import com.flippingutilities.v2.ui.Nav;
import com.flippingutilities.v2.ui.SidebarController;
import com.flippingutilities.v2.ui.SidebarSources;
import com.flippingutilities.v2.ui.SidebarViewState;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.RecipeEditorSource;
import com.flippingutilities.v2.ui.model.RecipeEditorSource.RecipeDraft;
import com.flippingutilities.v2.ui.recipes.CustomRecipesScreen.RecipeEditorModel;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.swing.SwingUtilities;
import org.junit.Test;

import static org.junit.Assert.*;

/** The custom recipes screen: the list binds the source, the editor's edits are pure over the draft. */
public class CustomRecipesScreenTest
{
	private static final RecipeDraft.Line ESSENCE = new RecipeDraft.Line(7936, "Pure essence", "1");
	private static final RecipeDraft.Line SOUL = new RecipeDraft.Line(566, "Soul rune", "1");
	private static final RecipeDraft.Line AETHER = new RecipeDraft.Line(30843, "Aether rune", "1");

	@Test
	public void editorEditsArePure()
	{
		RecipeDraft d = new RecipeDraft(null, "Aether", Collections.emptyList(), Collections.emptyList(), false);
		RecipeDraft a = RecipeEditorModel.with(RecipeEditorModel.with(RecipeEditorModel.with(d, false, ESSENCE), false, SOUL), true, AETHER);
		assertEquals(Arrays.asList(ESSENCE, SOUL), a.getInputs());
		assertEquals(Collections.singletonList(AETHER), a.getOutputs());
		assertTrue("the draft it came from is unchanged", d.getInputs().isEmpty());

		assertEquals("the same item again replaces its line", 2, RecipeEditorModel.with(a, false, SOUL).getInputs().size());
		assertEquals("2/3", RecipeEditorModel.withQty(a, false, 1, "2/3").getInputs().get(1).getQty());
		assertEquals("1.5", RecipeEditorModel.withQty(a, true, 0, "1.5").getOutputs().get(0).getQty());
		assertEquals(Collections.singletonList(SOUL), RecipeEditorModel.without(a, false, 0).getInputs());
		assertTrue(RecipeEditorModel.without(a, true, 0).getOutputs().isEmpty());
		assertEquals(a.getInputs(), RecipeEditorModel.without(a, true, 0).getInputs());
	}

	@Test
	public void listBindsAndTheEditorOpensAndSaves() throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		List<RecipeDraft> store = new ArrayList<>();
		store.add(new RecipeDraft("c:1", "Aether", Arrays.asList(ESSENCE, SOUL), Collections.singletonList(AETHER), false));
		RecipeEditorSource source = new RecipeEditorSource()
		{
			@Override
			public List<RecipeDraft> recipes()
			{
				return new ArrayList<>(store);
			}

			@Override
			public ActionResult save(RecipeDraft r)
			{
				store.add(new RecipeDraft("c:" + (store.size() + 1), r.getName(), r.getInputs(), r.getOutputs(), r.isFlexible()));
				return ActionResult.done("Added " + r.getName(), null);
			}

			@Override
			public ActionResult remove(String id)
			{
				store.removeIf(r -> r.getId().equals(id));
				return ActionResult.done("Removed", null);
			}
		};
		Nav nav = (Nav) Proxy.newProxyInstance(Nav.class.getClassLoader(), new Class<?>[]{Nav.class}, (p, m, a) -> null);
		SwingUtilities.invokeAndWait(() ->
		{
			SidebarController ctl = new SidebarController(SidebarSources.builder().recipes(source).build(),
				new SidebarViewState(), null, Runnable::run, Runnable::run);
			CustomRecipesScreen screen = new CustomRecipesScreen(ctl, nav);
			screen.setSize(242, 700);
			screen.refresh();
			assertEquals(1, screen.shown().size());
			assertNull(screen.editing());

			RecipeDraft fresh = new RecipeDraft(null, "Soul", Collections.singletonList(ESSENCE), Collections.singletonList(SOUL), false);
			screen.openEditor(fresh);
			assertSame(fresh, screen.editing());
			assertTrue(screen.saveNow(fresh).isOk());
			screen.refresh();
			assertEquals(2, screen.shown().size());
			assertFalse(RecipeEditorSource.NONE.available());
		});
	}
}
