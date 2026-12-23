package com.flippingutilities.v2.storage.columns;

import java.util.Arrays;

/** A growing byte buffer: one column being written, or a header. */
final class ColumnOut
{
	private byte[] b = new byte[64];
	private int n;

	private void reserve(int more)
	{
		if (n + more > b.length)
		{
			b = Arrays.copyOf(b, Math.max(b.length * 2, n + more));
		}
	}

	void raw(int v)
	{
		reserve(1);
		b[n++] = (byte) v;
	}

	void bytes(byte[] from, int off, int len)
	{
		reserve(len);
		System.arraycopy(from, off, b, n, len);
		n += len;
	}

	void bytes(byte[] all)
	{
		bytes(all, 0, all.length);
	}

	/** 7 bits per byte, low bits first; {@code v} is read as unsigned (up to 10 bytes). */
	void count(long v)
	{
		reserve(10);
		while ((v & ~127L) != 0)
		{
			b[n++] = (byte) (v & 127 | 128);
			v >>>= 7;
		}
		b[n++] = (byte) v;
	}

	/** Like {@link #count}, with the sign in the lowest bit so that small negative numbers are short too. */
	void num(long v)
	{
		count(v << 1 ^ v >> 63);
	}

	void fixed32(long v)
	{
		for (int i = 0; i < 4; i++)
		{
			raw((int) (v >>> 8 * i));
		}
	}

	int size()
	{
		return n;
	}

	byte[] toBytes()
	{
		return Arrays.copyOf(b, n);
	}
}
