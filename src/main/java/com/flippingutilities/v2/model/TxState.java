package com.flippingutilities.v2.model;

/**
 * State of a transaction. Only reverse flips can be open.
 */
public enum TxState implements WireEnum
{
	/** Recognized. The default, omitted on the wire. */
	CLOSED("closed"),
	/** Open short: a reverse flip whose re-buy hasn't happened. No inputs, cost and profit null. */
	AWAITING_REBUY("awaiting_rebuy");

	private final String wire;

	TxState(String wire)
	{
		this.wire = wire;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static TxState fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
