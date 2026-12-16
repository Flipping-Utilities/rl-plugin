package com.flippingutilities.v2.model;

/**
 * Who made a transaction.
 */
public enum Method implements WireEnum
{
	/** The 2.0 engine (automatic matching). A rematch may void and redo it. */
	V2("v2"),
	/** Explicit user intent (pairing, recipe, swap, review answer). Pinned: automatic matching never moves it. */
	USER("user"),
	/** A frozen v1 result (hybrid migration). Legs optional; exempt from causality. */
	LEGACY("legacy");

	private final String wire;

	Method(String wire)
	{
		this.wire = wire;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static Method fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
