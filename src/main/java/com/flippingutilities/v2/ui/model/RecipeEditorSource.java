package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import lombok.Value;

/**
 * The user's own recipes (About › "Custom recipes…"), over {@code v2.recipes.RecipeService}. The catalog's recipes
 * aren't edited here.
 * <p>
 * Threading: called on the sidebar worker, never on the EDT.
 */
public interface RecipeEditorSource
{
	/** The custom recipes in the user's order. */
	List<RecipeDraft> recipes();

	/** Adds a recipe ({@code id} null) or replaces the one with its id; fails with the reason when it isn't valid. */
	ActionResult save(RecipeDraft recipe);

	ActionResult remove(String id);

	default boolean available()
	{
		return true;
	}

	/** A recipe as the editor holds it: quantities stay text until saved ("3", "0.2", "2/3"). Immutable. */
	@Value
	class RecipeDraft
	{
		/** Null for a new recipe. */
		String id;
		String name;
		List<Line> inputs;
		List<Line> outputs;
		/** The ratio is typical, not fixed (any positive amount of each component may be used). */
		boolean flexible;

		@Value
		public static class Line
		{
			int itemId;
			String itemName;
			String qty;
		}
	}

	RecipeEditorSource NONE = new RecipeEditorSource()
	{
		@Override
		public List<RecipeDraft> recipes()
		{
			return Collections.emptyList();
		}

		@Override
		public ActionResult save(RecipeDraft recipe)
		{
			return ActionResult.failed("Not available");
		}

		@Override
		public ActionResult remove(String id)
		{
			return ActionResult.failed("Not available");
		}

		@Override
		public boolean available()
		{
			return false;
		}
	};
}
