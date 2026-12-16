package com.flippingutilities.v2.live;

import lombok.Value;

/**
 * The outcome of one sell trade after matching it against your earlier buys: the part funded by buys is a flip with
 * a profit, the rest (if any) is sold with a missing buy. Money is whole gp; profit is after tax.
 */
@Value
public class SaleResult
{
	String accountId;
	int itemId;
	String tradeId;
	/** Units of the sale funded by earlier buys. */
	long matchedQty;
	long buyTotal;
	/** Pre-tax proceeds of the matched units. */
	long sellTotal;
	long tax;
	/** sellTotal - tax - buyTotal, for the matched units only. */
	long profit;
	/** Units sold with no buy to match (missing buy). */
	long unmatchedQty;
	/** Pre-tax proceeds of the unmatched units. */
	long unmatchedRevenue;
	/** Epoch ms of the oldest buy used, or null when nothing matched. */
	Long openedAt;
	long closedAt;
	/** True when the sell trade is finished (completed or cancelled); partial sells are still running. */
	boolean finished;

	public long totalQty()
	{
		return matchedQty + unmatchedQty;
	}

	/** ROI of the matched part, or null without a cost. */
	public Double roi()
	{
		return buyTotal > 0 ? (double) profit / buyTotal : null;
	}

	public Long heldMillis()
	{
		return openedAt == null ? null : Math.max(0, closedAt - openedAt);
	}
}
