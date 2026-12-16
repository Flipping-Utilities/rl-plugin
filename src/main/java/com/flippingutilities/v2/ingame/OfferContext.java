package com.flippingutilities.v2.ingame;

import lombok.Builder;
import lombok.Value;

/**
 * The GE offer being set up, read on the client thread (item, side, the price/quantity currently entered, coins in
 * the inventory). Everything else the chips need comes from the {@code LiveSnapshot}.
 */
@Value
@Builder(toBuilder = true)
public class OfferContext
{
	int itemId;
	String itemName;
	boolean buy;
	/** Price per item currently entered in the offer, 0 when not set. */
	long price;
	/** Quantity currently entered, 0 when not set. */
	long quantity;
	/** Coins in the inventory. */
	long coins;
	/** The item's GE buy limit from the item stats, 0 when unknown. */
	int geLimit;
	long nowMs;
	/** Slot being modified (0-7), or -1 for a new offer. */
	@Builder.Default
	int slot = -1;
}
