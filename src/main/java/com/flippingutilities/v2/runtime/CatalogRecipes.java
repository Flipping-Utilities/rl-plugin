package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.RecipeCatalog;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.recipes.CatalogRecipe;
import com.flippingutilities.v2.recipes.RecipeTemplates;
import com.google.gson.JsonObject;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The engine's recipe seam ({@link RecipeCatalog}) over W8's catalog: a catalog recipe ({@code r:…}, aliases
 * resolved) or a custom one ({@code c:…}) as a whole-unit batch template ({@link RecipeTemplates}: the same builder as
 * the Unresolved recipe guesses, so a recipe id means one batch everywhere).
 * <p>
 * Not wired into the plugin yet ({@code V2Integration.recipes()} has no caller): recipe decisions store their whole
 * tree, so the engine never resolves a recipe id when it replays one, and a template change can't alter a stored
 * decision.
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

	/**
	 * One whole batch: the main product (first output that isn't coins or a by-product), the other outputs as
	 * co-products, inputs, coins as cost. Built by {@link RecipeTemplates}, as the Unresolved recipe guesses are.
	 */
	static Optional<Template> template(CatalogRecipe r)
	{
		return RecipeTemplates.mainTemplate(r);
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
