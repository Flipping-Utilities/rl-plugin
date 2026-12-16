package com.flippingutilities.v2.model;

/**
 * Confidence of an Unresolved suggestion's best guess.
 */
public enum Confidence implements WireEnum
{
	/** Detector precision >= 90% (recipes, decants): eligible for Accept N sure guesses. */
	SURE("sure"),
	/** Probably right: one click to accept. */
	LIKELY("likely"),
	/** A hint: the user must check. */
	MAYBE("maybe");

	private final String wire;

	Confidence(String wire)
	{
		this.wire = wire;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static Confidence fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
