package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Per-month per-item totals ({@code totals.json.gz}) from stored transaction totals only: periods never re-match.
 * A transaction counts in the UTC month of its recognition time ({@code a}), under its root item for recipes, else the
 * item it sold (or wrote off). Missing buys count in the month of the sale, on a row with {@code kind == null}.
 */
final class IndexMath
{
	private IndexMath()
	{
	}

	static String month(long epochMs)
	{
		return YearMonth.from(Instant.ofEpochMilli(epochMs).atOffset(ZoneOffset.UTC)).toString();
	}

	static int epochMonth(long epochMs)
	{
		YearMonth m = YearMonth.from(Instant.ofEpochMilli(epochMs).atOffset(ZoneOffset.UTC));
		return m.getYear() * 12 + m.getMonthValue() - 1;
	}

	static YearMonth yearMonth(int epochMonth)
	{
		return YearMonth.of(epochMonth / 12, epochMonth % 12 + 1);
	}

	static int itemOf(Tx t)
	{
		if (t.tree != null)
		{
			return t.tree.getItemId();
		}
		if (!t.out.isEmpty())
		{
			return t.out.get(0).src.item;
		}
		return t.in.isEmpty() ? 0 : t.in.get(0).src.item;
	}

	// value columns
	static final int COUNT = 0, QTY = 1, PROCEEDS = 2, TAX = 3, COST = 4, PROFIT = 5, UNKNOWN = 6, MISSING_QTY = 7,
		MISSING_PROCEEDS = 8, PARTS = 9, WIDTH = 10;

	/**
	 * Mutable accumulator of rows. Keys are packed longs (month 20 bits | account index 12 | item 24 | kind 4 | pool 4)
	 * so a long history costs ~100 bytes per row.
	 */
	static final class Acc
	{
		final Map<Long, long[]> rows = new HashMap<>();
		private final List<String> accounts = new ArrayList<>();
		private final Map<String, Integer> accountIndex = new HashMap<>();
		/** Sales with a known profit in more than one month: the row that counts it, for each month. */
		private final Map<String, List<Long>> across = new HashMap<>();

		Acc()
		{
		}

		Acc(Collection<DerivedState.MonthItemTotals> base)
		{
			addRows(base);
		}

		void addRows(Collection<DerivedState.MonthItemTotals> base)
		{
			for (DerivedState.MonthItemTotals r : base)
			{
				YearMonth m = YearMonth.parse(r.getMonth());
				long k = key(m.getYear() * 12 + m.getMonthValue() - 1, r.getAccount(), r.getItemId(),
					r.getKind() == null ? null : TxKind.fromWire(r.getKind()), r.getPool() == null ? null : Pool.fromWire(r.getPool()));
				long[] v = rows.computeIfAbsent(k, x -> new long[WIDTH]);
				v[COUNT] += r.getCount();
				v[QTY] += r.getQty();
				v[PROCEEDS] += r.getProceeds();
				v[TAX] += r.getTax();
				v[COST] += r.getCost();
				v[PROFIT] += r.getProfit();
				v[UNKNOWN] += r.getUnknownCount();
				v[MISSING_QTY] += r.getMissingQty();
				v[MISSING_PROCEEDS] += r.getMissingProceeds();
				v[PARTS] += r.getParts();
				for (String sale : r.getAcross())
				{
					across.computeIfAbsent(sale, x -> new ArrayList<>()).add(k);
				}
			}
		}

		private int account(String a)
		{
			Integer i = accountIndex.get(a);
			if (i == null)
			{
				i = accounts.size();
				if (i >= 4096)
				{
					throw new IllegalStateException("too many accounts for the index");
				}
				accounts.add(a);
				accountIndex.put(a, i);
			}
			return i;
		}

		long key(int month, String account, int item, TxKind kind, Pool pool)
		{
			return ((long) month << 44) | ((long) account(account) << 32) | ((long) (item & 0xFFFFFF) << 8)
				| ((kind == null ? 0 : kind.ordinal() + 1) << 4) | (pool == null ? 0 : pool.ordinal() + 1);
		}

		static int monthOf(long key)
		{
			return (int) (key >>> 44);
		}

