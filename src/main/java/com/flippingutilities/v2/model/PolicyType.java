package com.flippingutilities.v2.model;

/**
 * Type of a policy record: an account- or item-level setting the matcher reads.
 */
public enum PolicyType implements WireEnum
{
	/** Sales that no lot funds are produced items, booked with the produced mode. */
	PRODUCED("produced"),
	/** Buys are used up on arrival (expense): each buy fill becomes a writeoff (loss, reason consumed) at once. */
	CONSUMED("consumed"),
	/** Default pool of new inflows (buys, + movements). */
	POOL("pool"),
	/** Pools a sell may consume, in order. */
	SELL("sell"),
	/** One-shot: the next n sold units consume Investments (merch) first, then the sell pools. */
	MERCH_NEXT("merch_next");

	private final String wire;

	PolicyType(String wire)
	{
		this.wire = wire;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static PolicyType fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
