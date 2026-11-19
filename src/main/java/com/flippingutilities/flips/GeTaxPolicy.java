package com.flippingutilities.flips;

import com.flippingutilities.sync.Trade;
import com.flippingutilities.utilities.Constants;

/**
 * Versioned GE tax in integer arithmetic, matching {@code OfferEvent.getPrice()}:
 * <ul>
 *     <li>before {@link Constants#GE_TAX_START} (epoch seconds) or for {@link Constants#TAX_EXEMPT_ITEMS}: no tax</li>
 *     <li>from {@link Constants#GE_TAX_INCREASED} for {@link Constants#NEW_TAX_EXEMPT_ITEMS}: no tax</li>
 *     <li>before {@link Constants#GE_TAX_INCREASED}: floor(1% of the unit price), 5,000,000 per unit for unit prices
 *     of 500,000,000 or more</li>
 *     <li>from then on: floor(2% of the unit price), 5,000,000 per unit for unit prices of 250,000,000 or more</li>
 * </ul>
 * The time used is the sell trade's updatedAt.
 */
public final class GeTaxPolicy
{
	private GeTaxPolicy()
	{
	}

	public static long unitTax(long unitPrice, long timeMs, int itemId)
	{
		long t = Math.floorDiv(timeMs, 1000);
		if (t < Constants.GE_TAX_START || Constants.TAX_EXEMPT_ITEMS.contains(itemId)
			|| (t >= Constants.GE_TAX_INCREASED && Constants.NEW_TAX_EXEMPT_ITEMS.contains(itemId)))
		{
			return 0;
		}
		if (t < Constants.GE_TAX_INCREASED)
		{
			return unitPrice >= Constants.OLD_MAX_PRICE_FOR_GE_TAX ? Constants.GE_TAX_CAP : unitPrice / 100;
		}
		return unitPrice >= Constants.MAX_PRICE_FOR_GE_TAX ? Constants.GE_TAX_CAP : unitPrice * 2 / 100;
	}

	/**
	 * Tax of a whole sell trade: the GE taxes each unit, and the unit price used is the truncated average
	 * floor(spent / filledQty), as the individual fill prices aren't known.
	 */
	public static long tradeTax(Trade sell)
	{
		if (sell.isBuy() || sell.getFilledQty() <= 0)
		{
			return 0;
		}
		long unitPrice = sell.getSpent() / sell.getFilledQty();
		return sell.getFilledQty() * unitTax(unitPrice, sell.getUpdatedAt(), sell.getItemId());
	}
}
