package com.flippingutilities.v2.ui.model;

import lombok.Value;

/** One answer on the Unresolved detail page, with what it does. */
@Value
public class UnresolvedChoice
{
	String id;
	String label;
	/** "profit +73M · {Kept}: 1 -> 0". Null when it needs more input first. */
	String effect;
	/** True for "From another account…" / "Enter what it cost…": needs input before applying. */
	boolean needsInput;
	/** Pre-selected (the best guess). */
	boolean recommended;
}
