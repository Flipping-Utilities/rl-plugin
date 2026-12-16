package com.flippingutilities.v2.model;

import com.flippingutilities.flips.GeTaxPolicy;

/**
 * The one GE tax function of 2.0 (docs/v2/records.md, "Tax"). Versioned: a change to the rules bumps
 * {@link #VERSION}; locked transactions keep the tax they were booked with, and the site recomputes it with the
 * same version to validate.
 * <p>
 * Rules (version 1): no tax before 2021-12-09 or for the always-exempt items; 1% (floor, per unit), capped at
 * 5,000,000 per unit from a 500,000,000 unit price, until 2025-05-29; then 2% capped at 5,000,000 from 250,000,000,
 * with the 2025-05-29 exempt list added. The exempt lists and dates are {@code Constants} (shared with the site
 * fixtures' {@code taxPolicy}).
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
		return GeTaxPolicy.unitTax(unitPrice, atMs, itemId);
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
