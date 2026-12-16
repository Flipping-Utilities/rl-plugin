package com.flippingutilities.v2.model;

/**
 * How sales of produced items (no buy: the player made them) are booked.
 */
public enum ProducedMode implements WireEnum
{
	/** Default: the sale is burned. Closed at cost = proceeds - tax, profit 0, kept out of flip profit and out of Unresolved. */
	NONE("none"),
	/** Opt-in: cost 0, profit = proceeds - tax. */
	ZERO("zero"),
	/** Opt-in: cost = market unit value at production x qty (stored on the transaction), profit = proceeds - tax - cost. */
	MARKET("market");

	private final String wire;

	ProducedMode(String wire)
	{
		this.wire = wire;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static ProducedMode fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
