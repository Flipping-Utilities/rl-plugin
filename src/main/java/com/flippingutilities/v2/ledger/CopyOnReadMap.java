package com.flippingutilities.v2.ledger;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * An unmodifiable map of {@code long[]} counters that hands out a copy of a value on every read (get, entries,
 * values). {@link LedgerSnapshot} is shared by every reader thread; with plain arrays one reader could change the
 * numbers every other reader (and the engine's next incremental snapshot) sees.
 */
final class CopyOnReadMap<K> extends AbstractMap<K, long[]>
{
	private final Map<K, long[]> m;

	private CopyOnReadMap(Map<K, long[]> m)
	{
		this.m = m;
	}

	/** {@code m} is kept, not copied: the caller hands it over and never changes it again. */
	static <K> Map<K, long[]> of(Map<K, long[]> m)
	{
		return m.isEmpty() ? Collections.emptyMap() : new CopyOnReadMap<>(m);
	}

	@Override
	public long[] get(Object key)
	{
		long[] v = m.get(key);
		return v == null ? null : v.clone();
	}

	@Override
	public boolean containsKey(Object key)
	{
		return m.containsKey(key);
	}

	@Override
	public int size()
	{
		return m.size();
	}

	@Override
	public boolean isEmpty()
	{
		return m.isEmpty();
	}

	@Override
	public Set<K> keySet()
	{
		return Collections.unmodifiableSet(m.keySet());
	}

	@Override
	public Set<Entry<K, long[]>> entrySet()
	{
		return new AbstractSet<Entry<K, long[]>>()
		{
			@Override
			public Iterator<Entry<K, long[]>> iterator()
			{
				Iterator<Entry<K, long[]>> it = m.entrySet().iterator();
				return new Iterator<Entry<K, long[]>>()
				{
					@Override
					public boolean hasNext()
					{
						return it.hasNext();
					}

					@Override
					public Entry<K, long[]> next()
					{
						Entry<K, long[]> e = it.next();
						return new SimpleImmutableEntry<>(e.getKey(), e.getValue().clone());
					}
				};
			}

			@Override
			public int size()
			{
				return m.size();
			}
		};
	}
}
