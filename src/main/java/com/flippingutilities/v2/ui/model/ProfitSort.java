package com.flippingutilities.v2.ui.model;

import java.util.Comparator;

/** Sort orders of the Profit item list. */
public enum ProfitSort
{
	PROFIT("Sort: profit", Comparator.comparingLong(ProfitRow::getProfit).reversed()),
	LOSS("Sort: loss", Comparator.comparingLong(ProfitRow::getProfit)),
	ROI("Sort: ROI", Comparator.comparingDouble((ProfitRow r) -> r.getRoi() == null ? Double.NEGATIVE_INFINITY : r.getRoi()).reversed()),
	FLIPS("Sort: count", Comparator.comparingInt((ProfitRow r) -> r.isRecipe() ? r.getMade() : r.getFlips()).reversed()),
	RECENT("Sort: recent", Comparator.comparingLong(ProfitRow::getLastAt).reversed());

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
