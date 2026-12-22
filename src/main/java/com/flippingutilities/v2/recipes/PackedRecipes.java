package com.flippingutilities.v2.recipes;

import java.nio.charset.StandardCharsets;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;

/**
 * The recipes of a catalog in a few number arrays (about 0.3 MB instead of the 4 MB of {@link CatalogRecipe} objects,
 * lists and lookup maps). A {@link CatalogRecipe} is made when someone asks for one; two for the same recipe are equal,
 * not the same object. Immutable, for any thread.
 */
final class PackedRecipes extends AbstractList<CatalogRecipe> implements RandomAccess
{
	private static final int BYPRODUCT = 1 << 30;
	private static final int NONE = -1;

	private final int size;
	/** Components of recipe r: inputs {@code [start[r], outStart[r])}, outputs {@code [outStart[r], start[r + 1])}. */
	private final int[] start;
	private final int[] outStart;
	/** Item id per component, with {@link #BYPRODUCT}. */
	private final int[] items;
	/** Index in {@link #amounts} per component: a catalog has under a hundred different amounts. */
	private final int[] amountOf;
	private final Qty[] amounts;
	/** Names as UTF-8, one after the other. */
	private final byte[] names;
	private final int[] nameStart;
	/** Index in {@link #texts} per recipe (0 is null). */
	private final int[] family;
	private final int[] note;
	private final String[] texts;
	/** Ids that aren't what {@link #derivedId} gives (none in the published catalog). */
	private final Map<Integer, String> otherIds;
	private final boolean[] flexible;
	/** 1.x keys and the recipe each belongs to, in recipe order. */
	private final String[] legacyKeys;
	private final int[] legacyRecipe;
	/** Open-addressed hash table of recipes by id. */
	private final int[] byId;
	/** Sorted item ids; the recipes with item i, in catalog order, are {@code itemRecipes[itemStart[i], itemStart[i + 1])}. */
	private final int[] itemIds;
	private final int[] itemStart;
	private final int[] itemRecipes;

	private PackedRecipes(Builder b)
	{
		size = b.size;
		start = Arrays.copyOf(b.start, size + 1);
		outStart = Arrays.copyOf(b.outStart, size);
		items = Arrays.copyOf(b.items, b.components);
		amountOf = Arrays.copyOf(b.amountOf, b.components);
		amounts = b.amounts.keySet().toArray(new Qty[0]);
		names = Arrays.copyOf(b.names, b.nameStart[size]);
		nameStart = Arrays.copyOf(b.nameStart, size + 1);
		family = Arrays.copyOf(b.family, size);
		note = Arrays.copyOf(b.note, size);
		texts = b.texts.keySet().toArray(new String[0]);
		otherIds = b.otherIds.isEmpty() ? Collections.emptyMap() : b.otherIds;
		flexible = Arrays.copyOf(b.flexible, size);
		legacyKeys = b.legacyKeys.toArray(new String[0]);
		legacyRecipe = b.legacyRecipes.stream().mapToInt(Integer::intValue).toArray();

		byId = new int[Integer.highestOneBit(Math.max(1, size) * 2 - 1) * 2];
		Arrays.fill(byId, NONE);
		for (int r = 0; r < size; r++)
		{
			int slot = slot(b.idHash[r]);
			while (byId[slot] != NONE)
			{
				slot = slot + 1 & byId.length - 1;
			}
			byId[slot] = r;
		}

		// (item, recipe) pairs, sorted: the recipes of an item stay in catalog order
		long[] pairs = new long[b.components];
		for (int r = 0; r < size; r++)
		{
			for (int c = start[r]; c < start[r + 1]; c++)
			{
				pairs[c] = (long) item(c) << 32 | r;
			}
		}
		Arrays.sort(pairs);
		int[] ids = new int[pairs.length];
		int[] starts = new int[pairs.length + 1];
		int[] recipes = new int[pairs.length];
		int n = 0;
		int k = 0;
		for (int i = 0; i < pairs.length; i++)
		{
			if (i > 0 && pairs[i] == pairs[i - 1])
			{
				continue; // listed twice in one recipe
			}
			int id = (int) (pairs[i] >> 32);
			if (n == 0 || ids[n - 1] != id)
			{
				ids[n] = id;
				starts[n++] = k;
			}
			recipes[k++] = (int) pairs[i];
		}
		starts[n] = k;
		itemIds = Arrays.copyOf(ids, n);
		itemStart = Arrays.copyOf(starts, n + 1);
		itemRecipes = Arrays.copyOf(recipes, k);
	}

	private int slot(int hash)
	{
		return Builder.mix(hash) & byId.length - 1;
	}

	private int item(int component)
	{
		return items[component] & ~BYPRODUCT;
	}

	private boolean byproduct(int component)
	{
		return (items[component] & BYPRODUCT) != 0;
	}

	@Override
	public int size()
	{
		return size;
	}

