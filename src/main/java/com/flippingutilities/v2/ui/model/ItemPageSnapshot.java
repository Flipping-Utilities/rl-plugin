package com.flippingutilities.v2.ui.model;

import java.util.ArrayList;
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
	boolean starred;
	Integer limit;
	/** Null when it isn't known: the shown account isn't the one playing here. */
	Integer limitUsed;
	Long limitResetAt;
	/** All accounts: whose limit that is, or null. */
	String limitPlayer;

	/** Units held to flip, as on the Trade and Profit tabs: not what you keep or invest ({@link #heldByType} has those too). */
	long held;
	Long avgCost;
	Long breakEven;
	Long ifSoldNow;

	/** What {@link #sales}, {@link #bought}, {@link #sold}, the counts and the list cover. */
	Period period;
	/** Made in the period, as on the Profit tab: the sales and what was written off. Null when nothing has a known profit. */
	Long made;
	/** The sales of the period whose cost is known. */
	@Builder.Default
	Sales sales = Sales.NONE;
	/** The latest flip, whenever it was, or null. */
	Sales lastFlip;
	Long lastFlipAt;
	/** The GE offers of the period, deleted ones left out. */
	@Builder.Default
	Offers bought = Offers.NONE;
	@Builder.Default
	Offers sold = Offers.NONE;

	/** The kind of result the list shows, or null for all. */
	HistoryKind filter;
	/** The list, newest first, already filtered. */
	@Builder.Default
	List<HistoryGroup> groups = Collections.emptyList();
	/** Results of the period per kind, unfiltered. */
	@Builder.Default
	Map<HistoryKind, Integer> kindCounts = Collections.emptyMap();
	/** When the item was last traded, or null when it never was: an empty period isn't an untraded item. */
	Long lastTradedAt;

	/** Units per type for "Holdings by type". */
	@Builder.Default
	Map<MoveTarget, Long> heldByType = Collections.emptyMap();

	/** Your trades, for chart dots. */
	@Builder.Default
	List<ChartFill> fills = Collections.emptyList();

	/** The rows shown, newest first. */
	public List<HistoryEntry> entries()
	{
		List<HistoryEntry> out = new ArrayList<>();
		groups.forEach(g -> out.addAll(g.getEntries()));
		return out;
	}

	public int totalRows()
	{
		return kindCounts.values().stream().mapToInt(Integer::intValue).sum();
	}

	/** Sales with a known cost, together: what one unit cost, sold for and made. */
	@Value
	public static class Sales
	{
		public static final Sales NONE = new Sales(0, 0, 0, 0);

		/** Units sold. */
		long qty;
		long cost;
		/** Before tax, as the GE shows it. */
		long proceeds;
		/** After tax. */
		long profit;

		public Long buyEach()
		{
			return qty > 0 ? cost / qty : null;
		}

		public Long sellEach()
		{
			return qty > 0 ? proceeds / qty : null;
		}

		public Long profitEach()
		{
			return qty > 0 ? profit / qty : null;
		}

		public Double roi()
		{
			return cost > 0 ? (double) profit / cost : null;
		}

		public Sales plus(long qty, long cost, long proceeds, long profit)
		{
			return new Sales(this.qty + qty, this.cost + cost, this.proceeds + proceeds, this.profit + profit);
		}
	}

	/** GE offers of one side together. */
	@Value
	public static class Offers
	{
		public static final Offers NONE = new Offers(0, 0, 0);

		int count;
		long qty;
		/** Paid or received, before tax. */
		long spent;

		public Long each()
		{
			return qty > 0 ? spent / qty : null;
		}

		public Offers plus(long qty, long spent)
		{
			return new Offers(count + 1, this.qty + qty, this.spent + spent);
		}
	}

	/** One of your trades drawn on the chart. */
	@Value
	public static class ChartFill
	{
		long atMs;
		long unitPrice;
		boolean buy;
		long qty;
	}
}
