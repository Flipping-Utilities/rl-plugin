package com.flippingutilities.v2.live;

/** An open lot: the unsold part of a buy. */
public final class OpenLot
{
	public final String tradeId;
	public final long openedAt;
	public final long qty;
	public final long remainingQty;
	public final long remainingCost;

	public OpenLot(String tradeId, long openedAt, long qty, long remainingQty, long remainingCost)
	{
		this.tradeId = tradeId;
		this.openedAt = openedAt;
		this.qty = qty;
		this.remainingQty = remainingQty;
		this.remainingCost = remainingCost;
	}
}
