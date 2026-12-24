package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The transactions among journal lines that weren't voided, in whatever order the lines come. A transaction and its void can be
 * in the journals of different accounts (what follows from an account's trade or choice is written in that account's journal,
 * also when it is another account's sale), and journals are read one after the other: a void can come first. A void is for good:
 * its transaction never counts again, a new one takes its place.
 *
 * <p>Which journals to read for an account's transactions: {@link LedgerEngine#journalsOf}.
 *
 * @param <T> what to keep of a transaction
 */
public final class LiveTransactions<T>
{
	private final Map<String, T> live = new LinkedHashMap<>();
	private final Set<String> voided = new HashSet<>();

	/**
	 * @param keep what to keep when it is a transaction; null: this version of it doesn't count
	 * @return whether the line is a transaction or a void
	 */
	public boolean add(LedgerRecord r, T keep)
	{
		if (r instanceof TransactionRecord)
		{
			String id = ((TransactionRecord) r).getId();
			if (keep == null)
			{
				live.remove(id);
			}
			else if (!voided.contains(id))
			{
				live.put(id, keep);
			}
			return true;
		}
		if (r instanceof VoidRecord)
		{
			String id = ((VoidRecord) r).getTransactionId();
			voided.add(id);
			live.remove(id);
			return true;
		}
		return false;
	}

	public List<T> all()
	{
		return new ArrayList<>(live.values());
	}
}
