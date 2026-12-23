package com.flippingutilities.v2.model;

import java.math.BigInteger;

/**
 * The conserving split shared by plugin and site: the part of a total T over Q units that belongs to units
 * {@code [a, b)} is {@code floor(T*b/Q) - floor(T*a/Q)}. Consecutive ranges add up to exactly T. Exact for every
 * long (falls back to BigInteger on overflow). The 1.x flip math ({@code FlipCalculator}) uses this one too.
 */
public final class Shares
{
	private Shares()
	{
	}

	/**
	 * The part of a batch total T of Q units that belongs to units [a, b): floor(T*b/Q) - floor(T*a/Q). The parts of
	 * consecutive ranges always add up to T. Closed months store the difference to it: it must never change.
	 */
	public static long share(long total, long a, long b, long q)
	{
		return floorMulDiv(total, b, q) - floorMulDiv(total, a, q);
	}

	/** floor(x*y/d), exact for every long (BigInteger when x*y overflows). */
	public static long floorMulDiv(long x, long y, long d)
	{
		try
		{
			return Math.floorDiv(Math.multiplyExact(x, y), d);
		}
		catch (ArithmeticException overflow)
		{
			BigInteger[] qr = BigInteger.valueOf(x).multiply(BigInteger.valueOf(y)).divideAndRemainder(BigInteger.valueOf(d));
			BigInteger q = qr[0];
			if (qr[1].signum() != 0 && (qr[1].signum() < 0) != (d < 0))
			{
				q = q.subtract(BigInteger.ONE);
			}
			return q.longValueExact();
		}
	}

	/** Value of a leg of a source with {@code total} gp over {@code qty} units. */
	public static long of(long total, long qty, Leg leg)
	{
		return share(total, leg.getFrom(), leg.getTo(), qty);
	}
}
