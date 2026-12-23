package com.flippingutilities.v2.storage.v1;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToLongFunction;

/**
 * Things in the order of a time, apart by a key (a GE slot): what lies between two moments is found without looking at the rest.
 * An import asks that for every offer of the file, and a file can hold 180,000.
 */
final class Timeline<T>
{
	private final Map<Long, List<T>> byKey = new HashMap<>();
	/** Those in order: only what is asked for is sorted (after one 1.x save that is one slot of eight). */
	private final Set<Long> sorted = new HashSet<>();
	private final ToLongFunction<T> time;

	Timeline(Iterable<T> all, ToLongFunction<T> key, ToLongFunction<T> time)
	{
		this.time = time;
		for (T x : all)
		{
			byKey.computeIfAbsent(key.applyAsLong(x), k -> new ArrayList<>()).add(x);
		}
	}

	/** Everything of a key, by time. */
	List<T> of(long key)
	{
		List<T> l = byKey.getOrDefault(key, Collections.emptyList());
		if (l.size() > 1 && sorted.add(key))
		{
			l.sort(Comparator.comparingLong(time));
		}
		return l;
	}

	/** From {@code from} (included) to {@code to} (not included). */
	List<T> between(long key, long from, long to)
	{
		List<T> l = of(key);
		int a = firstAt(l, from);
		int b = firstAt(l, to);
		return a < b ? l.subList(a, b) : Collections.emptyList();
	}

	/** The first one after {@code after}, or null. */
	T next(long key, long after)
	{
		List<T> l = of(key);
		int i = after == Long.MAX_VALUE ? l.size() : firstAt(l, after + 1);
		return i < l.size() ? l.get(i) : null;
	}

	/** The index of the first one at {@code at} or later. */
	int firstAt(List<T> l, long at)
	{
		int lo = 0;
		int hi = l.size();
		while (lo < hi)
		{
			int mid = (lo + hi) >>> 1;
			if (time.applyAsLong(l.get(mid)) < at)
			{
				lo = mid + 1;
			}
			else
			{
				hi = mid;
			}
		}
		return lo;
	}
}
