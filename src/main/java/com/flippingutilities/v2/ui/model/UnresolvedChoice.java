package com.flippingutilities.v2.ui.model;

import lombok.Value;

/** One answer on the Unresolved detail page, with what it does. */
@Value
public class UnresolvedChoice
{
	String id;
	String label;
	/** What it does to profit; null when it isn't known before it is chosen, 0 when it leaves profit as it is. */
	Long profit;
	/** What else there is to know: "covers 30 of 100"; without a {@link #profit}, what happens to it: "not counted"; or null. */
	String note;
	/** True for "I know what it cost": needs an amount before applying. */
	boolean needsInput;
	/** Pre-selected (the best guess). */
	boolean recommended;
}
