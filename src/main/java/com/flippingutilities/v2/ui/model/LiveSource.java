package com.flippingutilities.v2.ui.model;

/**
 * Trade tab data: session strip, the 8 slots and the watchlist. Seam for W11's {@code LiveSnapshot}: an adapter maps
 * {@code SessionTotals}, {@code SlotView} and {@code Position} + {@code LimitInfo} + {@code MarketPrices} one to one
 * (see docs/v2/sidebar.md).
 * <p>
 * Threading: called on the sidebar worker thread, never on the EDT or the client thread. Must return quickly
 * (it reads a published snapshot); never blocks on I/O.
 */
public interface LiveSource
{
	TradeSnapshot trade(AccountScope scope, long nowMs);
}
