package com.flippingutilities.v2.model;

import lombok.Builder;
import lombok.Value;

/**
 * A non-GE inventory change ({@code k = "m"}): an upsert, last line wins; editing or deleting one voids the
 * transactions using it. {@code qty > 0} is an inflow (a lot; value = its cost), {@code qty < 0} an outflow
 * (value = its proceeds). A null value is unknown, never zero.
 */
@Value
@Builder(toBuilder = true)
public class MovementRecord implements LedgerRecord
{
	String id;
	String account;
	int itemId;
	long qty;
	Long value;
	MovementKind type;
	long at;
	/** Inflow: the pool its units go to (null = default). Outflow: the pool to consume (null = default). */
	Pool pool;
	Origin origin;
	/** Free text. Never auto-filled with a player-trade counterparty. */
	String note;
	boolean deleted;
	Long modifiedAt;
	String extra;

	@Override
	public String kind()
	{
		return Kinds.MOVEMENT;
	}

	public String ref()
	{
		return Refs.movement(id);
	}

	public boolean isInflow()
	{
		return qty > 0;
	}
}
