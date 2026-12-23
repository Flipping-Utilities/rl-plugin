package com.flippingutilities.flips;

import com.flippingutilities.sync.Trade;
import com.flippingutilities.utilities.Constants;
import com.flippingutilities.v2.model.Tax;

/**
 * Versioned GE tax in integer arithmetic, matching {@code OfferEvent.getPrice()}:
 * <ul>
 *     <li>before {@link Constants#GE_TAX_START} (epoch seconds) or for {@link Constants#TAX_EXEMPT_ITEMS}: no tax</li>
 *     <li>from {@link Constants#GE_TAX_INCREASED} for {@link Constants#NEW_TAX_EXEMPT_ITEMS}: no tax</li>
 *     <li>before {@link Constants#GE_TAX_INCREASED}: floor(1% of the unit price), 5,000,000 per unit for unit prices
 *     of 500,000,000 or more</li>
 *     <li>from then on: floor(2% of the unit price), 5,000,000 per unit for unit prices of 250,000,000 or more</li>
 * </ul>
 * The time used is the sell trade's updatedAt. The rules live in {@link Tax} (the 2.0 math core); this is a
 * delegating shim kept for the 1.x flip math ({@code FlipCalculator}) and {@code OpenLotReplay}, both deleted with 1.x.
 * 2.0 code calls {@link Tax} directly.
 */
public final class GeTaxPolicy
{
	private GeTaxPolicy()
	{
	}

	public static long unitTax(long unitPrice, long timeMs, int itemId)
	{
		return Tax.taxFor(itemId, unitPrice, timeMs);
	}

	/**
	 * Tax of a whole sell trade: the GE taxes each unit, and the unit price used is the truncated average
	 * floor(spent / filledQty), as the individual fill prices aren't known.
	 */
	public static long tradeTax(Trade sell)
	{
		return Tax.tradeTax(sell.isBuy(), sell.getItemId(), sell.getFilledQty(), sell.getSpent(), sell.getUpdatedAt());
	}
}
