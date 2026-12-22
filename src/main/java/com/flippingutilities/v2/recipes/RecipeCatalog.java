package com.flippingutilities.v2.recipes;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * One immutable, versioned recipe catalog (catalog.json, see docs/v2/recipes.md) with its lookups. The compiled-in copy
 * is the default; {@link RecipeCatalogService} may swap in a newer remote copy.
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
	private final List<CatalogRecipe> recipes;
	private final List<PotionDoses> potions;
	private final Map<String, String> aliases;

	private final Map<String, CatalogRecipe> byId = new LinkedHashMap<>();
	private final Map<Integer, List<CatalogRecipe>> producers = new HashMap<>();
	private final Map<Integer, List<CatalogRecipe>> consumers = new HashMap<>();
	private final Map<String, CatalogRecipe> byLegacyKey = new HashMap<>();
	private final Map<Integer, PotionDoses> potionOf = new HashMap<>();
	private List<String> problems = Collections.emptyList();

	private RecipeCatalog(File f)
	{
		this.format = f.format;
		this.game = f.game;
		this.version = f.version;
		this.builtAt = f.builtAt;
		this.hash = f.hash;
		this.recipes = Collections.unmodifiableList(f.recipes == null ? new ArrayList<>() : new ArrayList<>(f.recipes));
		this.potions = Collections.unmodifiableList(f.potions == null ? new ArrayList<>() : new ArrayList<>(f.potions));
		this.aliases = Collections.unmodifiableMap(f.aliases == null ? new HashMap<>() : new HashMap<>(f.aliases));
		for (CatalogRecipe r : recipes)
		{
			byId.put(r.getId(), r);
			for (RecipeComponent c : r.getOutputs())
			{
				if (!c.isByproduct() && !c.isCoins())
				{
					producers.computeIfAbsent(c.getItemId(), k -> new ArrayList<>()).add(r);
				}
			}
			for (RecipeComponent c : r.getInputs())
			{
				if (!c.isCoins())
				{
					consumers.computeIfAbsent(c.getItemId(), k -> new ArrayList<>()).add(r);
				}
			}
			for (String k : r.getLegacy())
			{
				byLegacyKey.putIfAbsent(k, r);
			}
		}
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
		return new RecipeCatalog(new File());
	}

	/** Parses and validates; throws {@link CatalogException} when the catalog must not be used. */
	public static RecipeCatalog parse(Gson gson, String json) throws CatalogException
	{
		File f;
		try
		{
			f = gson.fromJson(json, File.class);
		}
		catch (JsonParseException | IllegalStateException | NumberFormatException e)
		{
			throw new CatalogException("not a recipe catalog: " + e.getMessage());
		}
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
		if (f.recipes == null || f.recipes.isEmpty())
		{
			throw new CatalogException("catalog without recipes");
		}
		// one bad entry is dropped on its own; the rest of the catalog stays usable (review M23)
		List<String> problems = new ArrayList<>();
		Set<String> ids = new HashSet<>();
		List<CatalogRecipe> valid = new ArrayList<>();
		for (CatalogRecipe r : f.recipes)
		{
			if (r == null)
			{
				problems.add("null recipe");
				continue;
			}
			List<String> p = r.problems();
			if (p.isEmpty() && !ids.add(r.getId()))
			{
				p = Collections.singletonList("duplicate id " + r.getId());
			}
			if (p.isEmpty())
			{
				valid.add(r);
			}
			else
			{
				problems.add(p.get(0));
			}
		}
		if (valid.isEmpty())
		{
			throw new CatalogException("no valid recipe" + (problems.isEmpty() ? "" : ", first problem: " + problems.get(0)));
		}
		f.recipes = valid;
		f.potions = validPotions(f.potions, problems);
		RecipeCatalog c = new RecipeCatalog(f);
		c.problems = Collections.unmodifiableList(problems);
		return c;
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
			CatalogRecipe r = byId.get(cur);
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
		return Optional.ofNullable(byLegacyKey.get(v1Key));
	}

	/** Recipes with this item as a main output. */
	public List<CatalogRecipe> producersOf(int itemId)
	{
		return Collections.unmodifiableList(producers.getOrDefault(itemId, Collections.emptyList()));
	}

	/** Recipes with this item as an input. */
	public List<CatalogRecipe> consumersOf(int itemId)
	{
		return Collections.unmodifiableList(consumers.getOrDefault(itemId, Collections.emptyList()));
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
		for (CatalogRecipe r : recipes)
		{
			m.merge(r.getFamily(), 1, Integer::sum);
		}
		return m;
	}

	@Override
	public String toString()
	{
		return "RecipeCatalog v" + version + " (" + recipes.size() + " recipes, " + hash + ")";
	}

	/** The JSON file layout. */
	static final class File
	{
		int format;
		String game;
		int version;
		String builtAt;
		String hash;
		Map<String, String> aliases;
		List<PotionDoses> potions;
		List<CatalogRecipe> recipes;
	}

	public static final class CatalogException extends Exception
	{
		public CatalogException(String message)
		{
			super(message);
		}
	}
}
