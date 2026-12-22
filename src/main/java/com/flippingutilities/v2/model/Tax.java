package com.flippingutilities.v2.model;

import com.flippingutilities.utilities.Constants;

/**
 * The one GE tax function of 2.0 (docs/v2/records.md, "Tax"). Versioned: a change to the rules bumps
 * {@link #VERSION}; locked transactions keep the tax they were booked with, and the site recomputes it with the
 * same version to validate.
 * <p>
 * Rules (version 1): no tax before 2021-12-09 or for the always-exempt items; 1% (floor, per unit), capped at
 * 5,000,000 per unit from a 500,000,000 unit price, until 2025-05-29; then 2% capped at 5,000,000 from 250,000,000,
 * with the 2025-05-29 exempt list added. The exempt lists and dates are {@code Constants} (shared with the site
 * fixtures' {@code taxPolicy}). The 1.x flip math ({@code GeTaxPolicy}) delegates here.
 */
public final class Tax
{
	public static final int VERSION = 1;

	private Tax()
	{
	}

	/** Tax on one unit sold at {@code unitPrice} at {@code atMs}. */
	public static long taxFor(int itemId, long unitPrice, long atMs)
	{
		long t = Math.floorDiv(atMs, 1000);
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
	 * floor(spent / filledQty), as the individual fill prices aren't known. Buys and empty trades pay none. The time
	 * is the trade's updatedAt.
	 */
	public static long tradeTax(boolean buy, int itemId, long filledQty, long spent, long updatedAt)
	{
		if (buy || filledQty <= 0)
		{
			return 0;
		}
		return filledQty * taxFor(itemId, spent / filledQty, updatedAt);
	}

	/**
	 * Tax of one sell fill record: {@code qty * taxFor(item, floor(spent / qty), atMax)}. The GE taxes each unit; the
	 * unit price used is the record's truncated average because a coalesced record doesn't know each fill's price.
	 */
	public static long fillTax(int itemId, long qty, long spent, long atMax)
	{
		if (qty <= 0)
		{
			return 0;
		}
		return Math.multiplyExact(qty, taxFor(itemId, spent / qty, atMax));
	}
}
