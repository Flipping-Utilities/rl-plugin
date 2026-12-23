package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/** One row of an item's list: a result (a flip, a recipe, a holding…) or a GE offer. */
@Value
@Builder(toBuilder = true)
public class HistoryEntry
{
	/** An exact figure shown when the row is open. */
	@Value
	public static class Fact
	{
		String label;
		String value;
	}

	String key;
	HistoryKind kind;
	long atMs;
	long qty;
	/** How many: "2", "1 sold". */
	String qtyText;
	/** At what, e.g. "14.42M -> 15.20M". A "->" is drawn as an arrow. */
	String detail;
	/** Realized profit, or null when not counted (missing buy) or not a sale. */
	Long profit;
	/** Right-side text instead of a profit ("74d"), or null. */
	String sideText;
	/** A fix offered on the row, or null. */
	InlineFix fix;
	/** All accounts view: the account the row belongs to. */
	String accountName;
	/** The figures behind the row, for when it is opened. */
	@Builder.Default
	List<Fact> facts = Collections.emptyList();
	/** True when "Change pairing…" (regular/reverse swap) applies to this sale. */
	boolean swappable;
	/** A sale of something a recipe makes, not counted as one ({@link SidebarActions#recipesOf}). */
	boolean makeable;
	/** One of its trades can be deleted, or its recipe undone ({@link SidebarActions#tradesOf}). */
	boolean editable;
	/** Why not, when that isn't plain from the row; null otherwise. */
	String locked;
}
