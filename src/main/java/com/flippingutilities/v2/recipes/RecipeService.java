package com.flippingutilities.v2.recipes;

import com.flippingutilities.v2.settings.ProfileOptions;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import lombok.extern.slf4j.Slf4j;

/**
 * The recipes 2.0 uses: the catalog in use (compiled-in, or a newer one from {@link RecipeCatalogService}) and the
 * user's custom recipes. Custom recipes live in the profile options ({@code accountwide.json}): the v2 list
 * ({@code customRecipes}) is the source of truth, and the whole-number mirror ({@code localRecipes}) is written beside it
 * so a 1.x install still sees every recipe. 1.x recipes added since (a 1.x client wrote only the mirror) are taken in
 * at {@link #load} ({@link V1Recipes#migrate}).
 * <p>
 * Threading: reads are any thread (published immutable lists). Edits are any thread; the profile options write the
 * file on their IO thread.
 */
@Slf4j
public final class RecipeService
{
	public static final String CUSTOM = ProfileOptions.CUSTOM_RECIPES;
	public static final String LOCAL = "localRecipes";
	private static final Type LIST = new TypeToken<List<CatalogRecipe>>()
	{
	}.getType();

	private final Gson gson;
	private volatile RecipeCatalog catalog;
	private volatile List<CatalogRecipe> custom = Collections.emptyList();
	/** Where custom recipes are saved; null until {@link #load} (edits stay in memory). */
	private volatile ProfileOptions options;
	private final Runnable optionsChanged = this::reloadFromOptions;
	private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

	public RecipeService(RecipeCatalog catalog, Gson gson)
	{
		this.catalog = catalog == null ? RecipeCatalog.empty() : catalog;
		this.gson = gson;
	}

	// ================================================================== catalog

	public RecipeCatalog catalog()
	{
		return catalog;
	}

	/** A newer catalog (remote) or back to the compiled-in one ({@link RecipeCatalogService} listener). */
	public void setCatalog(RecipeCatalog c)
	{
		catalog = c == null ? RecipeCatalog.empty() : c;
		fire();
	}

	// ================================================================== custom recipes

	/** The custom recipes in the user's order, immutable. */
	public List<CatalogRecipe> customRecipes()
	{
		return custom;
	}

	public Optional<CatalogRecipe> custom(String id)
	{
		for (CatalogRecipe r : custom)
		{
			if (r.getId().equals(id))
			{
				return Optional.of(r);
			}
		}
		return Optional.empty();
	}

	/**
	 * Binds to a folder's profile options (the regular or the hardcore one): reads its custom recipes, takes in the 1.x
	 * recipes not in the v2 list, and writes both lists back only when that changed something (so a file 2.0 has
	 * nothing to add to stays as it was).
	 */
	public void load(ProfileOptions profile)
	{
		ProfileOptions old = options;
		if (old != null && old != profile)
		{
			old.removeListener(optionsChanged);
		}
		options = profile;
		if (profile == null)
		{
			return;
		}
		if (old != profile)
		{
			profile.addListener(optionsChanged);
		}
		synchronized (this)
		{
			List<CatalogRecipe> stored = profile.get(CUSTOM, LIST);
			List<CatalogRecipe> before = stored == null ? new ArrayList<>() : stored;
			List<CatalogRecipe> merged = V1Recipes.migrate(profile.raw(LOCAL), before, gson);
			custom = Collections.unmodifiableList(merged);
			if (!merged.equals(before))
			{
				log.info("took in {} custom recipes from the 1.x list", merged.size() - before.size());
				persist(merged);
			}
		}
		fire();
	}

	/**
	 * Another client (or the 1.x view) changed the profile options: the v2 list is read again, and recipes a 1.x client
	 * added to its list are taken in. A file without the v2 list (a 1.x save drops it; ProfileOptions writes it back)
	 * never empties the recipes here.
	 */
	private void reloadFromOptions()
	{
		ProfileOptions p = options;
		if (p == null)
		{
			return;
		}
		List<CatalogRecipe> stored = p.get(CUSTOM, LIST);
		boolean changed;
		synchronized (this)
		{
			List<CatalogRecipe> base = stored == null ? new ArrayList<>(custom) : valid(stored);
			List<CatalogRecipe> now = V1Recipes.migrate(p.raw(LOCAL), base, gson);
			changed = !now.equals(custom);
			if (changed)
			{
				custom = Collections.unmodifiableList(new ArrayList<>(now));
			}
			if (stored == null || !now.equals(base))
			{
				if (!now.equals(base))
				{
					log.info("took in {} custom recipes a 1.x client added", now.size() - base.size());
				}
				persist(now);
			}
		}
		if (changed)
		{
			fire();
		}
	}

	private static List<CatalogRecipe> valid(List<CatalogRecipe> list)
	{
		List<CatalogRecipe> out = new ArrayList<>();
		for (CatalogRecipe r : list)
		{
			if (r != null && r.getId() != null && r.problems().isEmpty())
			{
				out.add(r);
			}
		}
		return out;
	}

	/**
	 * Adds a custom recipe, or replaces the one with the same id (an edit keeps the id, so recipe transactions keep
	 * pointing at it).
	 *
	 * @return false when the recipe isn't valid ({@link CatalogRecipe#problems()}) or isn't a custom recipe
	 */
	public boolean save(CatalogRecipe recipe)
	{
		if (recipe == null || recipe.getId() == null || !recipe.isCustom() || !recipe.problems().isEmpty())
		{
			return false;
		}
		synchronized (this)
		{
			List<CatalogRecipe> l = new ArrayList<>(custom);
			int at = -1;
			for (int i = 0; i < l.size(); i++)
			{
				if (l.get(i).getId().equals(recipe.getId()))
				{
					at = i;
				}
			}
			if (at >= 0)
			{
				l.set(at, recipe);
			}
			else
			{
				l.add(recipe);
			}
			custom = Collections.unmodifiableList(l);
			persist(l);
		}
		fire();
		return true;
	}

	public boolean remove(String id)
	{
		synchronized (this)
		{
			List<CatalogRecipe> l = new ArrayList<>(custom);
			if (!l.removeIf(r -> r.getId().equals(id)))
			{
				return false;
			}
			custom = Collections.unmodifiableList(l);
			persist(l);
		}
		fire();
		return true;
	}

	/**
	 * Replaces the whole list without saving it (the 1.x screens' {@code RecipeHandler.loadCustomRecipes}, which saves
	 * through the 1.x view).
	 */
	public void replaceInMemory(List<CatalogRecipe> recipes)
	{
		custom = Collections.unmodifiableList(recipes == null ? new ArrayList<>() : valid(recipes));
		fire();
	}

	/** Guarded by this. */
	private void persist(List<CatalogRecipe> list)
	{
		ProfileOptions p = options;
		if (p == null)
		{
			return;
		}
		// both lists in one change: a listener never sees the new v2 list with the old mirror
		java.util.Map<String, Object> both = new java.util.LinkedHashMap<>();
		both.put(CUSTOM, gson.toJsonTree(list, LIST));
		both.put(LOCAL, V1Recipes.v1MirrorJson(list, gson));
		p.putAll(both);
	}

	// ================================================================== listeners

	/** Called after the catalog or the custom recipes changed (on the thread that changed them). */
	public void addListener(Runnable l)
	{
		listeners.add(l);
	}

	private void fire()
	{
		for (Runnable l : listeners)
		{
			try
			{
				l.run();
			}
			catch (RuntimeException e)
			{
				log.warn("a recipe listener failed", e);
			}
		}
	}
}
