package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LastPrices;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * The last buy, sell and flip of items the ledger's hot window (two months) no longer shows, read from the item's own
 * history the first time a surface shows the item, then kept. Nothing is read at start, and nothing for an item the
 * account never traded (the snapshot's activity says so).
 * <p>
 * What is kept holds until a line about older trades of that item is journaled (an edit, a deletion, a late or synced
 * trade), or its account's history is replaced. Any thread, except {@link #journaled} (ledger thread).
 */
final class OlderPrices
{
	private final Supplier<LedgerSnapshot> snapshot;
	/** Reads one item's history: (account, item) → its last prices. */
	private final BiFunction<String, Integer, CompletableFuture<LastPrices>> read;
	/** account → item → its last prices over the whole history, being read or read. */
	private final Map<String, Map<Integer, CompletableFuture<LastPrices>>> known = new ConcurrentHashMap<>();
	private final AtomicLong changes = new AtomicLong();

	OlderPrices(Supplier<LedgerSnapshot> snapshot, BiFunction<String, Integer, CompletableFuture<LastPrices>> read)
	{
		this.snapshot = snapshot;
		this.read = read;
	}

	/** The item's last prices over the account's whole history (never null). Done at once unless its history must be read. */
	CompletableFuture<LastPrices> of(String account, int itemId)
	{
		LedgerSnapshot s = snapshot.get();
		LastPrices hot = s.lastPrices(account, itemId);
		LastPrices newest = hot == null ? LastPrices.NONE : hot;
		if (newest.isComplete() || !traded(s, account, itemId))
		{
			return CompletableFuture.completedFuture(newest);
		}
		Map<Integer, CompletableFuture<LastPrices>> items = known.computeIfAbsent(account, k -> new ConcurrentHashMap<>());
		CompletableFuture<LastPrices> older = items.computeIfAbsent(itemId, id -> read.apply(account, id));
		if (older.isCompletedExceptionally())
		{
			items.remove(itemId, older); // a read that failed is tried again
			return CompletableFuture.completedFuture(newest);
		}
		return older.thenApply(newest::over);
	}

	/** The account has the item in its history: sold or used at some time, or still held. */
	private static boolean traded(LedgerSnapshot s, String account, int itemId)
	{
		Map<Integer, long[]> items = s.getActivity().get(account);
		return items != null && items.containsKey(itemId) || s.position(account, itemId) != null
			|| s.lastPrices(account, itemId) != null;
	}

	/** Moves when something kept was dropped: a surface that shows older prices asks again. */
	long changes()
	{
		return changes.get();
	}

	/** Lines written to (or followed from) an account's journal: what they say about trades before {@code hotStart} counts. */
	void journaled(String account, List<StoredRecord> lines, long hotStart)
	{
		Map<Integer, CompletableFuture<LastPrices>> items = known.get(account);
		if (items == null || items.isEmpty())
		{
			return;
		}
		boolean dropped = false;
		for (StoredRecord s : lines)
		{
			if (!live(s.getRecord(), hotStart))
			{
				if (s.getItems() == null || s.getItems().length == 0) // about the whole account
				{
					items.clear();
					dropped = true;
				}
				else
				{
					for (int item : s.getItems())
					{
						dropped |= items.remove(item) != null;
					}
				}
			}
		}
		if (dropped)
		{
			changes.incrementAndGet();
		}
	}

	/** A line about a trade of now, which the hot window shows by itself. */
	private static boolean live(LedgerRecord r, long hotStart)
	{
		if (r instanceof TradeRecord)
		{
			TradeRecord t = (TradeRecord) r;
			return t.getUpdatedAt() >= hotStart && !t.isDeleted() && !t.isExcluded();
		}
		if (r instanceof FillRecord)
		{
			return ((FillRecord) r).getAtMax() >= hotStart;
		}
		return r instanceof TransactionRecord && ((TransactionRecord) r).getClosedAt() >= hotStart;
	}

	/** The account's history was replaced (a rebuild, a restore) or closed. */
	void forget(String account)
	{
		if (known.remove(account) != null)
		{
			changes.incrementAndGet();
		}
	}
}
