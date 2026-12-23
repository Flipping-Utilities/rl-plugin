package com.flippingutilities.v2.ui.model;

import com.flippingutilities.v2.live.SlotView;
import lombok.Builder;
import lombok.Value;

/** A GE slot as the sidebar's Trade tab lists it and the overlay in the game draws it. */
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
	/** For a buy: the wiki price {@link #profitIfFilled} resells at, or null when unknown. */
	Long resalePrice;
	/** Short reason when {@link #profitIfFilled} is null ("missing buy", "no wiki price"), or null. */
	String profitUnknownReason;
	/** Epoch ms of the last fill / change, or null when unknown (happened while logged out). */
	Long lastActivityAt;

	/** @param idleMs how long without a fill makes an offer idle */
	public static SlotRow of(SlotView v, long nowMs, long idleMs)
	{
		return v.getPhase() == SlotView.Phase.EMPTY ? empty(v.getIndex()) : SlotRow.builder()
			.index(v.getIndex()).state(state(v.state(nowMs, idleMs))).buy(v.isBuy()).itemId(v.getItemId()).itemName(v.getItemName())
			.filledQty(v.getFilledQty()).totalQty(v.getTotalQty()).listedPrice(v.getListedPrice()).outbidBy(v.getOutbidBy())
			.marketPrice(v.getMarketPrice() > 0 ? Long.valueOf(v.getMarketPrice()) : null)
			.marketPriceAt(v.getMarketPrice() > 0 && v.getMarketPriceTime() > 0 ? Long.valueOf(v.getMarketPriceTime() * 1000) : null)
			.profitIfFilled(v.getProfitIfFilled()).resalePrice(v.getResalePrice()).profitUnknownReason(v.getProfitUnknownReason())
			.lastActivityAt(v.getLastActivityAt()).build();
	}

	private static SlotState state(SlotView.State s)
	{
		switch (s)
		{
			case OUTBID:
				return SlotState.OUTBID;
			case IDLE:
				return SlotState.IDLE;
			case DONE:
				return SlotState.DONE;
			case COMPETITIVE:
				return SlotState.COMPETITIVE;
			default:
				return SlotState.UNKNOWN;
		}
	}

	public static SlotRow empty(int index)
	{
		return SlotRow.builder().index(index).state(SlotState.EMPTY).build();
	}

	public boolean isEmpty()
	{
		return state == SlotState.EMPTY;
	}
}
