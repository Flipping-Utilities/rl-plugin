package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.PriceSource;

/**
 * Prices as phase 1 reads them: rounded to one of 8 steps per doubling (each within ±4.5% of the price).
 * <p>
 * Phase 1 reads prices only to split a set's or a dismantle's batch cost between its pieces by value
 * ({@link RecipeIndex#template}). Live prices move every few minutes; read as they are, they would change those guesses'
 * estimates between two scans of the same ledger (a check made on one scan wouldn't match the next) and invalidate the
 * {@link PassCache} on every start (it keeps a result only while the prices its scan read are the same). Rounded, a
 * price changes what phase 1 reads only when it moves by several percent; a split by value doesn't need more.
 * "Worth now" is not from phase 1: {@link UnresolvedService#worthNow} reads the live price when it is shown.
 */
final class PriceBuckets
{
	/** Steps per doubling of the price. */
	static final int STEPS = 8;

	private PriceBuckets()
	{
	}

	/** {@code live}, rounded ({@link #bucket}). */
	static PriceSource of(PriceSource live)
	{
		PriceSource p = live == null ? PriceSource.NONE : live;
		return (item, at) -> bucket(p.unitValue(item, at));
	}

	/** The price rounded to the nearest of {@link #STEPS} geometric steps per doubling; null and prices under 2 as they are. */
	static Long bucket(Long price)
	{
		if (price == null || price < 2)
		{
			return price;
		}
		// StrictMath: the same bucket on every machine and JVM
		double step = StrictMath.rint(StrictMath.log(price) / StrictMath.log(2) * STEPS);
		return Math.max(1, Math.round(StrictMath.pow(2, step / STEPS)));
	}
}
