package com.flippingutilities.v2.live;

import lombok.Value;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;

/**
 * One {@code GrandExchangeOfferChanged} as plain values, copied on the client thread (the game's offer object is
 * reused by the client). Input of {@link GeOfferTracker}.
 */
@Value
public class GeEvent
{
	int slot;
	int itemId;
	GrandExchangeOfferState state;
	long filledQty;
	long totalQty;
	/** Listed price per unit. */
	long listedPrice;
	/** Total gp exchanged for the filled units, before tax. */
	long spent;
	/** Client tick the event arrived at (for the ticks between an order's start and its first fill). */
	int tick;

	public static GeEvent of(int slot, GrandExchangeOffer o, int tick)
	{
		if (o == null)
		{
			return new GeEvent(slot, 0, GrandExchangeOfferState.EMPTY, 0, 0, 0, 0, tick);
		}
		return new GeEvent(slot, o.getItemId(), o.getState() == null ? GrandExchangeOfferState.EMPTY : o.getState(),
			Math.max(0, o.getQuantitySold()), Math.max(0, o.getTotalQuantity()), o.getPrice(), Math.max(0, o.getSpent()), tick);
	}

	public boolean isEmpty()
	{
		return itemId <= 0 || state == GrandExchangeOfferState.EMPTY;
	}

	public boolean isBuy()
	{
		return isBuy(state);
	}

	/** Still buying or selling. */
	public boolean isActive()
	{
		return isActive(state);
	}

	/** Bought, sold or cancelled: waiting to be collected. */
	public boolean isFinished()
	{
		return !isEmpty() && !isActive();
	}

	/** The event of an order being placed: nothing filled yet, still running. */
	public boolean isStart()
	{
		return !isEmpty() && isActive() && filledQty == 0;
	}

	/**
	 * A completed offer sends a buying/selling event with every unit filled, then the bought/sold one: the first adds
	 * nothing.
	 */
	public boolean isRedundantBeforeCompletion()
	{
		return isActive() && totalQty > 0 && filledQty == totalQty;
	}

	public static boolean isBuy(GrandExchangeOfferState s)
	{
		return s == GrandExchangeOfferState.BUYING || s == GrandExchangeOfferState.BOUGHT || s == GrandExchangeOfferState.CANCELLED_BUY;
	}

	public static boolean isActive(GrandExchangeOfferState s)
	{
		return s == GrandExchangeOfferState.BUYING || s == GrandExchangeOfferState.SELLING;
	}

	public static boolean isCancelled(GrandExchangeOfferState s)
	{
		return s == GrandExchangeOfferState.CANCELLED_BUY || s == GrandExchangeOfferState.CANCELLED_SELL;
	}
}
