package com.flippingutilities.v2.ui.model;

import java.util.Comparator;

/** Orders of the Profit list; the label is both the menu item and the heading of the list. */
public enum ProfitSort
{
	/** What weighs most on the total, gain or loss. */
	BIGGEST("Biggest first", Comparator.comparingLong((ProfitRow r) -> Math.abs(r.getProfit())).reversed()),
	PROFIT("Best first", Comparator.comparingLong(ProfitRow::getProfit).reversed()),
	LOSS("Worst first", Comparator.comparingLong(ProfitRow::getProfit)),
	ROI("Best ROI", Comparator.comparingDouble((ProfitRow r) -> r.getRoi() == null ? Double.NEGATIVE_INFINITY : r.getRoi()).reversed()),
	FLIPS("Most flips", Comparator.comparingInt((ProfitRow r) -> r.getFlips()).reversed()),
	RECENT("Latest first", Comparator.comparingLong(ProfitRow::getLastAt).reversed());

	public final String label;
	public final Comparator<ProfitRow> order;

	ProfitSort(String label, Comparator<ProfitRow> order)
	{
		this.label = label;
		// ties by name, so rows never swap places between refreshes
		this.order = order.thenComparing(ProfitRow::getName).thenComparing(ProfitRow::getKey);
	}

	@Override
	public String toString()
	{
		return label;
	}
}
