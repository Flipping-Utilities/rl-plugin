package com.flippingutilities.ui.statistics.recipes.customrecipes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Item name search for the custom recipe editor (#69). Every item is searchable and the best matches come first:
 * exact name, then names starting with the query, then a word starting with it, then names containing it; shorter
 * names first within a rank. "4151" or "id:4151" finds an item by id. Pure (no client access), so it is unit-tested.
 */
public final class ItemSearch
{
	public static final int COINS = 995;

	private ItemSearch()
	{
	}

	/** One searchable item. */
	public static final class Entry
	{
		final int id;
		final String name;
		final String lower;
		final boolean tradeable;
		final boolean noted;

		public Entry(int id, String name, boolean tradeable, boolean noted)
		{
			this.id = id;
			this.name = name;
			this.lower = name.toLowerCase(Locale.ROOT);
			this.tradeable = tradeable;
			this.noted = noted;
		}

		public int getId()
		{
			return id;
		}

		public String getName()
		{
			return name;
		}

		public boolean isTradeable()
		{
			return tradeable;
		}
	}

	/**
	 * @param includeUntradeable include items that can't be traded on the GE (coins are always included)
	 * @param includeNoted       include noted variants
	 */
	public static List<Entry> search(List<Entry> index, String query, int limit, boolean includeUntradeable, boolean includeNoted)
	{
		String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
		List<Entry> out = new ArrayList<>();
		if (q.isEmpty())
		{
			return out;
		}
		Integer id = parseId(q);
		if (id != null)
		{
			for (Entry e : index)
			{
				if (e.id == id)
				{
					out.add(e);
				}
			}
		}
		List<Entry> hits = new ArrayList<>();
		for (Entry e : index)
		{
			if (rank(e, q) < 0 || (id != null && e.id == id))
			{
				continue;
			}
			if (e.id != COINS && ((!includeUntradeable && !e.tradeable) || (!includeNoted && e.noted)))
			{
				continue;
			}
			hits.add(e);
		}
		hits.sort(Comparator.<Entry>comparingInt(e -> rank(e, q))
			.thenComparing(e -> !e.tradeable)
			.thenComparingInt(e -> e.name.length())
			.thenComparing(e -> e.lower)
			.thenComparingInt(e -> e.id));
		for (Entry e : hits)
		{
			if (out.size() >= limit)
			{
				break;
			}
			out.add(e);
		}
		return out;
	}

	/** 0 exact, 1 prefix, 2 word prefix, 3 contains, -1 no match. */
	static int rank(Entry e, String q)
	{
		if (e.lower.equals(q))
		{
			return 0;
		}
		if (e.lower.startsWith(q))
		{
			return 1;
		}
		int at = e.lower.indexOf(q);
		if (at < 0)
		{
			return -1;
		}
		while (at >= 0)
		{
			char before = e.lower.charAt(at - 1 < 0 ? 0 : at - 1);
			if (at == 0 || !Character.isLetterOrDigit(before))
			{
				return 2;
			}
			at = e.lower.indexOf(q, at + 1);
		}
		return 3;
	}

	private static Integer parseId(String q)
	{
		String s = q.startsWith("id:") ? q.substring(3).trim() : q;
		if (s.isEmpty() || s.length() > 6)
		{
			return null;
		}
		for (int i = 0; i < s.length(); i++)
		{
			if (!Character.isDigit(s.charAt(i)))
			{
				return null;
			}
		}
		return Integer.parseInt(s);
	}
}
