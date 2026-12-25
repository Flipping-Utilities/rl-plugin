package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.io.IOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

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
		/** All results of 1.x, also those that ended. */
		final List<StoredRecord> of1x = new ArrayList<>();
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
	static LedgerEngine.ItemHistory read(LedgerStore store, Set<String> accounts, Set<String> journals, int item, Function<String, Long> frozenBefore)
		throws IOException
	{
		ItemHistories h = new ItemHistories(store, accounts, Collections.singleton(item));
		for (String a : journals)
		{
			store.loadItem(a, item, s -> h.add(s, a));
		}
		return h.all(frozenBefore).get(item);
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
			else if (x != null && ItemTags.isLegacy(x))
			{
				o.of1x.add(s);
			}
		}
	}

	/**
	 * Each item's history: its facts and choices, and its transactions that weren't voided.
	 *
	 * @param frozenBefore an account's freeze cutover, or null
	 */
	Map<Integer, LedgerEngine.ItemHistory> all(Function<String, Long> frozenBefore)
	{
		Map<Integer, LedgerEngine.ItemHistory> out = new LinkedHashMap<>();
		byItem.forEach((item, o) ->
		{
			List<TransactionRecord> live = o.tx.all();
			KeptSales old = new KeptSales(frozenBefore);
			o.lines.forEach(s -> old.add(null, s.getRecord()));
			Set<String> there = new HashSet<>();
			live.forEach(x -> there.add(x.getId()));
			for (StoredRecord s : o.of1x)
			{
				TransactionRecord x = (TransactionRecord) s.getRecord();
				if (there.contains(x.getId()))
				{
					old.stands(x);
				}
				else
				{
					old.ended(x);
				}
			}
			out.put(item, new LedgerEngine.ItemHistory(o.lines, live, old.kept(), o.of1x));
		});
		return out;
	}
}
