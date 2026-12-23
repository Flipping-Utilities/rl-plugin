package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.Map;
import lombok.Builder;
import lombok.Value;

/** What the item page asks for: the period its results, offers and lists cover, and what of the list is shown. */
@Value
@Builder(toBuilder = true)
public class ItemQuery
{
	/** Rows of an open group shown at once, and how many more "Show more" adds. */
	public static final int GROUP_ROWS = 20;

	Period period;
	/** One kind of result, or null for all. Ignored when the item has none of it in the period. */
	HistoryKind filter;
	/** The GE offers one by one instead of the results made of them. */
	boolean offers;
	/** Groups the user opened (true) or folded (false), by key; null = every group open, whatever its size. */
	@Builder.Default
	Map<String, Boolean> open = Collections.emptyMap();
	/** Rows to show of a group when not {@link #GROUP_ROWS}, by key. */
	@Builder.Default
	Map<String, Integer> rows = Collections.emptyMap();

	/** Everything in the period, every group open. */
	public static ItemQuery all(Period period)
	{
		return builder().period(period).open(null).build();
	}
}
