package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.io.IOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Item histories being read: the lines of a read in journal order, handed to each item they concern. The one place that
 * decides what a history holds, whether one item is read or several together.
 *
 * <p>Several items are read a month at a time ({@link #steps}), each month once for all of them. Everything here runs on
 * the ledger thread; the steps are separate so that live trades get in between.
 */
final class ItemHistories
{
	/**
	 * Lines read together at most, counted before reading where the store can (about 600 bytes each, so 2 to 3 MB). An item
	 * with more lines is read alone.
	 */
	static final int MAX_LINES = 4000;

	private static final class One
	{
		final List<StoredRecord> lines = new ArrayList<>();
		final LiveTransactions<TransactionRecord> tx = new LiveTransactions<>();
	}

	/** One month of one account (every month at once when the store doesn't list them). */
	static final class Step
	{
		private final String account;
		private final YearMonth month;

		private Step(String account, YearMonth month)
		{
			this.account = account;
			this.month = month;
		}
	}

	private final LedgerStore store;
	/** The accounts whose histories these are. Of the other journals read, only these accounts' transactions and the voids count. */
	private final Set<String> accounts;
	private final Map<Integer, One> byItem = new LinkedHashMap<>();
	private int size;

	private ItemHistories(LedgerStore store, Set<String> accounts, Collection<Integer> items)
	{
		this.store = store;
		this.accounts = accounts;
		for (int item : items)
		{
			byItem.put(item, new One());
		}
	}

	/**
	 * One item, whole.
	 *
	 * @param journals the accounts whose journals to read: these and those they were linked with ({@link ComponentGraph#everLinked})
	 */
	static LedgerEngine.ItemHistory read(LedgerStore store, Set<String> accounts, Set<String> journals, int item) throws IOException
	{
		ItemHistories h = new ItemHistories(store, accounts, Collections.singleton(item));
		for (String a : journals)
		{
			store.loadItem(a, item, s -> h.add(s, a));
		}
		return h.all().get(item);
	}

	/** The first of the items, in their order, that fit in {@link #MAX_LINES} together; at least one. Nothing is read yet. */
	static ItemHistories together(LedgerStore store, Set<String> accounts, Set<String> journals, Collection<Integer> items)
		throws IOException
	{
		List<Integer> some = new ArrayList<>();
		long lines = 0;
		for (int item : items)
		{
			for (String a : journals)
			{
				lines += store.countLines(a, item);
			}
			if (!some.isEmpty() && lines > MAX_LINES)
			{
				break;
			}
			some.add(item);
		}
		return new ItemHistories(store, accounts, some);
	}

	List<Step> steps(Set<String> journals) throws IOException
	{
		List<Step> out = new ArrayList<>();
		for (String a : journals)
		{
			List<YearMonth> months = store.months(a);
			if (months == null)
			{
				out.add(new Step(a, null));
				continue;
			}
			for (YearMonth m : months)
			{
				out.add(new Step(a, m));
			}
		}
		return out;
	}

	/** Reads a step; false when several items turned out to have too many lines to be held together. */
	boolean read(Step s) throws IOException
	{
		if (s.month == null)
		{
			store.loadItems(s.account, byItem.keySet(), line -> add(line, s.account));
		}
		else
		{
			store.loadItemsMonth(s.account, s.month, byItem.keySet(), line -> add(line, s.account));
		}
		return byItem.size() == 1 || size <= 2 * MAX_LINES;
	}

	private void add(StoredRecord line, String account)
	{
		StoredRecord s = LedgerEngine.withAccount(line, account);
		LedgerRecord r = s.getRecord();
		TransactionRecord x = r instanceof TransactionRecord ? (TransactionRecord) r : null;
		if (!accounts.contains(account) && !(r instanceof VoidRecord || x != null && accounts.contains(x.getAccount())))
		{
			return;
		}
		for (int item : s.getItems())
		{
			One o = byItem.get(item);
			if (o == null)
			{
				continue;
			}
			size++;
			if (!o.tx.add(r, x))
			{
				o.lines.add(s);
			}
		}
	}

	/** Each item's history: its facts and choices, and its transactions that weren't voided. */
	Map<Integer, LedgerEngine.ItemHistory> all()
	{
		Map<Integer, LedgerEngine.ItemHistory> out = new LinkedHashMap<>();
		byItem.forEach((item, o) -> out.put(item, new LedgerEngine.ItemHistory(o.lines, o.tx.all())));
		return out;
	}
}
