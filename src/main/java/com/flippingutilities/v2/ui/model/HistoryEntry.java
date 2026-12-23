package com.flippingutilities.v2.ui.model;

import lombok.Builder;
import lombok.Value;

/** One 2-line row of an item's History list. */
@Value
@Builder(toBuilder = true)
public class HistoryEntry
{
	String key;
	HistoryKind kind;
	long atMs;
	/** Line 1 after the tag: "2", "1 made", "1 sold". */
	String qtyText;
	/** Line 2, e.g. "14.42M -> 15.20M ea · 2d held". A "->" is drawn as an arrow. */
	String detail;
	/** Realized profit, or null when not counted (missing buy) or not a sale. */
	Long profit;
	/** Right-side text instead of a profit ("74d"), or null. */
	String sideText;
	/** A fix offered on the row, or null. */
	InlineFix fix;
	/** All accounts view: the account the row belongs to. */
	String accountName;
	/** True when "Change pairing…" (regular/reverse swap) applies to this sale. */
	boolean swappable;
	/** One of its trades can be deleted, or its recipe undone ({@link SidebarActions#tradesOf}). */
	boolean editable;
	/** Why not, when that isn't plain from the row; null otherwise. */
	String locked;
}
