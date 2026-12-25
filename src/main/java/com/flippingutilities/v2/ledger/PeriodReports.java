package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.io.IOException;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * {@link LedgerEngine#totals}: totals of time spans from saved transactions only. Whole months come from the index,
 * partial months from the hot window or from the journal.
 *
 * <p>The spans of one call share one read: a custom range and the bars of its chart need the same old months, and
 * reading them again for every bar took seconds on a large history. Nothing is kept after the call, so its numbers are
 * always those of the journal as it is now (sync and a restore add lines to old months too).
 */
final class PeriodReports
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final EngineState state;
	private final ComponentGraph graph;
	private final SnapshotPublisher publisher;

	PeriodReports(EngineState state, ComponentGraph graph, SnapshotPublisher publisher)
	{
		this.state = state;
		this.graph = graph;
		this.publisher = publisher;
	}

	/** One result per span, in their order. */
	List<PeriodTotals> totals(List<TimeSpan> spans, Set<String> accts) throws IOException
	{
		List<Report> reports = new ArrayList<>(spans.size());
		List<TimeSpan> cold = new ArrayList<>();
		for (TimeSpan s : spans)
		{
			Report r = new Report(s);
			reports.add(r);
			cold.addAll(r.cold);
		}
		addWholeMonths(reports, accts);
		countOnce(reports, accts);
		Collection<Closed> loaded = cold.isEmpty() ? Collections.emptyList() : load(TimeSpan.union(cold), accts);
		List<PeriodTotals> out = new ArrayList<>(reports.size());
		for (Report r : reports)
		{
			for (TimeSpan part : r.cold)
			{
				for (Closed c : loaded)
				{
					r.addCut(part, c.tx, c.item, accts);
					if (part.contains(c.tx.getClosedAt()))
					{
						r.look(c.tx, c.item, accts);
					}
				}
			}
			for (TimeSpan part : r.hot)
			{
				for (TransactionRecord x : state.hotTx.values())
				{
					r.addCut(part, x, null, accts);
				}
			}
			for (TransactionRecord x : state.hotTx.values())
			{
				r.look(x, null, accts);
			}
			out.add(r.build());
		}
		return out;
	}

	/** The sales that several months count: once in a report over them, in the first it has. The months in memory go by their sales. */
	private void countOnce(List<Report> reports, Set<String> accts)
	{
		int hot = IndexMath.epochMonth(state.hotStart);
		state.index.across().forEach((sale, months) ->
		{
			for (long k : months)
			{
				int month = IndexMath.Acc.monthOf(k);
				String account = state.index.accountOf(k);
				if (month >= hot || accts != null && !accts.contains(account))
				{
					continue;
				}
				for (Report r : reports)
				{
					if (r.wholeFrom <= month && month <= r.wholeTo)
					{
						r.count(sale, IndexMath.Acc.itemOf(k), IndexMath.Acc.kindOf(k), IndexMath.Acc.poolOf(k), account);
					}
				}
			}
		});
	}

	private void addWholeMonths(List<Report> reports, Set<String> accts)
	{
		for (Map.Entry<Long, long[]> e : state.index.rows.entrySet())
		{
			String account = state.index.accountOf(e.getKey());
			if (accts != null && !accts.contains(account))
			{
				continue;
			}
			int month = IndexMath.Acc.monthOf(e.getKey());
			for (Report r : reports)
			{
				if (r.wholeFrom <= month && month <= r.wholeTo)
				{
					r.add(e.getKey(), account, e.getValue());
				}
			}
		}
	}

	/** A transaction read from the journal and the item it counts under. */
	private static final class Closed
	{
		final TransactionRecord tx;
		final int item;

		Closed(TransactionRecord tx, int item)
		{
			this.tx = tx;
			this.item = item;
		}
	}

	/**
	 * The accounts' transactions closed in the spans, voided ones left out, from every journal they can be in (so some of other
	 * accounts too: the caller takes those of its accounts): each journal month is read at most once. A
	 * transaction arrives in the month it closed or later, so older months aren't read; one that arrived in an earlier
	 * month (a clock set back) is left out whatever else is read, so a span's totals don't depend on the others.
	 */
	private Collection<Closed> load(List<TimeSpan> closedIn, Set<String> accts) throws IOException
	{
		int first = IndexMath.epochMonth(closedIn.get(0).getFromMs());
		int last = IndexMath.epochMonth(state.now());
		LiveTransactions<Closed> out = new LiveTransactions<>();
		for (String acct : accts == null ? state.accounts : graph.everLinked(accts))
		{
			state.store.loadSettling(acct, IndexMath.yearMonth(first), IndexMath.yearMonth(last), closedIn, s -> {
				Closed c = null;
				if (s.getRecord() instanceof TransactionRecord)
				{
					TransactionRecord x = LedgerEngine.withAccount((TransactionRecord) s.getRecord(), acct);
					c = counts(x.getClosedAt(), s.getArrivedAt(), closedIn) ? new Closed(x, publisher.itemOfRecord(x, s.getItems())) : null;
				}
				out.add(s.getRecord(), c);
			});
		}
		return out.all();
	}

	private static boolean counts(long closedAt, long arrivedAt, List<TimeSpan> closedIn)
	{
		for (TimeSpan s : closedIn)
		{
			if (s.contains(closedAt))
			{
				return arrivedAt >= closedAt || IndexMath.epochMonth(arrivedAt) >= IndexMath.epochMonth(closedAt);
			}
		}
		return false;
	}

	/** One span's totals being added up. */
	private final class Report
	{
		final TimeSpan span;
		/** The months counted whole, from the index: {@code [wholeFrom, wholeTo]} (none when from > to). */
		final int wholeFrom;
		final int wholeTo;
		/** The cut months at either end: in the hot window, or older. */
		final List<TimeSpan> hot = new ArrayList<>(2);
		final List<TimeSpan> cold = new ArrayList<>(2);

		private final long[] total = new long[WIDTH];
		private final Map<Integer, long[]> byItem = new TreeMap<>();
		private final Map<TxKind, long[]> byKind = new EnumMap<>(TxKind.class);
		private final Map<Pool, long[]> byPool = new EnumMap<>(Pool.class);
		private final Map<String, long[]> byAccount = new TreeMap<>();
		private final Map<Integer, Map<TxKind, long[]>> kindsByItem = new HashMap<>();
		private final Map<Integer, Set<String>> accountsByItem = new TreeMap<>();
		private final Map<Integer, Long> lastByItem = new TreeMap<>();
		private final long[] investments = new long[WIDTH];
		private int firstMonth = Integer.MAX_VALUE;
		/** Sales with a part counted already: those of the months in memory, of cut months, and those that several months count. */
		private final Map<String, PeriodTotals.Counted> sales = new HashMap<>();
		/** Transactions of the cut months, in rows like the index's. */
		private final IndexMath.Acc cut = new IndexMath.Acc();

		Report(TimeSpan span)
		{
			this.span = span;
			int first = IndexMath.epochMonth(span.getFromMs());
			int last = IndexMath.epochMonth(span.getToMs() - 1);
			boolean cutStart = span.getFromMs() > monthStart(first);
			boolean cutEnd = span.getToMs() < monthStart(last + 1);
			wholeFrom = cutStart ? first + 1 : first;
			wholeTo = cutEnd ? last - 1 : last;
			if (cutStart)
			{
				addPart(first);
			}
			if (cutEnd && !(cutStart && first == last))
			{
				addPart(last);
			}
		}

		private void addPart(int month)
		{
			long start = monthStart(month);
			TimeSpan part = new TimeSpan(Math.max(span.getFromMs(), start), Math.min(span.getToMs(), monthStart(month + 1)));
			if (part.getFromMs() < part.getToMs())
			{
				(start >= state.hotStart ? hot : cold).add(part);
			}
		}

		/** Counts the transaction when it closed in the part (item null: looked up). */
		void addCut(TimeSpan part, TransactionRecord x, Integer item, Set<String> accts)
		{
			if (part.contains(x.getClosedAt()) && (accts == null || accts.contains(x.getAccount())))
			{
				cut.add(x, item != null ? item : publisher.itemOfRecord(x), 1);
			}
		}

		/** What the counted rows don't say of a transaction: when it closed, and whether it is one more part of a counted sale. */
		void look(TransactionRecord x, Integer known, Set<String> accts)
		{
			if (!span.contains(x.getClosedAt()) || (accts != null && !accts.contains(x.getAccount())))
			{
				return;
			}
			int item = known != null ? known : publisher.itemOfRecord(x);
			if (countsForItem(x.getType()))
			{
				lastByItem.merge(item, x.getClosedAt(), Math::max);
			}
			String sale = x.getProfit() == null ? null : PeriodTotals.saleOf(x);
			boolean here = x.getClosedAt() >= state.hotStart || IndexMath.epochMonth(x.getClosedAt()) < wholeFrom
				|| IndexMath.epochMonth(x.getClosedAt()) > wholeTo;
			if (here && sale != null && PeriodTotals.isSale(x.getType()))
			{
				count(sale, item, x.getType(), x.getPool() == null ? Pool.FLIP : x.getPool(), x.getAccount());
			}
		}

		/** A result of a sale: another flip only when it is the first. */
		void count(String sale, int item, TxKind kind, Pool pool, String account)
		{
			if (sales.putIfAbsent(sale, new PeriodTotals.Counted(item, kind, pool == null ? Pool.FLIP : pool, account)) != null)
			{
				long[] v = new long[WIDTH];
				v[NOT_FLIPS] = 1;
				add(item, kind, pool == null ? Pool.FLIP : pool, account, v);
			}
		}

		void add(long key, String account, long[] row)
		{
			if (IndexMath.Acc.isEmpty(row))
			{
				return;
			}
			TxKind kind = IndexMath.Acc.kindOf(key);
			int month = IndexMath.Acc.monthOf(key);
			int item = IndexMath.Acc.itemOf(key);
			long[] v = row.length == WIDTH ? row : java.util.Arrays.copyOf(row, WIDTH);
			v[NOT_FLIPS] = month < IndexMath.epochMonth(state.hotStart) ? row[IndexMath.PARTS] : 0;
			if (row[IndexMath.COUNT] != 0)
			{
				firstMonth = Math.min(firstMonth, month);
				if (countsForItem(kind))
				{
					accountsByItem.computeIfAbsent(item, x -> new TreeSet<>()).add(account);
					lastByItem.merge(item, Math.max(span.getFromMs(), monthStart(month)), Math::max);
				}
				if (!PeriodTotals.isSale(kind))
				{
					v[NOT_FLIPS] = row[IndexMath.COUNT] - row[IndexMath.UNKNOWN];
				}
			}
			add(item, kind, IndexMath.Acc.poolOf(key), account, v);
		}

		private void add(int item, TxKind kind, Pool pool, String account, long[] v)
		{
			sum(total, v);
			sum(byItem.computeIfAbsent(item, x -> new long[WIDTH]), v);
			if (kind != null)
			{
				sum(byKind.computeIfAbsent(kind, x -> new long[WIDTH]), v);
				sum(kindsByItem.computeIfAbsent(item, x -> new EnumMap<>(TxKind.class)).computeIfAbsent(kind, x -> new long[WIDTH]), v);
			}
			if (pool != null)
			{
				sum(byPool.computeIfAbsent(pool, x -> new long[WIDTH]), v);
				if (pool == Pool.MERCH && kind != TxKind.RECIPE)
				{
					sum(investments, v);
				}
			}
			sum(byAccount.computeIfAbsent(account, x -> new long[WIDTH]), v);
		}

		PeriodTotals build()
		{
			for (Map.Entry<Long, long[]> e : cut.rows.entrySet())
			{
				add(e.getKey(), cut.accountOf(e.getKey()), e.getValue());
			}
			return new PeriodTotals(span.getFromMs(), span.getToMs(), PeriodTotals.Row.of(total), rowsOf(byItem), rowsOf(byKind),
				rowsOf(byPool), rowsOf(byAccount), !cold.isEmpty(), kinds(), accountsByItem, lastByItem, PeriodTotals.Row.of(investments),
				firstMonth == Integer.MAX_VALUE ? 0 : Math.max(span.getFromMs(), monthStart(firstMonth)), across());
		}

		private Map<String, PeriodTotals.Counted> across()
		{
			Map<String, PeriodTotals.Counted> out = new TreeMap<>(sales);
			out.keySet().retainAll(state.index.across().keySet());
			return Collections.unmodifiableMap(out);
		}

		private Map<Integer, Map<TxKind, PeriodTotals.Row>> kinds()
		{
			Map<Integer, Map<TxKind, PeriodTotals.Row>> out = new TreeMap<>();
			kindsByItem.forEach((item, m) -> out.put(item, rowsOf(m)));
			return Collections.unmodifiableMap(out);
		}
	}

	/** The index's columns, and {@link PeriodTotals.Row#getNotFlips}. */
	static final int NOT_FLIPS = IndexMath.WIDTH, WIDTH = IndexMath.WIDTH + 1;

	/** Moving units to another account of the player's is no trade of the item. */
	private static boolean countsForItem(TxKind kind)
	{
		return kind != null && kind != TxKind.TRANSFER;
	}

	private static void sum(long[] into, long[] v)
	{
		for (int i = 0; i < v.length; i++)
		{
			into[i] += v[i];
		}
	}

	private static <K> Map<K, PeriodTotals.Row> rowsOf(Map<K, long[]> m)
	{
		Map<K, PeriodTotals.Row> out = m instanceof EnumMap ? new LinkedHashMap<>() : new TreeMap<>();
		for (Map.Entry<K, long[]> e : m.entrySet())
		{
			out.put(e.getKey(), PeriodTotals.Row.of(e.getValue()));
		}
		return Collections.unmodifiableMap(out);
	}

	private static long monthStart(int epochMonth)
	{
		return IndexMath.yearMonth(epochMonth).atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
	}
}
