package com.flippingutilities.v2.ui.model;

import lombok.Value;

/** One answer given this month ("Resolved this month"), with undo. */
@Value
public class ResolvedRow
{
	String key;
	int itemId;
	String itemName;
	/** "Made from parts", "Used Kept stock", "Left unresolved". */
	String what;
	long atMs;
	/** All accounts view: whose answer it was. */
	String accountName;
}
