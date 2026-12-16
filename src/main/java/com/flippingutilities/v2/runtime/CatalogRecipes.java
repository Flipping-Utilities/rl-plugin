package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.RecipeCatalog;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.recipes.CatalogRecipe;
import com.flippingutilities.v2.recipes.Qty;
import com.flippingutilities.v2.recipes.RecipeComponent;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The engine's recipe seam ({@link RecipeCatalog}) over W8's catalog: a catalog recipe ({@code r:…}, aliases
 * resolved) or a custom one ({@code c:…}) as a whole-unit batch template. Fractional recipes are scaled to their
 * smallest whole batch; coins in and out become the batch's other cost; by-products are left out (they are recipes
 * of their own).
 * <p>
 * Decisions built here carry the recipe id and the catalog version they were resolved against ({@code rid}, {@code cv}
 * in the record's extra keys, as docs/v2/recipes.md proposes), so a later catalog fix can tell which recipe the user
 * meant. The legs stay the source of truth for amounts.
 */
public final class CatalogRecipes implements RecipeCatalog
{
	private final Supplier<com.flippingutilities.v2.recipes.RecipeCatalog> catalog;
	private final Function<String, Optional<CatalogRecipe>> custom;

	/**
	 * @param catalog the catalog in use (bundled or downloaded; it may change between calls)
	 * @param custom the user's own recipes by {@code c:} id
	 */
	public CatalogRecipes(Supplier<com.flippingutilities.v2.recipes.RecipeCatalog> catalog,
		Function<String, Optional<CatalogRecipe>> custom)
	{
		this.catalog = catalog;
		this.custom = custom;
	}

	/** The version of the catalog in use (0 when none is loaded). */
	public int version()
	{
		com.flippingutilities.v2.recipes.RecipeCatalog c = catalog.get();
		return c == null ? 0 : c.getVersion();
	}

	@Override
	public Optional<Template> recipe(String recipeId)
	{
		return resolve(recipeId).flatMap(CatalogRecipes::template);
	}

	private Optional<CatalogRecipe> resolve(String recipeId)
	{
		if (recipeId == null)
		{
			return Optional.empty();
		}
		if (recipeId.startsWith("c:"))
		{
			return custom.apply(recipeId);
		}
		com.flippingutilities.v2.recipes.RecipeCatalog c = catalog.get();
		return c == null ? Optional.empty() : c.resolve(recipeId);
	}

	/** One whole batch: the main product (first output that isn't coins or a by-product), inputs, coins as cost. */
	static Optional<Template> template(CatalogRecipe r)
	{
		long m = r.integerMultiplier();
		RecipeComponent product = null;
		for (RecipeComponent c : r.getOutputs())
		{
			if (!c.isCoins() && !c.isByproduct())
			{
				product = c;
				break;
			}
		}
		if (product == null)
		{
			return Optional.empty();
		}
		List<Component> components = new ArrayList<>();
		for (RecipeComponent c : r.getInputs())
		{
			if (c.getItemId() == RecipeComponent.COINS)
			{
				continue;
			}
			long q = whole(c.getQty(), m);
			if (q <= 0)
			{
				return Optional.empty();
			}
			components.add(new Component(c.getItemId(), q));
		}
		long makes = whole(product.getQty(), m);
		if (makes <= 0 || components.isEmpty())
		{
			return Optional.empty();
		}
		long otherCost = whole(r.coinsIn(), m) - whole(r.coinsOut(), m);
		return Optional.of(new Template(r.getId(), product.getItemId(), makes, components, otherCost));
	}

	private static long whole(Qty q, long multiplier)
	{
		return q.times(multiplier).floor();
	}

	/**
	 * The {@code recipe} decision for units {@code [from, to)} of a sale of the recipe's product, tagged with the
	 * recipe id and catalog version; empty when the recipe is unknown.
	 */
	public Optional<DecisionRecord> decision(String id, String account, String recipeId, String saleRef, long from, long to,
		long madeAt)
	{
		Optional<Template> t = recipe(recipeId);
		if (!t.isPresent())
		{
			return Optional.empty();
		}
		DecisionRecord d = RecipeCatalog.decision(id, account, t.get(), saleRef, from, to, madeAt);
		JsonObject extra = new JsonObject();
		extra.addProperty("rid", t.get().getId());
		extra.addProperty("cv", version());
		return Optional.of(d.toBuilder().extra(extra.toString()).build());
	}
}
