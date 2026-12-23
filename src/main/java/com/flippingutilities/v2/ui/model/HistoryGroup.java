package com.flippingutilities.v2.ui.model;

import java.time.LocalDate;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/**
 * Rows of the item page's list that belong to one stretch of time: the last seven days, a week of the last two
 * months, or a month. Its numbers are of the whole group, shown or not.
 */
@Value
@Builder(toBuilder = true)
public class HistoryGroup
{
	public enum Span
	{
		RECENT,
		WEEK,
		MONTH
	}

	String key;
	Span span;
	/** Its first and last day. */
	LocalDate from;
	LocalDate to;
	int count;
	/** Made in it, or null when nothing in it has a known profit. */
	Long profit;
	/** Sales in it whose buy isn't known: not in {@link #profit}. */
	int notCounted;
	boolean open;
	/** What is shown of it, newest first; empty when folded. */
	List<HistoryEntry> entries;

	public int more()
	{
		return open ? count - entries.size() : 0;
	}
}