		String accountOf(long key)
		{
			return accounts.get((int) ((key >>> 32) & 0xFFF));
		}

		static int itemOf(long key)
		{
			return (int) ((key >>> 8) & 0xFFFFFF);
		}

		static TxKind kindOf(long key)
		{
			int k = (int) ((key >>> 4) & 0xF);
			return k == 0 ? null : TxKind.values()[k - 1];
		}

		static Pool poolOf(long key)
		{
			int p = (int) (key & 0xF);
			return p == 0 ? null : Pool.values()[p - 1];
		}

		void add(Tx t, int sign)
		{
			long[] r = rows.computeIfAbsent(key(epochMonth(t.closedAt), t.account, IndexMath.itemOf(t), t.kind, t.pool),
				k -> new long[WIDTH]);
			r[COUNT] += sign;
			r[QTY] += sign * t.outQty();
			r[PROCEEDS] += sign * (t.proceeds == null ? 0 : t.proceeds);
			r[TAX] += sign * t.tax;
			if (t.profit == null)
			{
				r[UNKNOWN] += sign;
			}
			else
			{
				r[COST] += sign * (t.cost == null ? 0 : t.cost);
				r[PROFIT] += sign * t.profit;
			}
		}

		/** A transaction known only as a record (numbers-only legacy result): counted under {@code item}. */
		void add(TransactionRecord x, int item, int sign)
		{
			long[] r = rows.computeIfAbsent(key(epochMonth(x.getClosedAt()), x.getAccount(), item, x.getType(),
				x.getPool() == null ? Pool.FLIP : x.getPool()), k -> new long[WIDTH]);
			r[COUNT] += sign;
			long q = 0;
			for (com.flippingutilities.v2.model.Leg l : x.getOutputs())
			{
				q += l.qty();
			}
			r[QTY] += sign * q;
			r[PROCEEDS] += sign * (x.getProceeds() == null ? 0 : x.getProceeds());
			r[TAX] += sign * x.getTax();
			if (x.getProfit() == null)
			{
				r[UNKNOWN] += sign;
			}
			else
			{
				r[COST] += sign * (x.getCost() == null ? 0 : x.getCost());
				r[PROFIT] += sign * x.getProfit();
			}
		}

		/** The sales with a known profit in more than one month, and the row that counts each in every one of them. */
		Map<String, List<Long>> across()
		{
			return across;
		}

		private long key(TransactionRecord x, int item)
		{
			return key(epochMonth(x.getClosedAt()), x.getAccount(), item, x.getType(), x.getPool());
		}

		/**
		 * The results with a known profit of one sale, first to last: an order that sells for hours has one for each part it was
		 * recorded in. A month counts the sale once, in the row of the first ({@link #PARTS} are the others).
		 */
		void addParts(String sale, List<Tx> parts)
		{
			List<Long> months = new ArrayList<>(1);
			for (Tx t : parts)
			{
				long k = key(epochMonth(t.closedAt), t.account, IndexMath.itemOf(t), t.kind, t.pool);
				if (months.isEmpty() || monthOf(months.get(months.size() - 1)) != monthOf(k))
				{
					months.add(k);
				}
				else
				{
					rows.computeIfAbsent(k, x -> new long[WIDTH])[PARTS]++;
				}
			}
			if (months.size() > 1)
			{
				across.put(sale, months);
			}
		}

		/** One more result of a sale (with a known profit) that has these already. */
		void addPart(String sale, Tx t, List<TransactionRecord> known)
		{
			if (known.isEmpty())
			{
				return;
			}
			int item = IndexMath.itemOf(t);
			long k = key(epochMonth(t.closedAt), t.account, item, t.kind, t.pool);
			for (TransactionRecord x : known)
			{
				if (epochMonth(x.getClosedAt()) == monthOf(k))
				{
					rows.computeIfAbsent(k, y -> new long[WIDTH])[PARTS]++;
					return;
				}
			}
			List<Long> months = across.computeIfAbsent(sale, y -> new ArrayList<>());
			for (TransactionRecord x : known)
			{
				if (months.stream().noneMatch(m -> monthOf(m) == epochMonth(x.getClosedAt())))
				{
					months.add(key(x, item));
				}
			}
			months.add(k);
		}

