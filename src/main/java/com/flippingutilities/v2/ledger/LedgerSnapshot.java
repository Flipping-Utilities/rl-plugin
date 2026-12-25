package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.Value;

/**
 * Immutable view the engine publishes after every command (volatile swap; readers never lock). Holds what the live
 * surfaces and the sidebar read in O(1): positions per account and item, holdings by pool, the session's sales and
 * totals, unresolved totals and pending suggestions. Reports over older periods go through
 * {@link LedgerEngine#totals}.
 * <p>
 * The {@code long[]} counters (holdings, session totals, unresolved, activity) are copied on every read: change the
 * copy at will, the snapshot stays as published.
 */
@Value
public class LedgerSnapshot
{
	public static final LedgerSnapshot EMPTY = new LedgerSnapshot(0, 0, 0, Collections.emptyMap(), Collections.emptyMap(),
		Collections.emptyList(), Collections.emptyMap(), Collections.emptyMap(), Collections.emptyList(), Collections.emptyList(),
		Collections.emptyMap(), Collections.emptyList(), Collections.emptyMap(), 0, Collections.emptyMap(), Collections.emptySet(),
		Collections.emptyMap());

	/** Columns of {@link #activity}. */
	public static final int ACT_COUNT = 0, ACT_MISSING_QTY = 1, ACT_MISSING_PROCEEDS = 2, ACT_LAST_MONTH = 3;

	/** When the month in {@link #ACT_LAST_MONTH} began (epoch ms, UTC): months count from year 0. */
	public static long monthStart(long activityMonth)
	{
		return IndexMath.yearMonth((int) activityMonth).atDay(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli();
	}

	long generation;
	long computedAt;
	long sessionStart;
	/** account → item → position (held items only). */
	Map<String, Map<Integer, LedgerPosition>> positions;
	/** account → pool → {qty, known cost}. */
	Map<String, Map<Pool, long[]>> holdings;
	/** Transactions closed since the session start, oldest first (every account). */
	List<TransactionRecord> sessionSales;
	/** account → {count, profit (known), unknown count} of the session's transactions. */
	Map<String, long[]> sessionTotals;
	/** account → {missing-buy units, their sale value}, whole history. */
	Map<String, long[]> unresolved;
	List<SuggestionRecord> suggestions;
	/** Active transactions of the hot window (recent months), oldest first. */
	List<TransactionRecord> recent;
	/**
	 * account → item → {transactions, missing-buy units, their sale value, last UTC epoch month with either}, from the
	 * index (whole history). Lets W4's detectors pick the items to load one at a time without reading the journals.
	 */
	Map<String, Map<Integer, long[]>> activity;
	/**
	 * Active (not reverted) answers, dismissals and standing rules, latest version per id, in arrival order. W4 reads
	 * them to hide dismissed suggestions, apply dismiss rules and list what was resolved.
	 */
	List<DecisionRecord> answers;
	/**
	 * account → item → its latest trades and sale in the hot window (held or not), for the live surfaces: last buy/sell
	 * prices, chart dots, the last flip. An item last traded before it isn't here ({@link LastPrices#of} reads it).
	 */
	Map<String, Map<Integer, LastPrices>> lastPrices;
	/** When the hot window ({@link #recent}) begins. */
	long hotStart;
	/**
	 * account → a number that changes when its months before {@link #hotStart} do (a synced, voided or recalculated old
	 * sale): what was read of them holds while it stays. No entry: nothing that old.
	 */
	Map<String, Long> oldVersions;
	/** Trade ids of the sell orders still in a slot, that sold something since {@link #hotStart}. */
	Set<String> selling;
	/**
	 * Active choices that aren't in effect (what they name isn't here, or is used otherwise), with the item each is about (0: none). They
	 * count again as soon as they can.
	 */
	Map<DecisionRecord, Integer> notApplied;

	public LedgerPosition position(String account, int itemId)
	{
		Map<Integer, LedgerPosition> m = positions.get(account);
		return m == null ? null : m.get(itemId);
	}

	public LastPrices lastPrices(String account, int itemId)
	{
		Map<Integer, LastPrices> m = lastPrices.get(account);
		return m == null ? null : m.get(itemId);
	}
}
