package com.flippingutilities.v2.ui.model;

import java.util.List;
import lombok.Value;

/** One answer given lately, or a whole bulk answer, with undo. */
@Value
public class ResolvedRow
{
	String key;
	int itemId;
	String itemName;
	/** Null for a bulk answer. "Made from parts", "Cost entered", "Not counted". */
	String what;
	long atMs;
	/** All accounts view: whose answer it was. */
	String accountName;
	/** The answers of a bulk answer, each of which can be taken back alone; empty for one answer. */
	List<ResolvedRow> parts;
	/** False: it can't apply now, and counts again once it can. */
	boolean inEffect;
}
