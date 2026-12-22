package com.flippingutilities.v2.ui.model;

import lombok.Builder;
import lombok.Value;

/** One of the 8 compact slot rows of the Trade tab. */
@Value
@Builder(toBuilder = true)
public class SlotRow
{
	int index;
	SlotState state;
	boolean buy;
	int itemId;
	String itemName;
	long filledQty;
	long totalQty;
	long listedPrice;
	/** gp past your offer when outbid. */
	long outbidBy;
	/** The wiki price your offer is compared with (instant-sell for a buy, instant-buy for a sell), or null when unknown. */
	Long marketPrice;
	/** Epoch ms of {@link #marketPrice}, or null when unknown: a verdict is only as fresh as this. */
	Long marketPriceAt;
	/** Profit after tax if the offer fills completely, or null when it can't be known. */
	Long profitIfFilled;
	/** Short reason when {@link #profitIfFilled} is null ("missing buy", "no wiki price"), or null. */
	String profitUnknownReason;
	/** Epoch ms of the last fill / change, or null when unknown (happened while logged out). */
	Long lastActivityAt;

	public static SlotRow empty(int index)
	{
		return SlotRow.builder().index(index).state(SlotState.EMPTY).build();
	}

	public boolean isEmpty()
	{
		return state == SlotState.EMPTY;
	}
}
