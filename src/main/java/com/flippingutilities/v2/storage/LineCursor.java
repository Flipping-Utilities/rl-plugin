package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.WireEnum;
import java.util.Arrays;

/**
 * Reads the compact JSON the codec writes, straight from a line's text and without building a tree ({@link FastLines}).
 * It is strict on purpose: whatever the codec wouldn't write itself (spaces, escapes, fractions, {@code null}, a comma
 * too many) throws {@link Unusual}, and a cut line throws an index past its end, so that line goes to the general
 * parser, which decides what it means.
 */
final class LineCursor
{
	/** Not what the codec writes. Control flow: one instance, no stack trace. */
	static final class Unusual extends RuntimeException
	{
		static final Unusual INSTANCE = new Unusual();

		private Unusual()
		{
			super("not a line the fast decoder reads", null, false, false);
		}
	}

	/** {@link #firstKey} and {@link #nextKey} at the end of the object. */
	static final int END = 0;
	/** Digits that can't overflow a long; ids with more (account hashes) are strings. */
	private static final int MAX_DIGITS = 18;
	private static final int MAX_KEY = 4;

	private final String s;
	private int p;

	LineCursor(String s, int start)
	{
		this.s = s;
		this.p = start;
	}

	boolean atEnd()
	{
		return p == s.length();
	}

	void expect(char c)
	{
		if (s.charAt(p++) != c)
		{
			throw Unusual.INSTANCE;
		}
	}

	/** Enters an object: its first key ({@link #key}, the cursor at its value), or {@link #END} when it is empty. */
	int firstKey()
	{
		expect('{');
		if (s.charAt(p) == '}')
		{
			p++;
			return END;
		}
		return key();
	}

	/** After a value of an object: the next key, or {@link #END} past its closing brace. */
	int nextKey()
	{
		char c = s.charAt(p++);
		if (c == '}')
		{
			return END;
		}
		if (c != ',')
		{
			throw Unusual.INSTANCE;
		}
		return key();
	}

	/** A key of one to four ASCII characters as one number, 7 bits per character: the label of a {@code switch}. */
	private int key()
	{
		expect('"');
		int k = 0;
		int n = 0;
		char c;
		while ((c = s.charAt(p++)) != '"')
		{
			if (c <= ' ' || c > '~' || c == '\\' || ++n > MAX_KEY)
			{
				throw Unusual.INSTANCE;
			}
			k = k << 7 | c;
		}
		if (n == 0)
		{
			throw Unusual.INSTANCE;
		}
		expect(':');
		return k;
	}

	/** Enters an array: whether it has an element. */
	boolean firstElement()
	{
		expect('[');
		if (s.charAt(p) == ']')
		{
			p++;
			return false;
		}
		return true;
	}

	/** After an element of an array: whether another follows. */
	boolean nextElement()
	{
		char c = s.charAt(p++);
		if (c != ',' && c != ']')
		{
			throw Unusual.INSTANCE;
		}
		return c == ',';
	}

	long num()
	{
		boolean negative = s.charAt(p) == '-';
		int from = negative ? p + 1 : p;
		int i = from;
		long v = 0;
		char c;
		while ((c = s.charAt(i)) >= '0' && c <= '9')
		{
			v = v * 10 + (c - '0');
			i++;
		}
		int digits = i - from;
		if (digits == 0 || digits > MAX_DIGITS || (digits > 1 && s.charAt(from) == '0'))
		{
			throw Unusual.INSTANCE;
		}
		p = i;
		return negative ? -v : v;
	}

	int integer()
	{
		long v = num();
		if (v != (int) v)
		{
			throw Unusual.INSTANCE;
		}
		return (int) v;
	}

	int[] integers()
	{
		int[] out = new int[4];
		int n = 0;
		for (boolean more = firstElement(); more; more = nextElement())
		{
			if (n == out.length)
			{
				out = Arrays.copyOf(out, n * 2);
			}
			out[n++] = integer();
		}
		return Arrays.copyOf(out, n);
	}

	boolean bool()
	{
		if (s.startsWith("true", p))
		{
			p += 4;
			return true;
		}
		if (s.startsWith("false", p))
		{
			p += 5;
			return false;
		}
		throw Unusual.INSTANCE;
	}

	/** A string without escapes. */
	String str()
	{
		expect('"');
		int from = p;
		char c;
		while ((c = s.charAt(p++)) != '"')
		{
			if (c == '\\')
			{
				throw Unusual.INSTANCE;
			}
		}
		return s.substring(from, p - 1);
	}

	/** {@link #str}, but the given constant when it is one of the usual values (nothing is copied then). */
	String str(String... usual)
	{
		for (String u : usual)
		{
			if (take(u))
			{
				return u;
			}
		}
		return str();
	}

	<E extends WireEnum> E en(E[] values)
	{
		for (E e : values)
		{
			if (take(e.wire()))
			{
				return e;
			}
		}
		throw Unusual.INSTANCE;
	}

	/** Moves past {@code "text"} when that is the string here. */
	private boolean take(String text)
	{
		int end = p + 1 + text.length();
		if (end >= s.length() || s.charAt(p) != '"' || s.charAt(end) != '"' || !s.startsWith(text, p + 1))
		{
			return false;
		}
		p = end + 1;
		return true;
	}
}
