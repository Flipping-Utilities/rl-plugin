package com.flippingutilities.v2.recipes;

import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.RecipeEditorSource;
import com.flippingutilities.v2.ui.model.RecipeEditorSource.RecipeDraft;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.IntFunction;

/**
 * The custom recipe screen's source over {@link RecipeService}, and the conversions between the editor's drafts and
 * {@link CatalogRecipe}s. Saved recipes keep their id, so transactions made with an edited recipe still point at it.
 */
public final class RecipeEditor implements RecipeEditorSource
{
	private final RecipeService service;
	private final IntFunction<String> names;

	public RecipeEditor(RecipeService service, IntFunction<String> names)
	{
		this.service = service;
		this.names = names;
	}

	@Override
	public List<RecipeDraft> recipes()
	{
		List<RecipeDraft> out = new ArrayList<>();
		for (CatalogRecipe r : service.customRecipes())
		{
			out.add(draft(r, names));
		}
		return Collections.unmodifiableList(out);
	}

	@Override
	public ActionResult save(RecipeDraft d)
	{
		String problem = problem(d);
		if (problem != null)
		{
			return ActionResult.failed(problem);
		}
		CatalogRecipe r = recipe(d, d.getId() == null ? V1Recipes.newCustomId() : d.getId());
		Optional<CatalogRecipe> before = d.getId() == null ? Optional.empty() : service.custom(d.getId());
		if (!service.save(r))
		{
			return ActionResult.failed("Couldn't save it: " + String.join("; ", r.problems()));
		}
		Runnable undo = before.isPresent() ? () -> service.save(before.get()) : () -> service.remove(r.getId());
		return ActionResult.done((before.isPresent() ? "Saved " : "Added ") + r.getName(), undo);
	}

	@Override
	public ActionResult remove(String id)
	{
		Optional<CatalogRecipe> before = service.custom(id);
		if (!before.isPresent() || !service.remove(id))
		{
			return ActionResult.failed("That recipe is gone already");
		}
		return ActionResult.done("Removed " + before.get().getName(), () -> service.save(before.get()));
	}

	// ================================================================== conversions (pure)

	public static RecipeDraft draft(CatalogRecipe r, IntFunction<String> names)
	{
		return new RecipeDraft(r.getId(), r.getName(), lines(r.getInputs(), names), lines(r.getOutputs(), names), r.isFlexible());
	}

	private static List<RecipeDraft.Line> lines(List<RecipeComponent> cs, IntFunction<String> names)
	{
		List<RecipeDraft.Line> out = new ArrayList<>();
		for (RecipeComponent c : cs)
		{
			String n = names == null ? null : names.apply(c.getItemId());
			out.add(new RecipeDraft.Line(c.getItemId(), n == null ? "Item " + c.getItemId() : n, c.getQty().toString()));
		}
		return Collections.unmodifiableList(out);
	}

	/** The recipe a valid draft saves as (quantities parsed). */
	public static CatalogRecipe recipe(RecipeDraft d, String id)
	{
		return new CatalogRecipe(id, d.getName() == null ? null : d.getName().trim(), "custom", components(d.getInputs()),
			components(d.getOutputs()), d.isFlexible(), null, null);
	}

	private static List<RecipeComponent> components(List<RecipeDraft.Line> lines)
	{
		List<RecipeComponent> out = new ArrayList<>();
		for (RecipeDraft.Line l : lines)
		{
			out.add(RecipeComponent.of(l.getItemId(), Qty.parse(l.getQty())));
		}
		return out;
	}

	/** Null when the draft can be saved, else one short reason for the user. */
	public static String problem(RecipeDraft d)
	{
		if (d.getName() == null || d.getName().trim().isEmpty())
		{
			return "Give it a name";
		}
		if (d.getInputs().isEmpty() || d.getOutputs().isEmpty())
		{
			return "It needs at least one input and one output";
		}
		List<RecipeDraft.Line> all = new ArrayList<>(d.getInputs());
		all.addAll(d.getOutputs());
		for (RecipeDraft.Line l : all)
		{
			try
			{
				if (!Qty.parse(l.getQty()).isPositive())
				{
					return l.getItemName() + ": the amount must be more than 0";
				}
			}
			catch (RuntimeException e)
			{
				return l.getItemName() + ": \"" + l.getQty() + "\" isn't an amount (3, 0.2 or 2/3)";
			}
		}
		for (RecipeDraft.Line in : d.getInputs())
		{
			for (RecipeDraft.Line out : d.getOutputs())
			{
				if (in.getItemId() == out.getItemId())
				{
					return in.getItemName() + " is both an input and an output";
				}
			}
		}
		List<String> p = recipe(d, CatalogRecipe.CUSTOM_PREFIX + "check").problems();
		return p.isEmpty() ? null : p.get(0).replace(CatalogRecipe.CUSTOM_PREFIX + "check: ", "");
	}

	/** "3 x Air rune + 1 x Cosmic rune -> 1 x Cosmic tiara". */
	public static String summary(RecipeDraft d)
	{
		return side(d.getInputs()) + " -> " + side(d.getOutputs());
	}

	private static String side(List<RecipeDraft.Line> lines)
	{
		List<String> parts = new ArrayList<>();
		for (RecipeDraft.Line l : lines)
		{
			parts.add(l.getQty() + " x " + l.getItemName());
		}
		return parts.isEmpty() ? "nothing" : String.join(" + ", parts);
	}
}
