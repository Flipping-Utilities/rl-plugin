package com.flippingutilities.v2.ui.model;

import java.util.List;
import lombok.Value;

/** "Change pairing…" on a sale: pair it with an earlier buy (flip) or a later one (reverse flip). */
@Value
public class SwapPreview
{
	String saleKey;
	/** "Sale 1 @ 15,400,000 (Thu 10 Dec)" */
	String saleText;
	/** Currently a reverse flip. */
	boolean reverseNow;
	/** "Oct 2 @ 14,100,000" */
	String earlierBuyText;
	/** Later buys a reverse flip could pair with; empty means it waits for the rebuy. */
	List<String> laterBuys;
	/** Where the displaced earlier buy goes when made a reverse flip (owner: Kept). */
	MoveTarget displacedTo;
	/** Before/after of switching to the other pairing. */
	ChangePreview preview;
}
