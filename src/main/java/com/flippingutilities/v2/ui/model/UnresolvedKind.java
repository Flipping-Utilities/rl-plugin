package com.flippingutilities.v2.ui.model;

/** Groups of the Unresolved list, in display order. */
public enum UnresolvedKind
{
	MISSING_BUY("Missing buy"),
	MADE_FROM_PARTS("Made from parts"),
	OTHER_ACCOUNT("From another account"),
	OLDER("Older than 2.0");

	public final String label;

	UnresolvedKind(String label)
	{
		this.label = label;
	}
}
