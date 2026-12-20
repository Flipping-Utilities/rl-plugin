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
	static final Pattern REF = Pattern.compile("(f:[A-Za-z0-9_.\\-]{1,64}:\\d{1,9}|m:[A-Za-z0-9_.\\-]{1,64})");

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

	/** Whether {@code id} matches {@link #ID}. Checked by hand: called for every id of every line read (a fresh PC's pull). */
	public static boolean isValidId(String id)
	{
		return id != null && idChars(id, 0, id.length());
	}

	/** Whether {@code ref} is a fill or movement ref ({@code REF}), checked by hand like {@link #isValidId}. */
	public static boolean isValid(String ref)
	{
		if (ref == null || ref.length() < 3 || ref.charAt(1) != ':')
		{
			return false;
		}
		if (ref.charAt(0) == 'm')
		{
			return idChars(ref, 2, ref.length());
		}
		if (ref.charAt(0) != 'f')
		{
			return false;
		}
		int colon = ref.lastIndexOf(':');
		int digits = ref.length() - colon - 1;
		if (colon <= 2 || digits < 1 || digits > 9 || !idChars(ref, 2, colon))
		{
			return false;
		}
		for (int i = colon + 1; i < ref.length(); i++)
		{
			char c = ref.charAt(i);
			if (c < '0' || c > '9')
			{
				return false;
			}
		}
		return true;
	}

	/** {@code [A-Za-z0-9_.-]{1,64}} over {@code s[from, to)}. */
	private static boolean idChars(String s, int from, int to)
	{
		int n = to - from;
		if (n < 1 || n > 64)
		{
			return false;
		}
		for (int i = from; i < to; i++)
		{
			char c = s.charAt(i);
			if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-'))
			{
				return false;
			}
		}
		return true;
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
