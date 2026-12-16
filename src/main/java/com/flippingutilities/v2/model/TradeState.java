package com.flippingutilities.v2.model;

/**
 * State of a GE order, as in the sync contract.
 */
public enum TradeState implements WireEnum
{
	/** The offer is still in a slot. */
	ACTIVE("ACTIVE"),
	/** Fully filled. */
	COMPLETE("COMPLETE"),
	/** Cancelled (possibly partly filled). */
	CANCELLED("CANCELLED");

	private final String wire;

	TradeState(String wire)
	{
		this.wire = wire;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static TradeState fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
