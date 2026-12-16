package com.flippingutilities.v2.model;

/**
 * What a write-off (Mark as gone) does to profit. The user picks it each time.
 */
public enum WriteoffMode implements WireEnum
{
	/** Count it as a loss: profit = -(cost + otherCost), null when the cost is unknown. */
	LOSS("loss"),
	/** Just close the holding: profit 0 whatever the cost (no profit change). */
	CLOSE("close");

	private final String wire;

	WriteoffMode(String wire)
	{
		this.wire = wire;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static WriteoffMode fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