		/** A row's part of its account's version ({@link LedgerSnapshot#getOldVersions}): 0 when it holds nothing. */
		static long version(long key, long[] row)
		{
			long h = key;
			long any = 0;
			for (long v : row)
			{
				h = (h ^ v) * 0x9E3779B97F4A7C15L;
				h ^= h >>> 32;
				any |= v;
			}
			return any == 0 ? 0 : h;
		}

		/** The account's {@link LedgerSnapshot#getOldVersions} as of now. */
		long version(String account, int beforeMonth)
		{
			long out = 0;
			for (Map.Entry<Long, long[]> e : rows.entrySet())
			{
				if (monthOf(e.getKey()) < beforeMonth && account.equals(accountOf(e.getKey())))
				{
					out += version(e.getKey(), e.getValue());
				}
			}
			return out + acrossVersions(beforeMonth).getOrDefault(account, 0L);
		}

		/**
		 * By account, what the sales that go on after a month add to its version: a total kept from before the sale did
		 * would count it again.
		 */
		Map<String, Long> acrossVersions(int beforeMonth)
		{
			Map<String, Long> out = new HashMap<>();
			across.forEach((sale, months) ->
			{
				for (long k : months)
				{
					if (monthOf(k) < beforeMonth)
					{
						out.merge(accountOf(k), (sale.hashCode() * 0x9E3779B97F4A7C15L) ^ k, Long::sum);
					}
				}
			});
			return out;
		}

		void missing(Src s, long qty, long proceeds, int sign)
		{
			long[] r = rows.computeIfAbsent(key(epochMonth(s.orderTime), s.account, s.item, null, null), k -> new long[WIDTH]);
			r[MISSING_QTY] += sign * qty;
			r[MISSING_PROCEEDS] += sign * proceeds;
		}

		/** Drops the rows of the given items of the given accounts (before recomputing them). */
		void dropItems(Set<String> accts, Set<Integer> items)
		{
			rows.keySet().removeIf(k -> items.contains(itemOf(k)) && accts.contains(accountOf(k)));
			across.values().removeIf(m -> items.contains(itemOf(m.get(0))) && accts.contains(accountOf(m.get(0))));
		}

		void dropAccounts(Set<String> accts)
		{
			rows.keySet().removeIf(k -> accts.contains(accountOf(k)));
			across.values().removeIf(m -> accts.contains(accountOf(m.get(0))));
		}

		/** Rows of one account (all when null), empty rows skipped, sorted by key. */
		List<DerivedState.MonthItemTotals> build(String account)
		{
			List<Long> keys = new ArrayList<>(rows.keySet());
			Collections.sort(keys);
			Map<Long, List<String>> sales = new HashMap<>();
			new java.util.TreeMap<>(across).forEach((sale, months) -> months.forEach(k ->
				sales.computeIfAbsent(k, x -> new ArrayList<>()).add(sale)));
			List<DerivedState.MonthItemTotals> out = new ArrayList<>(keys.size());
			for (Long k : keys)
			{
				long[] v = rows.get(k);
				if (isEmpty(v) || (account != null && !account.equals(accountOf(k))))
				{
					continue;
				}
				TxKind kind = kindOf(k);
				Pool pool = poolOf(k);
				out.add(DerivedState.MonthItemTotals.builder().month(yearMonth(monthOf(k)).toString()).account(accountOf(k))
					.itemId(itemOf(k)).kind(kind == null ? null : kind.wire()).pool(pool == null ? null : pool.wire())
					.count((int) v[COUNT]).qty(v[QTY]).proceeds(v[PROCEEDS]).tax(v[TAX]).cost(v[COST]).profit(v[PROFIT])
					.unknownCount((int) v[UNKNOWN]).missingQty(v[MISSING_QTY]).missingProceeds(v[MISSING_PROCEEDS])
					.parts((int) v[PARTS]).across(sales.getOrDefault(k, Collections.emptyList())).build());
			}
			return out;
		}

		static boolean isEmpty(long[] v)
		{
			for (long x : v)
			{
				if (x != 0)
				{
					return false;
				}
			}
			return true;
		}
	}

