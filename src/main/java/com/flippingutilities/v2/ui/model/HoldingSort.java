package com.flippingutilities.v2.ui.model;

import java.util.Comparator;
import java.util.function.Function;

/** Orders of the Holdings list; the label is both the menu item and the heading of the list. */
public enum HoldingSort
{
	/** What they cost, the figure on the row, or are worth when nobody knows that. */
	BIGGEST("Biggest first", highest(r -> r.getCostTotal() == null ? r.getWorthNow() : r.getCostTotal())),
	GAIN("Best first", highest(HoldingRow::gain)),
	LOSS("Worst first", highest(r -> r.gain() == null ? null : Long.valueOf(-r.gain()))),
	ROI("ROI", highest(HoldingRow::roi)),
	OLDEST("Held longest", Comparator.comparingLong(HoldingRow::getHeldSinceMs)),
	NAME("By name", Comparator.comparing(HoldingRow::getItemName, String.CASE_INSENSITIVE_ORDER));

	public final String label;
	public final Comparator<HoldingRow> order;

	HoldingSort(String label, Comparator<HoldingRow> order)
	{
		this.label = label;
		// ties by name, so rows never swap places between refreshes
		this.order = order.thenComparing(HoldingRow::getItemName).thenComparing(HoldingRow::getKey);
	}

	/** Rows it isn't known of come last. */
	private static <T extends Comparable<T>> Comparator<HoldingRow> highest(Function<HoldingRow, T> of)
	{
		return Comparator.comparing(of, Comparator.nullsLast(Comparator.<T>reverseOrder()));
	}

	@Override
	public String toString()
	{
		return label;
	}
}
