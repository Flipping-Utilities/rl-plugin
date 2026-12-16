package com.flippingutilities.v2.storage.fills;

import lombok.Value;

/** What one GE slot showed at login (from {@code client.getGrandExchangeOffers()}). */
@Value
public class SlotSnapshot
{
	int slot;
	/** 0 when the slot is empty. */
	int itemId;
	boolean buy;
	long totalQty;
	long filledQty;
	/** gp exchanged so far, before tax. */
	long spent;
	/** True when the offer is finished (bought, sold or cancelled) but not collected yet. */
	boolean finished;
	boolean cancelled;

	public boolean isEmpty()
	{
		return itemId <= 0;
	}
}
