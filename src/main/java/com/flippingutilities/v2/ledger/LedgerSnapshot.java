package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import lombok.Value;

/**
 * Immutable view the engine publishes after every command (volatile swap; readers never lock). Holds what the live
 * surfaces and the sidebar read in O(1): positions per account and item, holdings by pool, the session's sales and
 * totals, unresolved totals and pending suggestions. Reports over older periods go through
 * {@link LedgerEngine#totals}.
 */
@Value
public class LedgerSnapshot
{
	public static final LedgerSnapshot EMPTY = new LedgerSnapshot(0, 0, 0, Collections.emptyMap(), Collections.emptyMap(),
		Collections.emptyList(), Collections.emptyMap(), Collections.emptyMap(), Collections.emptyList(), Collections.emptyList());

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

	public LedgerPosition position(String account, int itemId)
	{
		Map<Integer, LedgerPosition> m = positions.get(account);
		return m == null ? null : m.get(itemId);
	}
}
