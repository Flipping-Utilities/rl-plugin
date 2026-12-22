package com.flippingutilities.v2.recipes;

import com.google.gson.Gson;

import java.io.Reader;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * One immutable, versioned recipe catalog (catalog.json, see docs/v2/recipes.md) with its lookups. The compiled-in copy
 * is the default; {@link RecipeCatalogService} may swap in a newer remote copy.
 *
 * <p>The recipes are kept packed ({@link PackedRecipes}): the {@link CatalogRecipe}s handed out are made on demand, so
 * compare them with {@code equals}, not {@code ==}.
 */
public final class RecipeCatalog
{
	/** The newest catalog format this plugin reads. A remote catalog with a higher format is ignored. */
	public static final int SUPPORTED_FORMAT = 1;
	public static final String GAME = "osrs";
	private static final int MAX_ALIAS_HOPS = 16;
	/** Most doses of a potion (the game has up to 4; some are 6). */
	static final int MAX_DOSE = 16;

	private final int format;
	private final String game;
	private final int version;
	private final String builtAt;
	private final String hash;
	private final PackedRecipes recipes;
	private final List<PotionDoses> potions;
	private final Map<String, String> aliases;

	private final Map<Integer, PotionDoses> potionOf = new HashMap<>();
	private final List<String> problems;
	/** The detectors ask for the same items many times in a row. */
	private final AtomicReferenceArray<Recent> producers = new AtomicReferenceArray<>(RECENT);
	private final AtomicReferenceArray<Recent> consumers = new AtomicReferenceArray<>(RECENT);
	private static final int RECENT = 64;

	/** The recipes last made for an item (one item per slot). */
	private static final class Recent
	{
		final int itemId;
		final List<CatalogRecipe> recipes;

		Recent(int itemId, List<CatalogRecipe> recipes)
		{
			this.itemId = itemId;
			this.recipes = recipes;
		}
	}

	private RecipeCatalog(CatalogReader f, List<PotionDoses> potions)
	{
		this.format = f == null ? 0 : f.format;
		this.game = f == null ? null : f.game;
		this.version = f == null ? 0 : f.version;
		this.builtAt = f == null ? null : f.builtAt;
		this.hash = f == null ? null : f.hash;
		this.recipes = f == null ? new PackedRecipes.Builder().build() : f.recipes;
		this.potions = Collections.unmodifiableList(potions);
		this.aliases = f == null || f.aliases == null ? Collections.emptyMap() : Collections.unmodifiableMap(new HashMap<>(f.aliases));
		this.problems = f == null ? Collections.emptyList() : Collections.unmodifiableList(f.problems);
		for (PotionDoses p : potions)
		{
			for (PotionDoses.Dose d : p.getDoses())
			{
				potionOf.put(d.getId(), p);
			}
		}
	}

	/** No recipes: what the plugin runs with when the compiled-in catalog can't be loaded (recipes are off). */
	public static RecipeCatalog empty()
	{
		return new RecipeCatalog(null, Collections.emptyList());
	}

	/** Parses and validates; throws {@link CatalogException} when the catalog must not be used. */
	public static RecipeCatalog parse(Gson gson, String json) throws CatalogException
	{
		return parse(gson, new StringReader(json));
	}

	/** {@link #parse(Gson, String)} without holding the whole text. A failing reader is a {@link CatalogException} too. */
	public static RecipeCatalog parse(Gson gson, Reader json) throws CatalogException
	{
		CatalogReader f = CatalogReader.read(gson, json);
		if (f == null)
		{
			throw new CatalogException("empty catalog");
		}
		if (f.format < 1 || f.format > SUPPORTED_FORMAT)
		{
			throw new CatalogException("unsupported catalog format " + f.format);
		}
		if (!GAME.equals(f.game))
		{
			throw new CatalogException("catalog for game " + f.game);
		}
		if (f.version < 1)
		{
			throw new CatalogException("catalog without a version");
		}
		if (f.listed == 0)
		{
			throw new CatalogException("catalog without recipes");
		}
		// one bad entry is dropped on its own; the rest of the catalog stays usable (review M23)
		if (f.recipes == null)
		{
			throw new CatalogException("no valid recipe, first problem: " + f.problems.get(0));
		}
		return new RecipeCatalog(f, validPotions(f.potions, f.problems));
	}

