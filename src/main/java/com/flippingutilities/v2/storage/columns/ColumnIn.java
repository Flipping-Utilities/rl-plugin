package com.flippingutilities.v2.storage.columns;

import java.nio.charset.StandardCharsets;

/** Reads what {@link ColumnOut} wrote. Reading past the end throws {@link IndexOutOfBoundsException}. */
final class ColumnIn
{
	final byte[] b;
	int p;

	ColumnIn(byte[] b, int from)
	{
		this.b = b;
		this.p = from;
	}

	int raw()
	{
		return b[p++];
	}

	long count()
	{
		byte x = b[p++];
		long v = x & 127;
		for (int shift = 7; x < 0; shift += 7)
		{
			x = b[p++];
			v |= (long) (x & 127) << shift;
		}
		return v;
	}

	/** A count that sizes an array or an offset. */
	int size()
	{
		long v = count();
		if (v < 0 || v > Integer.MAX_VALUE - 16)
		{
			throw new IndexOutOfBoundsException("a size of " + v);
		}
		return (int) v;
	}

	/** How many values follow here, each at least a byte: more than there are bytes left is damage. */
	int sizeOfRest()
	{
		int n = size();
		if (n > b.length - p)
		{
			throw new IndexOutOfBoundsException(n + " values in " + (b.length - p) + " bytes");
		}
		return n;
	}

	long num()
	{
		long v = count();
		return v >>> 1 ^ -(v & 1);
	}

	/** Passes over {@code n} counts or nums. */
	void skip(int n)
	{
		while (n > 0)
		{
			if (b[p++] >= 0)
			{
				n--;
			}
		}
	}

	long fixed32()
	{
		long v = 0;
		for (int i = 0; i < 4; i++)
		{
			v |= (long) (b[p++] & 255) << 8 * i;
		}
		return v;
	}

	String text(int len)
	{
		String s = new String(b, p, len, StandardCharsets.UTF_8);
		p += len;
		return s;
	}
}
