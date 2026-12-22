package com.flippingutilities.v2.ui.model;

import lombok.Builder;
import lombok.Value;

/**
 * A watchlist row (recent + starred items): one line collapsed (margin, held, limit), expanding in place to the
 * numbers the old 300 px flipping cards showed.
 */
@Value
@Builder(toBuilder = true)
public class WatchRow
{
	int itemId;
	String itemName;
	boolean starred;
	/** Margin after tax at wiki prices, or null without both prices. */
	Long margin;
	long held;
	Integer limitUsed;
	Integer limit;
	Long limitResetAt;
	/** Wiki instant-sell (what a buy offer pays) and instant-buy (what a sell offer gets). */
	Long wikiBuy;
	Long wikiSell;
	/** Epoch ms of the older of the two wiki prices (what the margin is only as fresh as), or null when unknown. */
	Long pricesAt;
	/** Average cost of one held unit, or null when nothing is held. */
	Long avgCost;
	Long breakEven;
	Long ifSoldNow;
	Long lastFlipProfit;
	Long lastFlipAt;
	Long volume24h;
	/** Last activity, for "recent" ordering. */
	long lastActivityAt;
}
