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
	/** Sold just now, and its buy can still come ({@code v2.live.BuysOnTheWay}). */
	BUY_COMING("buy on its way", "Buy on its way"),
	/** A buy still held in Flip stock. */
	HOLDING("holding", "Holding"),
	INVEST("invest", "Investments"),
	KEPT("kept", "Kept"),
	USED("used", "Used up"),
	GONE("gone", "Marked as gone"),
	ALCH("alch", "Alchs"),
	/** A trade the user deleted: listed, counted nowhere, and it can be brought back. */
	DELETED("deleted", "Deleted trades"),
	TRADED("traded", "Player trades"),
	MOVED("moved", "Moved to another account"),
	/** Sold without ever being bought: gathered, looted or made. */
	MADE("made", "Made or found"),
	/** A GE offer as it was, in the list of offers. */
	BOUGHT("bought", "Bought"),
	SOLD("sold", "Sold");

	public final String tag;
	public final String plural;

	HistoryKind(String tag, String plural)
	{
		this.tag = tag;
		this.plural = plural;
	}
}
