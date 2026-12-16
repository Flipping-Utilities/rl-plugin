package com.flippingutilities.v2.model;

/**
 * Kind of a transaction (the realized event). There is no margin kind: margin checks were removed in 2.0.
 */
public enum TxKind implements WireEnum
{
	/** Outflow funded by earlier inflows of one pool (causal FIFO, or a user pairing). */
	FLIP("flip"),
	/** Sell funded by a LATER buy: the item went back to the holding it was sold from (awaiting_rebuy until the re-buy). */
	REVERSE("reverse"),
	/** Inputs of several items turned into an output (sold units and/or crafted lots), possibly through a tree of nested recipes. */
	RECIPE("recipe"),
	/** Units turned into coins with high alchemy (output = an alch movement valued at the coins received). */
	ALCH("alch"),
	/** Units given in a player trade (output = a player-trade movement; value = what was received, null if unknown). */
	TRADE("trade"),
	/** Units moved to another account at cost (profit 0); the receiving account books a transfer inflow movement. */
	TRANSFER("transfer"),
	/** Mark as gone / used up: units leave with no proceeds; booked as a loss or closed with no profit change. */
	WRITEOFF("writeoff"),
	/** Sale of units the player produced (no buy): no profit by default, or tracked at cost 0 / market value when opted in. */
	PRODUCED("produced");

	private final String wire;

	TxKind(String wire)
	{
		this.wire = wire;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static TxKind fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
