package com.flippingutilities.v2.model;

import lombok.Builder;
import lombok.Value;

/**
 * One GE order ({@code k = "t"}): an upsert, the last line for an id wins. The same facts as the sync contract's
 * trade. {@code filledQty}/{@code spent} are cumulative and never decrease; fill records carry the deltas.
 * A trade line is written with every fill flush, so every journal file holding a fill also holds its trade.
 */
@Value
@Builder(toBuilder = true)
public class TradeRecord implements LedgerRecord
{
	/** Stable trade id (OfferEvent uuid, kept across fills, restarts and cancels). */
	String id;
	/** Account hash; null inside an account's own journal (implied by the folder). */
	String account;
	int itemId;
	boolean buy;
	Integer slot;
	/** Listed (offer) price per unit, persisted from 2.0 on; null when unknown. */
	Long offerPrice;
	long totalQty;
	long filledQty;
	/** Total gp exchanged for the filled units, before tax. */
	long spent;
	TradeState state;
	long createdAt;
	long updatedAt;
	Integer ticksToFirstFill;
	/** "plugin", "site" or "import". */
	String source;
	String note;
	boolean excluded;
	boolean deleted;
	/** Pool tag for this trade's units (null = the account/item default). */
	Pool pool;
	Long modifiedAt;
	/**
	 * This record is a second copy of that trade: two PCs recorded the same order, and its units are in that one. Set together with
	 * {@link #deleted}, and like a mark it goes by {@link #modifiedAt}.
	 */
	String sameAs;
	String extra;

	/** The trade that has this copy's units, or null: it counts by itself, or the player deleted it. */
	public String copyOf()
	{
		return deleted ? sameAs : null;
	}

	@Override
	public String kind()
	{
		return Kinds.TRADE;
	}
}
