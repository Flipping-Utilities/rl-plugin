package com.flippingutilities.v2.model;

import lombok.Builder;
import lombok.Value;

/**
 * Coalesced fills of one trade ({@code k = "f"}), immutable. One record per trade per flush: on completion or cancel,
 * on logout, and at most hourly while the offer is active. It covers every fill observed since the previous flush:
 * {@code qty}/{@code spent} are the deltas, {@code [atMin, atMax]} the time range of those fills.
 * <p>
 * Time-range rule: as a lot (buy) it is available from {@code atMin}; as an outflow (sell) it is ordered at
 * {@code atMax}. Tax is computed per fill record at {@code atMax} ({@link Tax#fillTax}).
 */
@Value
@Builder(toBuilder = true)
public class FillRecord implements LedgerRecord
{
	String tradeId;
	/** 0, 1, 2... per trade. The pair (tradeId, seq) is the identity; the ref is {@code f:<tradeId>:<seq>}. */
	int seq;
	String account;
	/** Copied from the trade so a fill line is self-contained (per-item index, validator). */
	int itemId;
	boolean buy;
	long qty;
	/** gp exchanged for these units, before tax. */
	long spent;
	long atMin;
	long atMax;
	Quality quality;
	String extra;

	@Override
	public String kind()
	{
		return Kinds.FILL;
	}

	public String ref()
	{
		return Refs.fill(tradeId, seq);
	}

	/** Order time: availability for a buy, ordering point for a sell. */
	public long orderTime()
	{
		return buy ? atMin : atMax;
	}

	/** GE tax of this record (0 for buys). */
	public long tax()
	{
		return buy ? 0 : Tax.fillTax(itemId, qty, spent, atMax);
	}
}
