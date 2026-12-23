package com.flippingutilities.v2.ui.model;

import com.flippingutilities.v2.model.Confidence;
import lombok.Builder;
import lombok.Value;

/** A sale whose profit we can't know yet, with our best guess (W4 suggestion). */
@Value
@Builder(toBuilder = true)
public class UnresolvedRow
{
	/** Stable suggestion key. */
	String key;
	UnresolvedKind kind;
	String accountId;
	/** All accounts view: whose sale it is, else null. */
	String accountName;
	int itemId;
	String itemName;
	long qty;
	/** Right of the name: "sold 1.48B", "held 34d". */
	String headline;
	/** What we think happened, to be asked: "One you kept", "Bought on Alt", "An investment"; null when nothing fits. */
	String guess;
	/** What the guess does to profit, 0 when nothing; null when that isn't known. */
	Long guessEffect;
	/** What the guess leaves open: "covers 3 of 5"; or null. */
	String guessNote;
	/** Null when there is no guess (only the detail page can resolve it). */
	Confidence confidence;
	/** The guess may be sure, but the engine hasn't checked it yet (pre-2.0 backlog): shown as "not checked yet". */
	boolean checking;
	/** gp at stake, for sorting and group totals. */
	long gp;
	long atMs;
}
