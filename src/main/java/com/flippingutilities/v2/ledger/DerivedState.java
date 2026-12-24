package com.flippingutilities.v2.ledger;

import java.util.List;
import lombok.Builder;
import lombok.Singular;
import lombok.Value;

/**
 * What the engine needs on login without reading old months: open lots ({@code lots.json.gz}) and per-month per-item
 * totals ({@code totals.json.gz}), valid as of journal {@link #position}. On load the engine replays only the lines after
 * {@code position} (normally none: it saves on logout and after each flush batch). If the state is missing, its
 * {@link #engineVersion} differs from {@link LedgerEngine#ENGINE_VERSION}, or its position is ahead of the journal, the
 * engine rebuilds from {@link LedgerStore#loadAll} and saves a fresh one.
 *
 * <p>Plain values, Gson-friendly. {@link #engineState} is compact JSON owned by the engine (book watermarks, open-short
 * ids, policy progress…); the store persists it verbatim and never parses it.</p>
 */
@Value
@Builder(toBuilder = true)
public class DerivedState
{
	int engineVersion;
	/** Last journal position this state includes. */
	long position;
	long savedAt;
	@Singular
	List<OpenLot> lots;
	@Singular("total")
	List<MonthItemTotals> index;
	String engineState;

	/** Open units {@code [from, to)} of an inflow source (fill or movement). */
	@Value
	@Builder(toBuilder = true)
	public static class OpenLot
	{
		String account;
		int itemId;
		String ref;
		long from;
		long to;
		/** Wire name of the pool. */
		String pool;
		/** Order time from which the units are available (a0 for buys, a for movements, move time for moved units). */
		long availableAt;
		/** The source's own order time (openedAt of the transactions that use it). */
		long orderTime;
		/** Source quantity and total (null = unknown cost), so any sub-range's cost is {@code Shares.share}. */
		long sourceQty;
		Long sourceTotal;
		/** Tie-breaks of the source order key: trade createdAt (movements: their time) and trade id / movement id. */
		long tieCreatedAt;
		/** Craft lots: the producing transaction (usable only while it is active). Null otherwise. */
		String producer;
	}

	/**
	 * Totals of the active transactions recognized ({@code a}) in one UTC month, per account, item, kind and pool.
	 * Built from stored totals only (periods never re-match). A recipe counts under its root item.
	 */
	@Value
	@Builder(toBuilder = true)
	public static class MonthItemTotals
	{
		/** {@code YYYY-MM}. */
		String month;
		String account;
		int itemId;
		/** Wire names of TxKind and Pool. */
		String kind;
		String pool;
		int count;
		/** Output units. */
		long qty;
		long proceeds;
		long tax;
		/** Σ known cost / profit; transactions with unknown profit are counted in {@link #unknownCount}. */
		long cost;
		long profit;
		int unknownCount;
		/** Only on the row with {@code kind == null}: sold units no transaction funds (missing buys) whose sale is in
		 * this month, and their proceeds before tax. */
		long missingQty;
		long missingProceeds;
		/** How many of {@link #count} are further parts of a sale the month already counts (an order recorded in parts). */
		int parts;
		/** The sales this row counts that other months count too. */
		@Singular("across")
		List<String> across;
	}
}
