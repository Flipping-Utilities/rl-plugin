package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import lombok.Builder;
import lombok.Value;

/** Your side of the item page (the market side comes from {@code itemview.MarketDataSource}). */
@Value
@Builder(toBuilder = true)
public class ItemPageSnapshot
{
	int itemId;
	String itemName;
	Integer limit;
	Integer limitUsed;
	Long limitResetAt;

	/** Position line (only when holding in Flip stock). */
	long held;
	Long avgCost;
	Long breakEven;
	Long ifSoldNow;

	Period profitPeriod;
	Long periodProfit;

	/** The current page of History rows, newest first, already filtered. */
	@Builder.Default
	List<HistoryEntry> history = Collections.emptyList();
	/** Rows matching the filter, over all pages. */
	int historyTotal;
	/** Rows per kind (for the filter combo), unfiltered. */
	@Builder.Default
	Map<HistoryKind, Integer> kindCounts = Collections.emptyMap();
	int page;
	int pages;

	/** Units per type for "Holdings by type". */
	@Builder.Default
	Map<MoveTarget, Long> heldByType = Collections.emptyMap();

	/** Your fills, for chart dots. */
	@Builder.Default
	List<ChartFill> fills = Collections.emptyList();

	public boolean hasHistory()
	{
		return !kindCounts.isEmpty();
	}

	public int totalRows()
	{
		return kindCounts.values().stream().mapToInt(Integer::intValue).sum();
	}

	/** One of your fills drawn on the chart. */
	@Value
	public static class ChartFill
	{
		long atMs;
		long unitPrice;
		boolean buy;
	}
}
