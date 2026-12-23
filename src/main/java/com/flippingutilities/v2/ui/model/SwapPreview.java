package com.flippingutilities.v2.ui.model;

import java.util.List;
import lombok.Value;

/** What "Change pairing" shows: a sale, which buy it is paired with now, and what the other one gives. */
@Value
public class SwapPreview
{
	/** What a sale is paired with, in words, and what it makes then. */
	@Value
	public static class Side
	{
		/** "Bought before it, at 14.65M" */
		String pairedWith;
		/** Null = not known (yet). */
		Long profit;
	}

	String saleKey;
	/** "2 sold at 15.20M, Mon 14 Dec" */
	String saleText;
	/** Paired with a buy after it now (a reverse flip). */
	boolean reverseNow;
	Side now;
	Side then;
	/** What else changes, a sentence each. */
	List<String> effects;
}
