package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import lombok.Value;

/**
 * Totals of a period from saved transactions only (never re-matched): whole months come from the per-month index,
 * partial months from the transactions themselves. Missing buys are counted for whole months only.
 */
@Value
public class PeriodTotals
{
	long from;
	long to;
	Row total;
	Map<Integer, Row> byItem;
	Map<TxKind, Row> byKind;
	Map<Pool, Row> byPool;
	Map<String, Row> byAccount;
	/** Whether some partial month was outside the hot window and had to be read from disk. */
	boolean loadedFromDisk;
	/** {@link #byItem} by what was done with the item. */
	Map<Integer, Map<TxKind, Row>> kindsByItem;
	/** The accounts that traded each item (moving it between them aside). */
	Map<Integer, Set<String>> accountsByItem;
	/** When each item last made or lost something: exact in the hot window and in cut months, else the start of the month. */
	Map<Integer, Long> lastByItem;
	/** The investments pool, without what recipes took from it. */
	Row investments;
	/** When the first month with a transaction began (or the period, when it began later); 0: there is none. */
	long firstMs;
	/** The sales counted here that other months count too, and where: added to those months ({@link #plus}), each is one still. */
	Map<String, Counted> across;

	/** Where a sale is counted. */
	@Value
	public static class Counted
	{
		int item;
		TxKind kind;
		Pool pool;
		String account;
	}

	@Value
	public static class Row
	{
		public static final Row NONE = of(new long[PeriodReports.WIDTH]);
		private static final Row COUNTED_BEFORE = new Row(0, 0, 0, 0, 0, 0, 0, 0, 0, 1);

		long count;
		long qty;
		long proceeds;
		long tax;
		long cost;
		long profit;
		long unknownCount;
		long missingQty;
		long missingProceeds;
		/**
		 * Transactions with a known profit that aren't a flip of their own: units moved to another account or written off, and
		 * further parts of one sale (an offer that takes hours is recorded in parts, each a transaction).
		 */
		long notFlips;

		static Row of(long[] v)
		{
			return new Row(v[IndexMath.COUNT], v[IndexMath.QTY], v[IndexMath.PROCEEDS], v[IndexMath.TAX], v[IndexMath.COST],
				v[IndexMath.PROFIT], v[IndexMath.UNKNOWN], v[IndexMath.MISSING_QTY], v[IndexMath.MISSING_PROCEEDS], v[PeriodReports.NOT_FLIPS]);
		}

		/** Sales whose profit is known, each once. */
		public long flips()
		{
			return count - unknownCount - notFlips;
		}

		public Row plus(Row o)
		{
			return new Row(count + o.count, qty + o.qty, proceeds + o.proceeds, tax + o.tax, cost + o.cost, profit + o.profit,
				unknownCount + o.unknownCount, missingQty + o.missingQty, missingProceeds + o.missingProceeds, notFlips + o.notFlips);
		}
	}

	/** Whether a transaction of this kind is a sale (or the like: alchemy, a player trade), not units moved or gone. */
	public static boolean isSale(TxKind kind)
	{
		return kind != null && kind != TxKind.TRANSFER && kind != TxKind.WRITEOFF;
	}

	/** The sell offer a transaction is a part of, or null. */
	public static String saleOf(TransactionRecord x)
	{
		for (Leg leg : x.getOutputs())
		{
			if (Refs.isFill(leg.getRef()))
			{
				return Refs.id(leg.getRef());
			}
		}
		return null;
	}

	/** The same totals without anything per item: a history of years has some thousand items in each month. */
	public PeriodTotals withoutItems()
	{
		return new PeriodTotals(from, to, total, Collections.emptyMap(), byKind, byPool, byAccount, loadedFromDisk,
			Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(), investments, firstMs, across);
	}

	/** Two reports added up: of different accounts, or of times that follow each other, cut at the start of a month. */
	public PeriodTotals plus(PeriodTotals o)
	{
		Row twice = Row.NONE;
		Map<Integer, Row> twiceByItem = new TreeMap<>();
		Map<TxKind, Row> twiceByKind = new TreeMap<>();
		Map<Pool, Row> twiceByPool = new TreeMap<>();
		Map<String, Row> twiceByAccount = new TreeMap<>();
		Map<Integer, Map<TxKind, Row>> twiceKinds = new TreeMap<>();
		Map<String, Counted> sales = new TreeMap<>(across);
		for (Map.Entry<String, Counted> e : o.across.entrySet())
		{
			if (sales.putIfAbsent(e.getKey(), e.getValue()) != null)
			{
				Counted c = e.getValue();
				Map<TxKind, Row> kind = Collections.singletonMap(c.kind, Row.COUNTED_BEFORE);
				twice = twice.plus(Row.COUNTED_BEFORE);
				twiceByItem.merge(c.item, Row.COUNTED_BEFORE, Row::plus);
				twiceByKind.merge(c.kind, Row.COUNTED_BEFORE, Row::plus);
				twiceByPool.merge(c.pool, Row.COUNTED_BEFORE, Row::plus);
				twiceByAccount.merge(c.account, Row.COUNTED_BEFORE, Row::plus);
				twiceKinds.merge(c.item, kind, PeriodTotals::add);
			}
		}
		Map<Integer, Map<TxKind, Row>> kinds = new TreeMap<>(kindsByItem);
		o.kindsByItem.forEach((item, m) -> kinds.merge(item, m, PeriodTotals::add));
		twiceKinds.forEach((item, m) -> kinds.merge(item, m, PeriodTotals::add));
		Map<Integer, Set<String>> accounts = new TreeMap<>(accountsByItem);
		o.accountsByItem.forEach((item, s) -> accounts.merge(item, s, (a, b) ->
		{
			Set<String> both = new TreeSet<>(a);
			both.addAll(b);
			return both;
		}));
		Map<Integer, Long> last = new TreeMap<>(lastByItem);
		o.lastByItem.forEach((item, at) -> last.merge(item, at, Math::max));
		return new PeriodTotals(Math.min(from, o.from), Math.max(to, o.to), total.plus(o.total).plus(twice),
			add(add(byItem, o.byItem), twiceByItem), add(add(byKind, o.byKind), twiceByKind), add(add(byPool, o.byPool), twiceByPool),
			add(add(byAccount, o.byAccount), twiceByAccount), loadedFromDisk || o.loadedFromDisk,
			Collections.unmodifiableMap(kinds), accounts, last, investments.plus(o.investments),
			firstMs == 0 ? o.firstMs : o.firstMs == 0 ? firstMs : Math.min(firstMs, o.firstMs), sales);
	}

	private static <K> Map<K, Row> add(Map<K, Row> a, Map<K, Row> b)
	{
		if (a.isEmpty() || b.isEmpty())
		{
			return a.isEmpty() ? b : a;
		}
		Map<K, Row> out = new TreeMap<>(a);
		b.forEach((k, r) -> out.merge(k, r, Row::plus));
		return Collections.unmodifiableMap(out);
	}
}
