package com.flippingutilities.v2.recipes;

import com.google.gson.TypeAdapter;
import com.google.gson.annotations.JsonAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * An exact, positive rational quantity of a recipe component: 3, 0.2 (thread: one spool crafts five items), 1.075
 * (#78: 7.5% chance of an extra output) or 2/3. Decimals are parsed exactly, so scaling a recipe never drifts.
 * In JSON a quantity is a number when it is a terminating decimal, otherwise an "a/b" string.
 */
@JsonAdapter(Qty.Adapter.class)
public final class Qty implements Comparable<Qty>
{
	public static final Qty ONE = new Qty(1, 1);

	private final long num;
	private final long den;

	private Qty(long num, long den)
	{
		this.num = num;
		this.den = den;
	}

	public static Qty of(long n)
	{
		return of(n, 1);
	}

	public static Qty of(long n, long d)
	{
		if (d == 0)
		{
			throw new IllegalArgumentException("zero denominator");
		}
		if (d < 0)
		{
			n = -n;
			d = -d;
		}
		long g = gcd(Math.abs(n), d);
		return new Qty(n / g, d / g);
	}

	/** "3", "0.2", "1.075", "2/3". */
	public static Qty parse(String s)
	{
		s = s.trim();
		int slash = s.indexOf('/');
		if (slash >= 0)
		{
			return of(Long.parseLong(s.substring(0, slash).trim()), Long.parseLong(s.substring(slash + 1).trim()));
		}
		BigDecimal bd = new BigDecimal(s);
		if (bd.scale() <= 0)
		{
			return of(bd.longValueExact());
		}
		BigInteger unscaled = bd.unscaledValue();
		return of(unscaled.longValueExact(), BigInteger.TEN.pow(bd.scale()).longValueExact());
	}

	public long num()
	{
		return num;
	}

	public long den()
	{
		return den;
	}

	public boolean isInteger()
	{
		return den == 1;
	}

	public boolean isPositive()
	{
		return num > 0;
	}

	public double toDouble()
	{
		return (double) num / den;
	}

	public Qty times(Qty o)
	{
		long g1 = gcd(Math.abs(num), o.den);
		long g2 = gcd(Math.abs(o.num), den);
		return of(Math.multiplyExact(num / g1, o.num / g2), Math.multiplyExact(den / g2, o.den / g1));
	}

	public Qty times(long n)
	{
		return times(of(n));
	}

	public Qty dividedBy(Qty o)
	{
		return times(of(o.den, o.num));
	}

	public Qty plus(Qty o)
	{
		long l = lcm(den, o.den);
		return of(Math.addExact(Math.multiplyExact(num, l / den), Math.multiplyExact(o.num, l / o.den)), l);
	}

	/** Largest integer <= this. */
	public long floor()
	{
		return Math.floorDiv(num, den);
	}

	/** Nearest integer, halves away from zero. */
	public long round()
	{
		return BigDecimal.valueOf(num).divide(BigDecimal.valueOf(den), 0, java.math.RoundingMode.HALF_UP).longValueExact();
	}

	@Override
	public int compareTo(Qty o)
	{
		return BigInteger.valueOf(num).multiply(BigInteger.valueOf(o.den))
			.compareTo(BigInteger.valueOf(o.num).multiply(BigInteger.valueOf(den)));
	}

	@Override
	public boolean equals(Object o)
	{
		return o instanceof Qty && ((Qty) o).num == num && ((Qty) o).den == den;
	}

	@Override
	public int hashCode()
	{
		return Long.hashCode(num) * 31 + Long.hashCode(den);
	}

	/** True when the decimal expansion terminates (the denominator only has factors 2 and 5). */
	public boolean isDecimal()
	{
		long d = den;
		while (d % 2 == 0)
		{
			d /= 2;
		}
		while (d % 5 == 0)
		{
			d /= 5;
		}
		return d == 1;
	}

	/** "3", "0.2", or "2/3": the JSON form, also used in the editor. */
	@Override
	public String toString()
	{
		if (den == 1)
		{
			return Long.toString(num);
		}
		if (isDecimal())
		{
			return BigDecimal.valueOf(num).divide(BigDecimal.valueOf(den)).stripTrailingZeros().toPlainString();
		}
		return num + "/" + den;
	}

	static long gcd(long a, long b)
	{
		while (b != 0)
		{
			long t = a % b;
			a = b;
			b = t;
		}
		return a == 0 ? 1 : a;
	}

	static long lcm(long a, long b)
	{
		return Math.multiplyExact(a / gcd(a, b), b);
	}

	public static final class Adapter extends TypeAdapter<Qty>
	{
		@Override
		public void write(JsonWriter out, Qty q) throws IOException
		{
			if (q == null)
			{
				out.nullValue();
			}
			else if (q.isDecimal())
			{
				out.value(new BigDecimal(q.toString()));
			}
			else
			{
				out.value(q.toString());
			}
		}

		@Override
		public Qty read(JsonReader in) throws IOException
		{
			if (in.peek() == JsonToken.NULL)
			{
				in.nextNull();
				return null;
			}
			// nextString() returns a number token's literal text, so decimals stay exact
			try
			{
				return parse(in.nextString());
			}
			catch (ArithmeticException | IllegalArgumentException e)
			{
				throw new IOException("bad quantity", e);
			}
		}
	}
}
