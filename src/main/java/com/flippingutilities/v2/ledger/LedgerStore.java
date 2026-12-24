package com.flippingutilities.v2.ledger;

import java.io.IOException;
import java.time.YearMonth;
import java.util.List;
import java.util.Optional;

/**
 * Persistence the engine needs (implemented by W1's journal store; {@link InMemoryLedgerStore} for tests).
 *
 * <p>Threading: every method is called from the ledger thread only (docs/v2/records.md §15). Implementations may do
 * their IO inline or hand appends to their own writer, but must keep arrival order and must not return from
 * {@link #append} before the batch is ordered (a later load must see it).</p>
 *
 * <p>Months are <b>arrival months</b> (UTC, from {@link StoredRecord#getArrivedAt()}): a line lives in the file of the
 * month it was appended in. Choices ({@code acct}, {@code pol}, {@code d}) are few and needed by every replay, so
 * {@link #loadHot} always delivers all of them, whatever their month.</p>
 *
 * <p>Loads deliver records in arrival order (ascending position) to the sink and skip malformed lines (counting them is
 * the store's business). Unknown record kinds are delivered as {@code UnknownRecord}; the engine skips them.</p>
 */
public interface LedgerStore
{
	/** Accounts (account hash strings) that have a journal in this profile. */
	List<String> accounts() throws IOException;

	/**
	 * Appends one batch to an account's journal, in order, as one write (all lines or, after a crash, a prefix that tail
	 * repair cuts back to whole lines). Returns the batch with positions assigned.
	 */
	List<StoredRecord> append(String account, List<StoredRecord> batch) throws IOException;

	/**
	 * {@link #append} for lines pulled from osrs.cloud (sync v2): the store marks them so they are never pushed back.
	 * Stores without sync keep them like any line.
	 */
	default List<StoredRecord> appendRemote(String account, List<StoredRecord> batch) throws IOException
	{
		return append(account, batch);
	}

	/** Whether the account's folder is out of its place for a moment: it reads as empty, and nothing may be written to it. */
	default boolean isAway(String account)
	{
		return false;
	}

	/** Whether the account has a folder here. One that was deleted, or was never here, can still be named by another's choices. */
	default boolean isHere(String account)
	{
		return true;
	}

	/** Whether a choice can be the account's first line here. Not where a folder it would make stands in a deleted account's place. */
	default boolean takesChoices(String account)
	{
		return true;
	}

	/**
	 * Hot window: every line of the arrival months {@code >= fromMonth}, plus every {@code acct}/{@code pol}/{@code d}
	 * line of older months, in position order.
	 */
	void loadHot(String account, YearMonth fromMonth, RecordSink sink) throws IOException;

	/** Every line whose {@link StoredRecord#getItems()} contains {@code itemId}, all months, in position order. */
	void loadItem(String account, int itemId, RecordSink sink) throws IOException;

	/**
	 * Every line concerning any of the items, each once, in position order. Stores override it to read each month
	 * once for the whole set (a rebuild of many components); the default asks item by item.
	 */
	default void loadItems(String account, java.util.Set<Integer> itemIds, RecordSink sink) throws IOException
	{
		java.util.TreeMap<Long, StoredRecord> lines = new java.util.TreeMap<>();
		for (int item : itemIds)
		{
			loadItem(account, item, s -> lines.putIfAbsent(s.getPosition(), s));
		}
		for (StoredRecord s : lines.values())
		{
			sink.accept(s);
		}
	}

	/**
	 * {@link #loadItems} for one arrival month of {@link #months} (a settle reads a batch of items a month at a time, so
	 * each ledger-thread step stays short). The default filters the whole month.
	 */
	default void loadItemsMonth(String account, YearMonth month, java.util.Set<Integer> itemIds, RecordSink sink)
		throws IOException
	{
		loadMonths(account, month, month, s -> {
			for (int i : s.getItems())
			{
				if (itemIds.contains(i))
				{
					sink.accept(s);
					return;
				}
			}
		});
	}

	/**
	 * How many lines concern the item, as far as the store knows without reading (0 when it doesn't): to decide what fits in
	 * memory together.
	 */
	default long countLines(String account, int itemId) throws IOException
	{
		return 0;
	}

	/** Every line of the arrival months {@code [from, to]} (inclusive), in position order. */
	void loadMonths(String account, YearMonth from, YearMonth to, RecordSink sink) throws IOException;

	/**
	 * Period totals of partial months: every transaction and void line of the arrival months {@code [from, to]} that
	 * may concern a transaction closed in one of the spans, each once, in position order. Stores may skip months that
	 * hold no such transaction and no void; the default delivers every line of those months.
	 */
	default void loadSettling(String account, YearMonth from, YearMonth to, List<TimeSpan> closedIn, RecordSink sink)
		throws IOException
	{
		loadMonths(account, from, to, sink);
	}

	/** The account's journal months in order, or null when the store can't list them (then it is read whole). */
	default List<YearMonth> months(String account) throws IOException
	{
		return null;
	}

	/**
	 * Indexes one month by item now, so the {@link #loadItemsMonth} reads after it stay short (a settle does it a month
	 * per step). Nothing when the store keeps no such index.
	 */
	default void indexMonth(String account, YearMonth month) throws IOException
	{
	}

	/** The whole journal (full replay, migration, rematch of the whole account), in position order. */
	void loadAll(String account, RecordSink sink) throws IOException;

	/** Derived state last saved for the account ({@code lots.json.gz} + {@code totals.json.gz}), empty if none/corrupt. */
	Optional<DerivedState> loadDerived(String account) throws IOException;

	/** Replaces the account's derived state (atomic: write temp + rename). */
	void saveDerived(String account, DerivedState state) throws IOException;

	/** Profile-level records: account groups ({@code grp}). Upsert semantics are the engine's (last line wins). */
	List<StoredRecord> appendProfile(List<StoredRecord> batch) throws IOException;

	void loadProfile(RecordSink sink) throws IOException;

	@FunctionalInterface
	interface RecordSink
	{
		void accept(StoredRecord record);
	}
}
