package com.flippingutilities.v2.ui.model;

import lombok.Value;

/** What the item page asks for: the profit period, the History kind filter (null = all) and the page (1-based). */
@Value
public class ItemQuery
{
	public static final int PAGE_SIZE = 20;

	Period period;
	HistoryKind filter;
	int page;
}
