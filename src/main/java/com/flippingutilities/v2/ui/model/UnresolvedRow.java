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
	int itemId;
	String itemName;
	long qty;
	/** Right of the name: "sold 1.48B". */
	String headline;
	/** "from {Kept}", "blowpipe + 20K scales", "rebought 9h later". */
	String guess;
	/** Result of the guess in gp ("+73M"), or null when it's a word ({@link #guessResult}). */
	Long guessEffect;
	String guessResult;
	/** Null when there is no guess (only the detail page can resolve it). */
	Confidence confidence;
	/** The guess may be sure, but the engine hasn't checked it yet (pre-2.0 backlog): shown as "not checked yet". */
	boolean checking;
	/** gp at stake, for sorting and group totals. */
	long gp;
	long atMs;
}
