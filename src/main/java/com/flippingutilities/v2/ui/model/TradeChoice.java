package com.flippingutilities.v2.ui.model;

import lombok.Value;

/** One thing a history row is made of that can be taken back: a trade, or the recipe that joined them. */
@Value
public class TradeChoice
{
	String key;
	/** "Sold 10 @ 15.2M" */
	String text;
	/** The day, or what it means. */
	String sub;
	/** The button's words: "Delete", "Take apart". */
	String action;
}