	@Override
	public CatalogRecipe get(int r)
	{
		if (r < 0 || r >= size)
		{
			throw new IndexOutOfBoundsException(r + " of " + size);
		}
		String name = new String(names, nameStart[r], nameStart[r + 1] - nameStart[r], StandardCharsets.UTF_8);
		return CatalogRecipe.packed(id(r), name, texts[family[r]], components(start[r], outStart[r]), components(outStart[r], start[r + 1]),
			flexible[r], texts[note[r]], legacy(r));
	}

	String family(int r)
	{
		return texts[family[r]];
	}

	private List<RecipeComponent> components(int from, int to)
	{
		RecipeComponent[] cs = new RecipeComponent[to - from];
		for (int c = from; c < to; c++)
		{
			cs[c - from] = new RecipeComponent(item(c), amounts[amountOf[c]], byproduct(c));
		}
		return Arrays.asList(cs);
	}

	private List<String> legacy(int r)
	{
		int i = Arrays.binarySearch(legacyRecipe, r);
		if (i < 0)
		{
			return null;
		}
		int to = i;
		while (i > 0 && legacyRecipe[i - 1] == r)
		{
			i--;
		}
		while (to < legacyRecipe.length && legacyRecipe[to] == r)
		{
			to++;
		}
		return Arrays.asList(legacyKeys).subList(i, to);
	}

	private String id(int r)
	{
		String other = otherIds.get(r);
		return other != null ? other : derivedId(new StringBuilder(32), items, start[r], outStart[r], start[r + 1]).toString();
	}

	/** {@link CatalogRecipe#catalogId}. */
	private static StringBuilder derivedId(StringBuilder sb, int[] items, int from, int outs, int to)
	{
		joinIds(sb.append(CatalogRecipe.CATALOG_PREFIX), items, from, outs);
		joinIds(sb.append('>'), items, outs, to);
		return sb;
	}

	/** Sorted distinct item ids, joined with dots. */
	private static void joinIds(StringBuilder sb, int[] items, int from, int to)
	{
		int last = NONE;
		for (int n = from; n < to; n++)
		{
			int next = Integer.MAX_VALUE;
			for (int c = from; c < to; c++)
			{
				int id = items[c] & ~BYPRODUCT;
				if (id > last && id < next)
				{
					next = id;
				}
			}
			if (next == Integer.MAX_VALUE)
			{
				return;
			}
			if (last != NONE)
			{
				sb.append('.');
			}
			sb.append(next);
			last = next;
		}
	}

	/** The recipe with this id, or null. */
	CatalogRecipe byId(String id)
	{
		if (id == null || size == 0)
		{
			return null;
		}
		for (int slot = slot(id.hashCode()); byId[slot] != NONE; slot = slot + 1 & byId.length - 1)
		{
			if (id(byId[slot]).equals(id))
			{
				return get(byId[slot]);
			}
		}
		return null;
	}

	/** The first recipe that lists this 1.x key, or null. */
	CatalogRecipe byLegacyKey(String key)
	{
		if (key == null)
		{
			return null;
		}
		for (int i = 0; i < legacyKeys.length; i++)
		{
			if (key.equals(legacyKeys[i]))
			{
				return get(legacyRecipe[i]);
			}
		}
		return null;
	}

	/** How an item takes part in a recipe. */
	enum Role
	{
		/** A main output: not coins, not a by-product. */
		PRODUCT,
		/** An input: not coins. */
		INGREDIENT,
		/** Anywhere in the recipe, coins and by-products too. */
		ANY
	}

	/** Recipes with this item in this role, in catalog order. */
	List<CatalogRecipe> with(int itemId, Role role)
	{
		int i = Arrays.binarySearch(itemIds, itemId);
		if (i < 0)
		{
			return Collections.emptyList();
		}
		List<CatalogRecipe> out = new ArrayList<>(itemStart[i + 1] - itemStart[i]);
		for (int k = itemStart[i]; k < itemStart[i + 1]; k++)
		{
			for (int n = times(itemRecipes[k], itemId, role); n > 0; n--)
			{
				out.add(get(itemRecipes[k]));
			}
		}
		return out;
	}

	/** Whether {@link #with} has a recipe, without making it. */
	boolean has(int itemId, Role role)
	{
		int i = Arrays.binarySearch(itemIds, itemId);
		for (int k = i < 0 ? 0 : itemStart[i]; i >= 0 && k < itemStart[i + 1]; k++)
		{
			if (times(itemRecipes[k], itemId, role) > 0)
			{
				return true;
			}
		}
		return false;
	}

	/** How many components of the recipe are the item in this role: a recipe listing it twice counts twice, as before. */
	private int times(int r, int itemId, Role role)
	{
		if (role == Role.ANY)
		{
			return 1;
		}
		if (itemId == RecipeComponent.COINS)
		{
			return 0;
		}
		int n = 0;
		for (int c = role == Role.PRODUCT ? outStart[r] : start[r]; c < (role == Role.PRODUCT ? start[r + 1] : outStart[r]); c++)
		{
			if (item(c) == itemId && (role == Role.INGREDIENT || !byproduct(c)))
			{
				n++;
			}
		}
		return n;
	}

