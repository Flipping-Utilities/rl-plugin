package com.flippingutilities.v2.live;

/** An open lot: the unsold part of a buy. */
public final class OpenLot
{
	public final String tradeId;
	public final long openedAt;
	public final long qty;
	public final long remainingQty;
	/** Null when what was paid for it isn't known. */
	public final Long remainingCost;

	public OpenLot(String tradeId, long openedAt, long qty, long remainingQty, Long remainingCost)
	{
		this.tradeId = tradeId;
		this.openedAt = openedAt;
		this.qty = qty;
		this.remainingQty = remainingQty;
		this.remainingCost = remainingCost;
	}
}
