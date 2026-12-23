package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/** One item one account holds in one group: to flip, invested or kept. */
@Value
@Builder(toBuilder = true)
public class HoldingRow
{
	/** Flips take hours or days: past this a player may have forgotten about them. */
	public static final long LONG_MS = 30 * 86_400_000L;

	String key;
	String accountId;
	String accountName;
	int itemId;
	String itemName;
	/** FLIP, INVEST or KEPT (never USED: used-up items aren't held). */
	MoveTarget type;
	long qty;
	/** What they cost, or null when the price of some of them isn't known. */
	Long costTotal;
	/** What selling them all at {@link #wikiSell} brings after tax, or null without a price. */
	Long worthNow;
	/** What one sells for now, or null without a price. */
	Long wikiSell;
	/** When the wiki last saw one sell, or null when unknown. */
	Long priceAt;
	/** The lowest price selling them doesn't lose at, or null without their cost. */
	Long breakEven;
	/** When the oldest of them was bought. */
	long heldSinceMs;
	/** Here for {@link #LONG_MS} or more. */
	boolean longHeld;
	/** Newest first. */
	@Builder.Default
	List<HoldingBuy> buys = Collections.emptyList();

	/** Bought to flip, and still here after so long. */
	public boolean isStuck()
	{
		return longHeld && type == MoveTarget.FLIP;
	}

	public Long avgCost()
	{
		return costTotal == null || qty <= 0 ? null : Long.valueOf(costTotal / qty);
	}

	/** What the {@code n} oldest of them cost (they go first), or null when that isn't known. */
	public Long costOfOldest(long n)
	{
		if (n >= qty || costTotal == null)
		{
			return costTotal;
		}
		long left = n;
		long cost = 0;
		for (int i = buys.size() - 1; i >= 0 && left > 0; i--)
		{
			long of = Math.min(left, buys.get(i).getQty());
			cost += of * buys.get(i).getUnitCost();
			left -= of;
		}
		return left > 0 ? null : Long.valueOf(cost);
	}

	/** What selling them now makes, or null without a price or a cost. */
	public Long gain()
	{
		return worthNow == null || costTotal == null ? null : Long.valueOf(worthNow - costTotal);
	}

	public Double roi()
	{
		return gain() == null || costTotal <= 0 ? null : Double.valueOf((double) gain() / costTotal);
	}
}
