package com.flippingutilities.v2.ui.model;

import lombok.Builder;
import lombok.Value;

/**
 * What one item made in a period, or one recipe's product (a row of its own: an item can be both flipped and made). The
 * rows of a period, items and recipes together, add up to its profit.
 */
@Value
@Builder
public class ProfitRow
{
	String key;
	/** Icon item (the recipe output for recipes). */
	int itemId;
	String name;
	long profit;
	/** Sales whose profit is known, each offer once (recipes too). 0: only units used up or lost. */
	int flips;
	/** Sales whose profit isn't known: not in {@link #profit}. */
	int unknown;
	/** Units sold (recipes: units made and sold). */
	long qty;
	boolean recipe;
	/** Profit over what the units cost, or null when nothing with a cost was sold. */
	Double roi;
	/** GE tax paid; {@link #profit} is after it. */
	long tax;
	/** When it last made or lost something: exact for this month and the last, else the month's start. */
	long lastAt;
	/** All accounts view: who made it (null for a single account or when several did). */
	String accountName;
}
