package com.flippingutilities.v2.storage.columns;

import java.nio.charset.StandardCharsets;

/** The canonical text of a uuid (36 characters, lower case) as 16 bytes, and back. */
final class Uuids
{
	static final int TEXT = 36;
	/** Bytes of a uuid kept together ({@link Column#UUID}); the other two have columns of their own. */
	private static final int RANDOM_BYTES = 14;
	private static final byte[] HEX = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);

	private Uuids()
	{
	}

	private static int digit(int c)
	{
		return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
	}

	private static boolean dash(int i)
	{
		return i == 8 || i == 13 || i == 18 || i == 23;
	}

	/** Whether canonical uuid text starts at {@code at} (upper case isn't canonical: it wouldn't come back). */
	static boolean at(byte[] text, int at, int end)
	{
		if (at < 0 || at + TEXT > end || text[at + 8] != '-' || text[at + 13] != '-')
		{
			return false;
		}
		for (int i = 0; i < TEXT; i++)
		{
			if (dash(i) ? text[at + i] != '-' : digit(text[at + i]) < 0)
			{
				return false;
			}
		}
		return true;
	}

	/** Whether the string ends with canonical uuid text. */
	static boolean endOf(String s)
	{
		int at = s.length() - TEXT;
		if (at < 0)
		{
			return false;
		}
		for (int i = 0; i < TEXT; i++)
		{
			char c = s.charAt(at + i);
			if (dash(i) ? c != '-' : digit(c) < 0)
			{
				return false;
			}
		}
		return true;
	}

	static void write(ColumnOut random, ColumnOut byte6, ColumnOut byte8, String uuid)
	{
		int k = 0;
		for (int i = 0; i < TEXT; i += 2)
		{
			if (dash(i))
			{
				i++;
			}
			(k == 6 ? byte6 : k == 8 ? byte8 : random).raw(digit(uuid.charAt(i)) << 4 | digit(uuid.charAt(i + 1)));
			k++;
		}
	}

	/** Copies uuid text into {@code out}; returns the position after it. */
	static int copy(String uuid, byte[] out, int at)
	{
		for (int i = 0; i < TEXT; i++)
		{
			out[at + i] = (byte) uuid.charAt(i);
		}
		return at + TEXT;
	}

	/** The text of the uuid with this number, after {@code prefix}. */
	@SuppressWarnings("deprecation")
	static String text(String prefix, ColumnIn random, ColumnIn byte6, ColumnIn byte8, int number)
	{
		byte[] out = new byte[TEXT];
		int k = 0;
		int at = random.p + number * RANDOM_BYTES;
		for (int i = 0; i < RANDOM_BYTES + 2; i++)
		{
			if (dash(k))
			{
				out[k++] = '-';
			}
			int v = i == 6 ? byte6.b[byte6.p + number] : i == 8 ? byte8.b[byte8.p + number] : random.b[at++];
			out[k++] = HEX[v >> 4 & 15];
			out[k++] = HEX[v & 15];
		}
		String uuid = new String(out, 0, 0, TEXT); // ASCII: nothing to decode
		return prefix.isEmpty() ? uuid : prefix + uuid;
	}
}
