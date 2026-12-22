package com.flippingutilities.v2.storage.fills;

import lombok.AllArgsConstructor;
import lombok.Value;

/** What one GE slot showed at login (from {@code client.getGrandExchangeOffers()}). */
@Value
@AllArgsConstructor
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
	/** Listed price per unit; 0 when not known (a snapshot kept by an older build). */
	long listedPrice;

	/** A snapshot without its listed price (unknown: matches any). */
	public SlotSnapshot(int slot, int itemId, boolean buy, long totalQty, long filledQty, long spent, boolean finished,
		boolean cancelled)
	{
		this(slot, itemId, buy, totalQty, filledQty, spent, finished, cancelled, 0);
	}

	public boolean isEmpty()
	{
		return itemId <= 0;
	}

	/**
	 * The order was listed at {@code price} as far as is known (either side 0 or less, or null: unknown). An order
	 * cancelled and listed again at another price while logged out is another order, even with the same item and size.
	 */
	public boolean samePrice(Long price)
	{
		return listedPrice <= 0 || price == null || price <= 0 || listedPrice == price;
	}
}
