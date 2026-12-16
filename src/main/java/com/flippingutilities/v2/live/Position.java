package com.flippingutilities.v2.live;

import lombok.Builder;
import lombok.Value;

import java.util.Collections;
import java.util.List;

/**
 * Your position in one item on one account: what you hold (open buy lots after FIFO matching), what it cost, the
 * sell price that breaks even after tax, and what it would make if sold at the wiki price now. Immutable.
 */
@Value
@Builder(toBuilder = true)
public class Position
{
	String accountId;
	int itemId;
	String itemName;

	/** Units bought and not yet matched to a sale. */
	long heldQty;
	/** Exact cost of the held units (the unused parts of their buy trades). */
	long costTotal;
	/** Epoch ms of the oldest held unit's buy, or null when nothing is held. */
	Long heldSince;
	/** Lowest unit sell price that gets the cost back after tax, or null when nothing is held. */
	Long breakEven;

	/** Valuation used for "if sold now"; null without wiki data. */
	MarketPrices.Valuation valuation;
	/** heldQty * (valuation - tax) - costTotal; null when nothing is held or there's no price. */
	Long profitIfSoldNow;

	/** Average unit price of the latest buy / sell trade (pre-tax), or null. */
	Long lastBuyPrice;
	Long lastSellPrice;
	Long lastBuyAt;
	Long lastSellAt;

	/** The latest sale of this item (finished or not), for "your last flip". */
	SaleResult lastSale;

	/** The open lots behind {@link #heldQty}, oldest first (FIFO order). */
	@Builder.Default
	List<OpenLotReplay.Lot> openLots = Collections.emptyList();

	/** Your recent trades of the item (newest last, capped), for chart dots. */
	@Builder.Default
	List<Fill> recentFills = Collections.emptyList();

	/** Average cost of one held unit (rounded down), or null when nothing is held. */
	public Long avgCost()
	{
		return heldQty > 0 ? costTotal / heldQty : null;
	}

	public boolean holds()
	{
		return heldQty > 0;
	}

	/** FIFO cost of selling the first {@code qty} held units, or null when fewer are held. */
	public Long costOfFirst(long qty)
	{
		return SnapshotBuilder.costOfFirst(openLots, qty);
	}
}
