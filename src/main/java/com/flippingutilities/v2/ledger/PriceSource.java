package com.flippingutilities.v2.ledger;

/**
 * Market unit values for valuations the engine locks into transactions (produced {@code market} mode) and for
 * "value now" in snapshots. Production: wiki 1 h average, falling back to 6 h / 24 h, then latest (owner, kickoff).
 */
@FunctionalInterface
public interface PriceSource
{
	/** Unit value of the item at (or just before) {@code atMs}, or null when unknown. */
	Long unitValue(int itemId, long atMs);

	PriceSource NONE = (item, at) -> null;
}
