package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.SaleResult;

/**
 * W4 hook for the {@code [Flip]} completion line of a sale with a missing buy: a short guess from the Unresolved
 * detectors ("guess: from Kept +73M"), or null when there is none yet (the detectors run after the sale reaches the
 * ledger, so the first line often has none). Called on the live adapter thread; must be cheap and never block.
 */
public interface MissingBuyHint
{
	MissingBuyHint NONE = sale -> null;

	String hint(SaleResult sale);
}
