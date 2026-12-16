package com.flippingutilities.v2.model;

import com.flippingutilities.flips.FlipCalculator;

/**
 * The conserving split shared by plugin and site: the part of a total T over Q units that belongs to units
 * {@code [a, b)} is {@code floor(T*b/Q) - floor(T*a/Q)}. Consecutive ranges add up to exactly T. Exact for every
 * long (falls back to BigInteger on overflow).
 */
public final class Shares
{
	private Shares()
	{
	}

	public static long share(long total, long a, long b, long q)
	{
		return FlipCalculator.share(total, a, b, q);
	}

	/** Value of a leg of a source with {@code total} gp over {@code qty} units. */
	public static long of(long total, long qty, Leg leg)
	{
		return share(total, leg.getFrom(), leg.getTo(), qty);
	}
}
