package com.flippingutilities.v2.live;

import lombok.Value;

/** GE buy limit state of an item on the logged-in account. */
@Value
public class LimitInfo
{
	int itemId;
	/** The item's 4-hour buy limit, 0 when unknown. */
	int limit;
	/** Units bought in the current window. */
	int used;
	/** Epoch ms when the window resets, or null when no window is running. */
	Long resetAt;

	/** Remaining units at {@code nowMs} (the full limit once the window has passed), or null when the limit is unknown. */
	public Integer remaining(long nowMs)
	{
		if (limit <= 0)
		{
			return null;
		}
		if (resetAt == null || nowMs >= resetAt)
		{
			return limit;
		}
		return Math.max(0, limit - used);
	}
}
