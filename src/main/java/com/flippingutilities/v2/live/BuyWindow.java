package com.flippingutilities.v2.live;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import lombok.Value;

/**
 * The GE's buy limit window of one item, from the buys: it starts with the first buy after the previous window ended
 * and lasts 4 hours, whatever is bought meanwhile. Pure math, no clock.
 * <p>
 * When a buy happened isn't always known (it filled while logged out, or came from a 1.x file). Showing too much of the
 * limit as free costs the user a wasted offer, so in doubt units count as used.
 */
public final class BuyWindow
{
	public static final long LENGTH_MS = 4 * 3_600_000L;

	private BuyWindow()
	{
	}

	/** Units bought between two times. */
	@Value
	public static class Buy
	{
		long qty;
		long from;
		long to;
		/** Units were seen filling at both ends; false: they filled at some point in between. */
		boolean seen;
	}

	/** A running window. */
	@Value
	public static class Usage
	{
		long used;
		long resetAt;
	}

	/** The window running at {@code now}, or null when there is none. */
	public static Usage at(List<Buy> buys, long now)
	{
		// buys of unknown time, all as late as possible or all as early as possible: either can be the one that shows
		// the next window already running, so the larger count wins (and at the same count the later reset)
		Usage late = run(buys, now, true);
		Usage early = run(buys, now, false);
		if (late == null || early == null)
		{
			return late == null ? early : late;
		}
		return early.used > late.used || (early.used == late.used && early.resetAt > late.resetAt) ? early : late;
	}

	private static Usage run(List<Buy> buys, long now, boolean late)
	{
		List<Buy> sorted = new ArrayList<>(buys);
		sorted.sort(Comparator.comparingLong(b -> first(b, late)));
		long end = Long.MIN_VALUE;
		long used = 0;
		for (Buy b : sorted)
		{
			long first = first(b, late);
			if (first >= end)
			{
				end = first + LENGTH_MS;
				used = 0;
			}
			used += b.qty;
			if (b.seen && b.to >= end)
			{
				// its last units filled in the next window. How many isn't known: all of them count there
				end = b.to + LENGTH_MS;
				used = b.qty;
			}
		}
		return used > 0 && now < end ? new Usage(used, end) : null;
	}

	private static long first(Buy b, boolean late)
	{
		return b.seen || !late ? b.from : b.to;
	}
}
