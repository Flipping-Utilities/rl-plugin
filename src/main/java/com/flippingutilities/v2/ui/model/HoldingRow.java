package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/** One item held in one type (Flip stock / Investments / Kept). */
@Value
@Builder(toBuilder = true)
public class HoldingRow
{
	String key;
	String accountId;
	String accountName;
	int itemId;
	String itemName;
	/** FLIP, INVEST or KEPT (never USED: used-up items aren't held). */
	MoveTarget type;
	long qty;
	long costTotal;
	/** Value at the wiki sell price after tax, or null without a price. */
	Long worthNow;
	long heldSinceMs;
	/** Held much longer than you usually hold this item. */
	boolean longHeld;
	@Builder.Default
	List<HoldingBuy> buys = Collections.emptyList();
	Long breakEven;
	Long wikiSell;
	/** Your typical holding time for the item, or null. */
	Long usualHoldMs;

	public long avgCost()
	{
		return qty > 0 ? costTotal / qty : 0;
	}

	/** worthNow - cost, or null without a price. */
	public Long gain()
	{
		return worthNow == null ? null : worthNow - costTotal;
	}
}
