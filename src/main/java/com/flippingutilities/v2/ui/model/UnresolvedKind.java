package com.flippingutilities.v2.ui.model;

/** Groups of the Unresolved list, in display order. */
public enum UnresolvedKind
{
	MISSING_BUY("No buy found"),
	MADE_FROM_PARTS("Made, not bought"),
	OTHER_ACCOUNT("Your other accounts"),
	/** A sale paired with an old buy that may have been a reverse flip (W4). */
	REVERSE("Sold before the buy"),
	/** Flip stock held much longer than you usually hold it (W4). */
	LONG_HELD("Held a long time"),
	/** Likely mistakes: double-counted orders, late trades to recalculate (W4). */
	MISTAKE("Possible mistakes"),
	OLDER("From before 2.0");

	public final String label;

	UnresolvedKind(String label)
	{
		this.label = label;
	}
}
