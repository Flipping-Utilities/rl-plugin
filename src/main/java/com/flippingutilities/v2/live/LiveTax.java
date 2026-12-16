package com.flippingutilities.v2.live;

import com.flippingutilities.flips.GeTaxPolicy;

/**
 * Tax and break-even math for the live loop, all through the one tax function ({@link GeTaxPolicy#unitTax}, which
 * knows the exempt lists and the 2025-05-29 rate change).
 */
public final class LiveTax
{
	private LiveTax()
	{
	}

	public static long unitTax(int itemId, long unitPrice, long atMs)
	{
		if (unitPrice <= 0)
		{
			return 0;
		}
		return GeTaxPolicy.unitTax(unitPrice, atMs, itemId);
	}

	/** What the seller receives for one unit sold at {@code unitPrice}. */
	public static long netUnit(int itemId, long unitPrice, long atMs)
	{
		return unitPrice - unitTax(itemId, unitPrice, atMs);
	}

	/**
	 * The lowest sell price p such that selling {@code qty} units at p gives back at least {@code costTotal} after tax.
	 * p - tax(p) is non-decreasing in p (the 2% tax steps by at most 1 gp per gp, and the 5M cap starts exactly where
	 * 2% reaches 5M), so a binary search is exact.
	 *
	 * @return the break-even unit price, or null when qty is not positive
	 */
	public static Long breakEvenSell(int itemId, long costTotal, long qty, long atMs)
	{
		if (qty <= 0)
		{
			return null;
		}
		if (costTotal <= 0)
		{
			return 0L;
		}
		long needPerUnit = ceilDiv(costTotal, qty);
		long lo = needPerUnit;
		// 2% tax + the 5M cap bound the answer from above
		long hi = Math.max(needPerUnit + 5_000_001L, needPerUnit + needPerUnit / 49 + 2);
		while (lo < hi)
		{
			long mid = lo + (hi - lo) / 2;
			if (netUnit(itemId, mid, atMs) >= needPerUnit)
			{
				hi = mid;
			}
			else
			{
				lo = mid + 1;
			}
		}
		return lo;
	}

	/** Profit after tax of selling {@code qty} units at {@code unitPrice} that cost {@code costTotal} in total. */
	public static long profitIfSold(int itemId, long unitPrice, long qty, long costTotal, long atMs)
	{
		return netUnit(itemId, unitPrice, atMs) * qty - costTotal;
	}

	static long ceilDiv(long a, long b)
	{
		return -Math.floorDiv(-a, b);
	}
}
