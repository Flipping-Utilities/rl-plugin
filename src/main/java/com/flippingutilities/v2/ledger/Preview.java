package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.List;
import lombok.Value;

/**
 * What a choice does (or did, for {@link LedgerEngine#apply}): the transactions it voids and writes, the profit and
 * unresolved (missing buy) deltas and the open-lot changes. Computed on a ledger built from the affected items' full
 * history, so it is exactly what an apply journals.
 */
@Value
public class Preview
{
	/** Lines an apply journals (or journaled): the choice itself, then voids, engine movements and transactions. */
	List<LedgerRecord> records;
	List<TransactionRecord> added;
	List<TransactionRecord> removed;
	/** Σ known profit after − before. */
	long profitDelta;
	/** Missing-buy units and their sale value after − before (negative = fewer unresolved units). */
	long unresolvedQtyDelta;
	long unresolvedValueDelta;
	List<LotDelta> lots;
	/** Items and accounts that were recalculated. */
	List<Integer> items;
	List<String> accounts;
	/** Time spent loading the items' history from the store, replaying it, and applying the choice (with the diff). */
	long loadMicros;
	long replayMicros;
	long applyMicros;

	@Value
	public static class LotDelta
	{
		String ref;
		Pool pool;
		long qtyBefore;
		long qtyAfter;
	}

	public long totalMicros()
	{
		return loadMicros + replayMicros + applyMicros;
	}

	/**
	 * True when another preview of the same choices has the same effect: profit, unresolved units and value, open-lot
	 * changes, and as many transactions added and removed (a recalculation gives new transactions new ids).
	 */
	public boolean sameEffect(Preview o)
	{
		return o != null && profitDelta == o.profitDelta && unresolvedQtyDelta == o.unresolvedQtyDelta
			&& unresolvedValueDelta == o.unresolvedValueDelta && lots.equals(o.lots) && added.size() == o.added.size()
			&& removed.size() == o.removed.size();
	}
}
