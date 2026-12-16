package com.flippingutilities.v2.ui.model;

/**
 * Kinds of rows in an item's History list. The tag text carries the meaning; the colour stripe repeats it.
 * Vocabulary: no lot / pool / leg / rematch / unknown cost.
 */
public enum HistoryKind
{
	FLIP("flip", "Flips"),
	REVERSE("reverse", "Reverse flips"),
	RECIPE("recipe", "Recipes"),
	MISSING_BUY("missing buy", "Missing buy"),
	/** A buy still held in Flip stock. */
	HOLDING("holding", "Holding"),
	INVEST("invest", "Investments"),
	KEPT("kept", "Kept"),
	USED("used", "Used up"),
	GONE("gone", "Marked as gone"),
	ALCH("alch", "Alchs");

	public final String tag;
	public final String plural;

	HistoryKind(String tag, String plural)
	{
		this.tag = tag;
		this.plural = plural;
	}
}