	/** Collects recipes; {@link #add} takes any valid recipe, one after the other. */
	static final class Builder
	{
		private int size;
		private int components;
		private int[] start = new int[4097];
		private int[] outStart = new int[4096];
		private int[] items = new int[12288];
		private int[] amountOf = new int[12288];
		private byte[] names = new byte[1 << 17];
		private int[] nameStart = new int[4097];
		private int[] family = new int[4096];
		private int[] note = new int[4096];
		private boolean[] flexible = new boolean[4096];
		private int[] idHash = new int[4096];
		/** Hash table of recipes by id, to find duplicates while reading. */
		private int[] ids = new int[16384];
		private final Map<Qty, Integer> amounts = new java.util.LinkedHashMap<>();
		private final Map<String, Integer> texts = new java.util.LinkedHashMap<>();
		private final Map<Integer, String> otherIds = new HashMap<>();
		private final List<String> legacyKeys = new ArrayList<>();
		private final List<Integer> legacyRecipes = new ArrayList<>();
		private final StringBuilder scratch = new StringBuilder(64);

		Builder()
		{
			texts.put(null, 0);
			Arrays.fill(ids, NONE);
		}

		int size()
		{
			return size;
		}

		boolean hasId(String id)
		{
			int hash = id.hashCode();
			for (int slot = mix(hash) & ids.length - 1; ids[slot] != NONE; slot = slot + 1 & ids.length - 1)
			{
				int r = ids[slot];
				String other = otherIds.get(r);
				if (idHash[r] == hash && (other != null ? other.equals(id) : id.contentEquals(derived(r))))
				{
					return true;
				}
			}
			return false;
		}

		private StringBuilder derived(int r)
		{
			scratch.setLength(0);
			return derivedId(scratch, items, start[r], outStart[r], start[r + 1]);
		}

		private static int mix(int hash)
		{
			return hash ^ hash >>> 16;
		}

		/** Adds an input or output of the recipe {@link #add} will finish; inputs first. */
		void component(boolean output, int itemId, Qty qty, boolean byproduct)
		{
			if (!output)
			{
				outStart = room(outStart, size);
				outStart[size] = components + 1;
			}
			items = room(items, components);
			amountOf = room(amountOf, components);
			items[components] = itemId | (byproduct ? BYPRODUCT : 0);
			Integer a = amounts.get(qty);
			if (a == null)
			{
				a = amounts.size();
				amounts.put(qty, a);
			}
			amountOf[components++] = a;
		}

		/** Finishes a recipe whose components were added; its id is new ({@link #hasId}). */
		void add(String id, String name, String familyName, boolean flexibleRatio, String noteText, List<String> legacy)
		{
			int r = size++;
			start = room(start, r + 1);
			start[r + 1] = components;
			byte[] utf8 = name.getBytes(StandardCharsets.UTF_8);
			nameStart = room(nameStart, r + 1);
			nameStart[r + 1] = nameStart[r] + utf8.length;
			while (names.length < nameStart[r + 1])
			{
				names = Arrays.copyOf(names, names.length * 2);
			}
			System.arraycopy(utf8, 0, names, nameStart[r], utf8.length);
			family = room(family, r);
			family[r] = text(familyName);
			note = room(note, r);
			note[r] = text(noteText);
			if (r >= flexible.length)
			{
				flexible = Arrays.copyOf(flexible, flexible.length * 2);
			}
			flexible[r] = flexibleRatio;
			if (legacy != null)
			{
				for (String key : legacy)
				{
					legacyKeys.add(key);
					legacyRecipes.add(r);
				}
			}
			if (!id.contentEquals(derived(r)))
			{
				otherIds.put(r, id);
			}
			idHash = room(idHash, r);
			idHash[r] = id.hashCode();
			if (size * 2 > ids.length)
			{
				ids = new int[ids.length * 2];
				Arrays.fill(ids, NONE);
				for (int i = 0; i < r; i++)
				{
					index(i);
				}
			}
			index(r);
		}

		private void index(int r)
		{
			int slot = mix(idHash[r]) & ids.length - 1;
			while (ids[slot] != NONE)
			{
				slot = slot + 1 & ids.length - 1;
			}
			ids[slot] = r;
		}

		private int text(String s)
		{
			Integer i = texts.get(s);
			if (i == null)
			{
				i = texts.size();
				texts.put(s, i);
			}
			return i;
		}

		private static int[] room(int[] a, int index)
		{
			return index < a.length ? a : Arrays.copyOf(a, Math.max(index + 1, a.length * 2));
		}

		PackedRecipes build()
		{
			return new PackedRecipes(this);
		}
	}
}
