package com.flippingutilities.v2.model;

import java.util.regex.Pattern;

/**
 * Source refs used by legs: {@code f:<tradeId>:<seq>} for a fill record, {@code m:<movementId>} for a movement.
 * Ids are opaque strings of 1-64 characters from {@code [A-Za-z0-9_.-]} (UUIDs in practice, readable names in
 * fixtures), so a ref never needs escaping.
 */
public final class Refs
{
	public static final Pattern ID = Pattern.compile("[A-Za-z0-9_.\\-]{1,64}");
	private static final Pattern REF = Pattern.compile("(f:[A-Za-z0-9_.\\-]{1,64}:\\d{1,9}|m:[A-Za-z0-9_.\\-]{1,64})");

	private Refs()
	{
	}

	public static String fill(String tradeId, int seq)
	{
		return "f:" + tradeId + ":" + seq;
	}

	public static String movement(String movementId)
	{
		return "m:" + movementId;
	}

	public static boolean isValidId(String id)
	{
		return id != null && ID.matcher(id).matches();
	}

	public static boolean isValid(String ref)
	{
		return ref != null && REF.matcher(ref).matches();
	}

	public static boolean isFill(String ref)
	{
		return ref.startsWith("f:");
	}

	public static boolean isMovement(String ref)
	{
		return ref.startsWith("m:");
	}

	/** Trade id of a fill ref, movement id of a movement ref. */
	public static String id(String ref)
	{
		if (isFill(ref))
		{
			return ref.substring(2, ref.lastIndexOf(':'));
		}
		return ref.substring(2);
	}

	/** Seq of a fill ref. */
	public static int seq(String ref)
	{
		if (!isFill(ref))
		{
			throw new IllegalArgumentException("not a fill ref: " + ref);
		}
		return Integer.parseInt(ref.substring(ref.lastIndexOf(':') + 1));
	}
}
