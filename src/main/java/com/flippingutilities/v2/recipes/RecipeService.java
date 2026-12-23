package com.flippingutilities.v2.recipes;

import com.flippingutilities.v2.settings.ProfileOptions;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import lombok.extern.slf4j.Slf4j;

/**
 * The recipes 2.0 uses: the catalog in use (compiled-in, or a newer one from {@link RecipeCatalogService}) and the
 * user's custom recipes. Custom recipes live in the profile options ({@code accountwide.json}): the v2 list
 * ({@code customRecipes}) is the source of truth, and the whole-number mirror ({@code localRecipes}) is written beside it
 * so a 1.x install still sees every recipe. 1.x recipes added since (a 1.x client wrote only the mirror) are taken in
 * at {@link #load} ({@link V1Recipes#migrate}). A 1.x client that is open while a recipe is removed or edited here
 * still has the old one and writes it back with its next save: what was removed is remembered ({@link #REMOVED}) and
 * isn't taken in again, until it is made again here.
 * <p>
 * Threading: reads are any thread (published immutable lists). Edits are any thread; the profile options write the
 * file on their IO thread.
 */
@Slf4j
public final class RecipeService
{
	public static final String CUSTOM = ProfileOptions.CUSTOM_RECIPES;
	public static final String LOCAL = "localRecipes";
	static final String REMOVED = ProfileOptions.REMOVED_RECIPES;
	/** How many removed recipes are remembered, the latest ones. */
	private static final int REMOVED_KEPT = 200;
	private static final Type LIST = new TypeToken<List<CatalogRecipe>>()
	{
	}.getType();
	private static final Type KEYS = new TypeToken<List<String>>()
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
			Set<String> removed = removed(profile);
			List<CatalogRecipe> merged = V1Recipes.migrate(profile.raw(LOCAL), before, removed, gson);
			custom = Collections.unmodifiableList(merged);
			boolean changed = !merged.equals(before);
			if (changed)
			{
				log.info("took in {} custom recipes from the 1.x list", merged.size() - before.size());
			}
			if (changed || V1Recipes.mirrorHasAny(profile.raw(LOCAL), removed, gson))
			{
				persist(merged, removed);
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
			Set<String> removed = removed(p);
			List<CatalogRecipe> now = V1Recipes.migrate(p.raw(LOCAL), base, removed, gson);
			changed = !now.equals(custom);
			if (changed)
			{
				custom = Collections.unmodifiableList(new ArrayList<>(now));
			}
			if (stored == null || !now.equals(base) || V1Recipes.mirrorHasAny(p.raw(LOCAL), removed, gson))
			{
				if (!now.equals(base))
				{
					log.info("took in {} custom recipes a 1.x client added", now.size() - base.size());
				}
				persist(now, removed);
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
			Set<String> removed = removed(options);
			if (at >= 0)
			{
				note(removed, l.set(at, recipe)); // a changed recipe is another one to 1.x
			}
			else
			{
				l.add(recipe);
			}
			custom = Collections.unmodifiableList(l);
			persist(l, removed);
		}
		fire();
		return true;
	}

	public boolean remove(String id)
	{
		synchronized (this)
		{
			Optional<CatalogRecipe> old = custom(id);
			if (!old.isPresent())
			{
				return false;
			}
			List<CatalogRecipe> l = new ArrayList<>(custom);
			l.removeIf(r -> r.getId().equals(id));
			custom = Collections.unmodifiableList(l);
			Set<String> removed = removed(options);
			note(removed, old.get());
			persist(l, removed);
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

	/** The 1.x keys of the recipes removed here, oldest first (a copy). */
	private static Set<String> removed(ProfileOptions p)
	{
		List<String> l = p == null ? null : p.get(REMOVED, KEYS);
		return l == null ? new LinkedHashSet<>() : new LinkedHashSet<>(l);
	}

	private static void note(Set<String> removed, CatalogRecipe old)
	{
		String key = V1Recipes.mirrorKey(old);
		if (key != null)
		{
			removed.remove(key);
			removed.add(key);
		}
	}

	/** Guarded by this. */
	private void persist(List<CatalogRecipe> list, Set<String> removed)
	{
		ProfileOptions p = options;
		if (p == null)
		{
			return;
		}
		// a recipe in use with the same 1.x entry (made again, or a copy): that entry isn't a removed one
		list.forEach(r -> removed.remove(V1Recipes.mirrorKey(r)));
		List<String> keys = new ArrayList<>(removed);
		keys = keys.subList(Math.max(0, keys.size() - REMOVED_KEPT), keys.size());
		// all in one change: a listener never sees the new v2 list with the old mirror
		java.util.Map<String, Object> both = new java.util.LinkedHashMap<>();
		both.put(REMOVED, keys.isEmpty() ? null : gson.toJsonTree(keys, KEYS));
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
