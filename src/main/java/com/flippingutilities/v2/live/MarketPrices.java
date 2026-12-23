package com.flippingutilities.v2.live;

import lombok.Value;

/**
 * What the wiki says about one item: the latest instant-buy (high) / instant-sell (low) prices with their times, and
 * the 1h / 6h / 24h averages with volumes. Immutable.
 */
@Value
public class MarketPrices
{
	/** A window average; null prices mean the side didn't trade in the window. */
	@Value
	public static class Window
	{
		Long avgHigh;
		long highVolume;
		Long avgLow;
		long lowVolume;

		public long volume()
		{
			return highVolume + lowVolume;
		}
	}

	public enum Source
	{
		AVG_1H("1h avg"),
		AVG_6H("6h avg"),
		AVG_24H("24h avg"),
		LATEST("latest");

		public final String label;

		Source(String label)
		{
			this.label = label;
		}
	}

	/** A price and where it came from, so tooltips can say "1h avg" vs "latest". */
	@Value
	public static class Valuation
	{
		long price;
		Source source;
	}

	/** From this age a wiki price is shown with its age: too old to judge an offer by. */
	public static final long OLD_MS = 30 * 60_000L;

	int itemId;
	/** Latest instant-buy price (what buyers paid), 0 when unknown. */
	long high;
	/** Epoch seconds of {@link #high}, 0 when unknown. */
	long highTime;
	/** Latest instant-sell price (what sellers got), 0 when unknown. */
	long low;
	long lowTime;
	Window avg1h;
	Window avg6h;
	Window avg24h;

	public boolean hasHigh()
	{
		return high > 0;
	}

	public boolean hasLow()
	{
		return low > 0;
	}

	/**
	 * The price holdings are valued at when "sold now" (owner decision): the wiki 1h average, falling back to the 6h,
	 * then 24h average when the item trades rarely, then the latest price. The sell side (average instant-buy price)
	 * is used, as that is what a sell offer listed at the market fetches.
	 *
	 * @param minVolume a window counts only with at least this many units traded on the high side
	 * @return null when the wiki has no price at all
	 */
	public Valuation sellValuation(long minVolume)
	{
		Valuation v = fromWindow(avg1h, Source.AVG_1H, minVolume);
		if (v == null)
		{
			v = fromWindow(avg6h, Source.AVG_6H, minVolume);
		}
		if (v == null)
		{
			v = fromWindow(avg24h, Source.AVG_24H, minVolume);
		}
		if (v == null && hasHigh())
		{
			v = new Valuation(high, Source.LATEST);
		}
		if (v == null && hasLow())
		{
			v = new Valuation(low, Source.LATEST);
		}
		return v;
	}

	private static Valuation fromWindow(Window w, Source source, long minVolume)
	{
		if (w == null || w.getAvgHigh() == null || w.getAvgHigh() <= 0 || w.getHighVolume() < minVolume)
		{
			return null;
		}
		return new Valuation(w.getAvgHigh(), source);
	}

	/** Units traded on both sides in the last 24h, or null when unknown. */
	public Long volume24h()
	{
		return avg24h == null ? null : avg24h.volume();
	}

	/** Margin after tax of buying at the low and selling at the high, or null without both prices. */
	public Long marginAfterTax(long nowMs)
	{
		if (!hasHigh() || !hasLow())
		{
			return null;
		}
		return LiveTax.netUnit(itemId, high, nowMs) - low;
	}
}