	/**
	 * Potion dose groups that are safe to use: item ids in range, doses 1 to {@link #MAX_DOSE}, at least two doses, no
	 * item or dose twice in a group and no item in two groups (a later group repeating an item is dropped).
	 */
	private static List<PotionDoses> validPotions(List<PotionDoses> potions, List<String> problems)
	{
		List<PotionDoses> out = new ArrayList<>();
		if (potions == null)
		{
			return out;
		}
		Set<Integer> seen = new HashSet<>();
		for (PotionDoses g : potions)
		{
			if (g == null)
			{
				problems.add("null potion group");
				continue;
			}
			Set<Integer> items = new HashSet<>();
			Set<Integer> doses = new HashSet<>();
			String bad = g.getDoses().size() < 2 ? "fewer than two doses" : null;
			for (PotionDoses.Dose d : g.getDoses())
			{
				if (d == null || d.getId() < 0 || d.getId() > CatalogRecipe.MAX_ITEM_ID || d.getDose() < 1 || d.getDose() > MAX_DOSE)
				{
					bad = "bad dose " + (d == null ? null : d.getId() + "x" + d.getDose());
				}
				else if (!items.add(d.getId()) || !doses.add(d.getDose()) || seen.contains(d.getId()))
				{
					bad = "item " + d.getId() + " or dose " + d.getDose() + " listed twice";
				}
			}
			if (bad != null)
			{
				problems.add("potion " + g.getName() + ": " + bad);
				continue;
			}
			seen.addAll(items);
			out.add(g);
		}
		return out;
	}

	public int getFormat()
	{
		return format;
	}

	public String getGame()
	{
		return game;
	}

	public int getVersion()
	{
		return version;
	}

	public String getBuiltAt()
	{
		return builtAt;
	}

	public String getHash()
	{
		return hash;
	}

	/** Every recipe, in catalog order; each is made when read, so go through it once instead of keeping it. */
	public List<CatalogRecipe> getRecipes()
	{
		return recipes;
	}

	public List<PotionDoses> getPotions()
	{
		return potions;
	}

	public Map<String, String> getAliases()
	{
		return aliases;
	}

	/** The recipe with this id, following aliases of retired ids. Empty when unknown or retired without replacement. */
	public Optional<CatalogRecipe> resolve(String id)
	{
		String cur = id;
		for (int hop = 0; hop <= MAX_ALIAS_HOPS && cur != null; hop++)
		{
			CatalogRecipe r = recipes.byId(cur);
			if (r != null)
			{
				return Optional.of(r);
			}
			if (!aliases.containsKey(cur))
			{
				return Optional.empty();
			}
			cur = aliases.get(cur);
		}
		return Optional.empty();
	}

	/** The recipe that replaced this v1 recipe key ("id:qty,...|id:qty"), if the catalog changed it. */
	public Optional<CatalogRecipe> byLegacyKey(String v1Key)
	{
		return Optional.ofNullable(recipes.byLegacyKey(v1Key));
	}

	/** Recipes with this item as a main output. */
	public List<CatalogRecipe> producersOf(int itemId)
	{
		return recent(producers, itemId, PackedRecipes.Role.PRODUCT);
	}

	/** Recipes with this item as an input. */
	public List<CatalogRecipe> consumersOf(int itemId)
	{
		return recent(consumers, itemId, PackedRecipes.Role.INGREDIENT);
	}

	private List<CatalogRecipe> recent(AtomicReferenceArray<Recent> cache, int itemId, PackedRecipes.Role role)
	{
		int slot = itemId & RECENT - 1;
		Recent r = cache.get(slot);
		if (r == null || r.itemId != itemId)
		{
			r = new Recent(itemId, Collections.unmodifiableList(recipes.with(itemId, role)));
			cache.set(slot, r);
		}
		return r.recipes;
	}

	/** Whether {@link #producersOf} has a recipe, without making it. */
	public boolean isProduct(int itemId)
	{
		return recipes.has(itemId, PackedRecipes.Role.PRODUCT);
	}

	/** Whether {@link #consumersOf} has a recipe, without making it. */
	public boolean isIngredient(int itemId)
	{
		return recipes.has(itemId, PackedRecipes.Role.INGREDIENT);
	}

	/** Recipes with this item anywhere, coins and by-products too, in catalog order. */
	public List<CatalogRecipe> recipesWith(int itemId)
	{
		return recipes.with(itemId, PackedRecipes.Role.ANY);
	}

	public Optional<PotionDoses> potionOf(int itemId)
	{
		return Optional.ofNullable(potionOf.get(itemId));
	}

	/** Entries dropped as invalid when this catalog was parsed (one problem each), for the log. */
	public List<String> getProblems()
	{
		return problems;
	}

	public int size()
	{
		return recipes.size();
	}

	/** Recipe count per family. */
	public Map<String, Integer> familyCounts()
	{
		Map<String, Integer> m = new java.util.TreeMap<>();
		for (int r = 0; r < recipes.size(); r++)
		{
			m.merge(recipes.family(r), 1, Integer::sum);
		}
		return m;
	}

	@Override
	public String toString()
	{
		return "RecipeCatalog v" + version + " (" + recipes.size() + " recipes, " + hash + ")";
	}

	public static final class CatalogException extends Exception
	{
		public CatalogException(String message)
		{
			super(message);
		}
	}
}
