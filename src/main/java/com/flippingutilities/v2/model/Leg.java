package com.flippingutilities.v2.model;

import lombok.Value;

/**
 * Units {@code [from, to)} of a source (fill or movement, by ref) taking part in a transaction. Encoded as the array
 * {@code [ref, from, to]}. Its gp value is never stored: it is the conserving share
 * {@code floor(T*to/Q) - floor(T*from/Q)} of the source total T over its Q units (likewise its tax), so any
 * partition of a source adds up to exactly T.
 */
@Value
public class Leg
{
	String ref;
	long from;
	long to;

	public static Leg of(String ref, long from, long to)
	{
		return new Leg(ref, from, to);
	}

	public long qty()
	{
		return to - from;
	}

	public boolean overlaps(Leg o)
	{
		return ref.equals(o.ref) && from < o.to && o.from < to;
	}

	@Override
	public String toString()
	{
		return ref + "[" + from + "," + to + ")";
	}
}
