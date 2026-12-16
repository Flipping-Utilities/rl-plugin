package com.flippingutilities.v2.ui.model;

import lombok.Builder;
import lombok.Value;

/** An item (or recipe) in the Profit tab list. */
@Value
@Builder
public class ProfitRow
{
	String key;
	/** Icon item (the recipe output for recipes). */
	int itemId;
	String name;
	long profit;
	int flips;
	/** Recipes: times made. */
	int made;
	boolean recipe;
	Double roi;
	long lastAt;
	/** All accounts view: who made it (null for a single account or when several did). */
	String accountName;
}
