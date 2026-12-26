package com.flippingutilities.v2.storage;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Open-addressing map from 64-bit id hashes to ints, so conversions and seals can map ~200k trade ids to their item
 * in a few MB instead of tens.
 */
public final class LongIntMap
{
	private static final long EMPTY = 0;

	private long[] keys;
	private int[] values;
	private int size;

	public LongIntMap(int expected)
	{
		int cap = Integer.highestOneBit(Math.max(16, expected * 2) - 1) << 1;
		keys = new long[cap];
		values = new int[cap];
	}

	/** 64-bit FNV-1a of the id's UTF-8 bytes, never 0. */
	public static long hash(String id)
	{
		long h = 0xcbf29ce484222325L;
		for (byte b : id.getBytes(StandardCharsets.UTF_8))
		{
			h ^= b & 0xff;
			h *= 0x100000001b3L;
		}
		return h == EMPTY ? 1 : h;
	}

	public void put(String id, int value)
	{
		put(hash(id), value);
	}

	public void put(long key, int value)
	{
		if ((size + 1) * 2 > keys.length)
		{
			grow();
		}
		int mask = keys.length - 1;
		int i = (int) (mix(key) & mask);
		while (keys[i] != EMPTY && keys[i] != key)
		{
			i = (i + 1) & mask;
		}
		if (keys[i] == EMPTY)
		{
			size++;
			keys[i] = key;
		}
		values[i] = value;
	}

	public int get(String id, int missing)
	{
		return get(hash(id), missing);
	}

	public int get(long key, int missing)
	{
		int mask = keys.length - 1;
		int i = (int) (mix(key) & mask);
		while (keys[i] != EMPTY)
		{
			if (keys[i] == key)
			{
				return values[i];
			}
			i = (i + 1) & mask;
		}
		return missing;
	}

	public int size()
	{
		return size;
	}

	public interface Each
	{
		void is(long key, int value);
	}

	public void forEach(Each each)
	{
		for (int i = 0; i < keys.length; i++)
		{
			if (keys[i] != EMPTY)
			{
				each.is(keys[i], values[i]);
			}
		}
	}

	private void grow()
	{
		long[] ok = keys;
		int[] ov = values;
		keys = new long[ok.length * 2];
		values = new int[ok.length * 2];
		size = 0;
		for (int i = 0; i < ok.length; i++)
		{
			if (ok[i] != EMPTY)
			{
				put(ok[i], ov[i]);
			}
		}
	}

	void clear()
	{
		Arrays.fill(keys, EMPTY);
		size = 0;
	}

	private static long mix(long k)
	{
		k ^= k >>> 33;
		k *= 0xff51afd7ed558ccdL;
		k ^= k >>> 33;
		return k;
	}
}
