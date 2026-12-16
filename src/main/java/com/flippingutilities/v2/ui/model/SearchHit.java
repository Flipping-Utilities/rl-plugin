package com.flippingutilities.v2.ui.model;

import lombok.Value;

/** A search result: your items first (with what you hold / made), then any GE item. */
@Value
public class SearchHit
{
	int itemId;
	String name;
	boolean mine;
	long held;
	/** All-time profit on the item, or null when never sold. */
	Long profit;
}
