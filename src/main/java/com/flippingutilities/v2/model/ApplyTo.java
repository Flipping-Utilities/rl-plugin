package com.flippingutilities.v2.model;

/**
 * Scope of a standing rule or a policy.
 */
public enum ApplyTo implements WireEnum
{
	/** Only data whose order time is at or after the record's effective time. */
	FUTURE("future"),
	/** Everything, through a previewed recalculation from the earliest matching data. */
	FUTURE_AND_PAST("future+past");

	private final String wire;

	ApplyTo(String wire)
	{
		this.wire = wire;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static ApplyTo fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
