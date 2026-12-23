package com.flippingutilities.v2.ui.model;

import lombok.Value;

/** An item of the search: one you traded or hold, with what it made and what is left, or any other. */
@Value
public class SearchHit
{
	int itemId;
	String name;
	boolean mine;
	long held;
	/** What selling it made since the start (or since where the history is shown), or null when none was sold. */
	Long profit;
}
