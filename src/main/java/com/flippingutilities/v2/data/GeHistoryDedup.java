package com.flippingutilities.v2.data;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Which GE history tab entries are already tracked (W9 A6, "add untracked trades"). The tab shows the account's last
 * completed offers without times, so an entry is matched by what it shows: item, side, quantity and price each. The
 * match is a <b>multiset</b> match: three identical entries against two tracked trades leave exactly one untracked,
 * and importing the same selection twice never adds a trade twice.
 *
 * <p>Existing trades should be the account's most recent completed trades ({@link #RECENT_TRADES} of them, newest
 * first): the tab holds at most 20, so an identical trade from months ago doesn't hide a new untracked one.
 */
public final class GeHistoryDedup
{
	/** How many recent completed trades of the account to match the tab against (twice the tab's size). */
	public static final int RECENT_TRADES = 40;

	/** What a tab entry or a tracked trade shows. Price is the pre-tax price each, floored like the tab's. */
	public static final class Key
	{
		final int itemId;
		final boolean buy;
		final long quantity;
		final long priceEach;

		public Key(int itemId, boolean buy, long quantity, long priceEach)
		{
			this.itemId = itemId;
			this.buy = buy;
			this.quantity = quantity;
			this.priceEach = priceEach;
		}

		@Override
		public boolean equals(Object o)
		{
			if (!(o instanceof Key))
			{
				return false;
			}
			Key k = (Key) o;
			return itemId == k.itemId && buy == k.buy && quantity == k.quantity && priceEach == k.priceEach;
		}

		@Override
		public int hashCode()
		{
			return Objects.hash(itemId, buy, quantity, priceEach);
		}

		@Override
		public String toString()
		{
			return (buy ? "buy " : "sell ") + quantity + " x " + itemId + " @ " + priceEach;
		}
	}

	private GeHistoryDedup()
	{
	}

	/**
	 * For each tab entry, whether it is already tracked. Entries consume tracked trades in tab order, so with
	 * duplicates the first ones count as tracked and the rest as untracked.
	 */
	public static boolean[] tracked(List<Key> tab, Collection<Key> existing)
	{
		Map<Key, Integer> left = counts(existing);
		boolean[] result = new boolean[tab.size()];
		for (int i = 0; i < tab.size(); i++)
		{
			Integer n = left.get(tab.get(i));
			if (n != null && n > 0)
			{
				result[i] = true;
				left.put(tab.get(i), n - 1);
			}
		}
		return result;
	}

	/**
	 * The indexes of the selected tab entries to write. Per distinct entry, the tab holds T copies, E are tracked, so
	 * T - E are untracked, and min(selected, T - E) are written, whichever copies were ticked. Run it right before
	 * writing, against the store as it is then, so a double click or a second import adds nothing.
	 */
	public static List<Integer> toImport(List<Key> tab, Collection<Integer> selected, Collection<Key> existing)
	{
		Map<Key, Integer> untracked = counts(tab);
		for (Map.Entry<Key, Integer> e : counts(existing).entrySet())
		{
			untracked.computeIfPresent(e.getKey(), (k, n) -> Math.max(0, n - e.getValue()));
		}
		List<Integer> out = new ArrayList<>();
		for (int i : new java.util.TreeSet<>(selected))
		{
			if (i < 0 || i >= tab.size())
			{
				continue;
			}
			Key k = tab.get(i);
			int n = untracked.getOrDefault(k, 0);
			if (n > 0)
			{
				out.add(i);
				untracked.put(k, n - 1);
			}
		}
		return out;
	}

	private static Map<Key, Integer> counts(Collection<Key> keys)
	{
		Map<Key, Integer> m = new HashMap<>();
		for (Key k : keys)
		{
			m.merge(k, 1, Integer::sum);
		}
		return m;
	}
}