	/** Adds a whole ledger's rows for the given items/accounts (null = all): active transactions and missing buys. */
	static void addLedger(Acc acc, Ledger l, Set<Integer> items, Set<String> accounts)
	{
		Map<String, List<Tx>> inParts = new HashMap<>();
		for (Tx t : l.activeTxs())
		{
			if ((items == null || items.contains(itemOf(t))) && (accounts == null || accounts.contains(t.account)))
			{
				acc.add(t, +1);
				if (furtherPart(t))
				{
					inParts.put(saleOf(t), new ArrayList<>());
				}
			}
		}
		if (!inParts.isEmpty())
		{
			for (Tx t : l.activeTxs())
			{
				String sale = saleOf(t);
				List<Tx> parts = sale == null ? null : inParts.get(sale);
				if (parts != null)
				{
					parts.add(t);
				}
			}
			inParts.forEach((sale, parts) ->
			{
				parts.sort(java.util.Comparator.comparingLong((Tx t) -> t.closedAt).thenComparing(t -> t.out.get(0).src.key.seq)
					.thenComparing(t -> t.out.get(0).from));
				acc.addParts(sale, parts);
			});
		}
		for (Src s : l.sources())
		{
			if (s.inflow || !s.usable || s.engineMade() || (items != null && !items.contains(s.item))
				|| (accounts != null && !accounts.contains(s.account)))
			{
				continue;
			}
			addUncovered(acc, s, +1);
		}
	}

	/** The sell order a transaction with a known profit is a part of, or null ({@link PeriodTotals#saleOf}). */
	static String saleOf(Tx t)
	{
		if (t.profit == null || !PeriodTotals.isSale(t.kind))
		{
			return null;
		}
		for (Tx.L o : t.out)
		{
			if (o.src.fill)
			{
				return o.src.id;
			}
		}
		return null;
	}

	/** Whether the sale of a transaction has an earlier part, which may be another transaction. */
	static boolean furtherPart(Tx t)
	{
		return saleOf(t) != null && (t.out.get(0).src.key.seq > 0 || t.out.get(0).from > 0);
	}

	private static void addUncovered(Acc acc, Src s, int sign)
	{
		long q = 0;
		long v = 0;
		for (Seg g : s.segs)
		{
			if (g.owner == null)
			{
				q += g.qty();
				Long x = s.value(g.from, g.to);
				v += x == null ? 0 : x;
			}
		}
		if (q > 0)
		{
			acc.missing(s, q, v, sign);
		}
	}

	/** Applies the last command of a ledger (in-order path) to the rows. */
	static void addLastCommand(Acc acc, Ledger l)
	{
		for (Tx t : l.lastAdded())
		{
			acc.add(t, +1);
		}
		for (Tx t : l.lastRemoved())
		{
			acc.add(t, -1);
		}
		for (Tx t : l.lastLegacy())
		{
			acc.add(t, +1);
			for (Tx.L o : t.out)
			{
				if (o.src.usable && !o.src.engineMade())
				{
					Long x = o.src.value(o.from, o.to);
					acc.missing(o.src, o.qty(), x == null ? 0 : x, -1);
				}
			}
		}
		Set<Src> fresh = Collections.newSetFromMap(new IdentityHashMap<>());
		fresh.addAll(l.lastNewOutflows());
		for (Src s : fresh)
		{
			if (s.usable && !s.engineMade())
			{
				addUncovered(acc, s, +1);
			}
		}
		for (Tx t : l.lastRemoved())
		{
			for (Tx.L o : t.out)
			{
				if (!fresh.contains(o.src) && !o.src.engineMade() && o.src.usable)
				{
					Long x = o.src.value(o.from, o.to);
					acc.missing(o.src, o.qty(), x == null ? 0 : x, +1);
				}
			}
		}
		for (Tx t : l.lastAdded())
		{
			for (Tx.L o : t.out)
			{
				if (!fresh.contains(o.src) && !o.src.engineMade() && o.src.usable)
				{
					Long x = o.src.value(o.from, o.to);
					acc.missing(o.src, o.qty(), x == null ? 0 : x, -1);
				}
			}
		}
	}
}
