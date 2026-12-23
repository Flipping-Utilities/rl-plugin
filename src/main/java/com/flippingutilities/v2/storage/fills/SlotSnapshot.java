package com.flippingutilities.v2.storage.fills;

import com.flippingutilities.v2.model.SameOrder;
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

	public static SlotSnapshot empty(int slot)
	{
		return new SlotSnapshot(slot, 0, false, 0, 0, 0, false, false);
	}

	public boolean isEmpty()
	{
		return itemId <= 0;
	}

	SameOrder.Seen seen()
	{
		return SameOrder.Seen.builder().slot(slot).itemId(itemId).buy(buy).total(totalQty).filled(filledQty).spent(spent)
			.spentMax(spent).price(listedPrice).build();
	}
}
