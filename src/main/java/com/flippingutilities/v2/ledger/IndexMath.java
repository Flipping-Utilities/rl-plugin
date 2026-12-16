package com.flippingutilities.v2.ledger;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Per-month per-item totals ({@code index.json}) from stored transaction totals only: periods never re-match.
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

	/** Mutable accumulator of rows keyed by month|account|item|kind|pool. */
	static final class Acc
	{
		// count, qty, proceeds, tax, cost, profit, unknownCount, missingQty, missingProceeds
		final Map<String, long[]> rows = new LinkedHashMap<>();

		Acc()
		{
		}

		Acc(Collection<DerivedState.MonthItemTotals> base)
		{
			for (DerivedState.MonthItemTotals r : base)
			{
				rows.put(key(r.getMonth(), r.getAccount(), r.getItemId(), r.getKind(), r.getPool()), new long[]{
					r.getCount(), r.getQty(), r.getProceeds(), r.getTax(), r.getCost(), r.getProfit(), r.getUnknownCount(),
					r.getMissingQty(), r.getMissingProceeds()});
			}
		}

		static String key(String month, String account, int item, String kind, String pool)
		{
			return month + "|" + account + "|" + item + "|" + (kind == null ? "" : kind) + "|" + (pool == null ? "" : pool);
		}

		void add(Tx t, int sign)
		{
			long[] r = rows.computeIfAbsent(key(month(t.closedAt), t.account, itemOf(t), t.kind.wire(), t.pool.wire()),
				k -> new long[9]);
			r[0] += sign;
			r[1] += sign * t.outQty();
			r[2] += sign * (t.proceeds == null ? 0 : t.proceeds);
			r[3] += sign * t.tax;
			if (t.profit == null)
			{
				r[6] += sign;
			}
			else
			{
				r[4] += sign * (t.cost == null ? 0 : t.cost);
				r[5] += sign * t.profit;
			}
		}

		void missing(Src s, long qty, long proceeds, int sign)
		{
			long[] r = rows.computeIfAbsent(key(month(s.orderTime), s.account, s.item, null, null), k -> new long[9]);
			r[7] += sign * qty;
			r[8] += sign * proceeds;
		}

		/** Drops the rows of the given items of the given accounts (before recomputing them). */
		void dropItems(Set<String> accounts, Set<Integer> items)
		{
			rows.entrySet().removeIf(e -> {
				String[] p = e.getKey().split("\\|", -1);
				return accounts.contains(p[1]) && items.contains(Integer.parseInt(p[2]));
			});
		}

		List<DerivedState.MonthItemTotals> build()
		{
			List<DerivedState.MonthItemTotals> out = new ArrayList<>(rows.size());
			for (Map.Entry<String, long[]> e : rows.entrySet())
			{
				long[] v = e.getValue();
				boolean empty = true;
				for (long x : v)
				{
					if (x != 0)
					{
						empty = false;
						break;
					}
				}
				if (empty)
				{
					continue;
				}
				String[] p = e.getKey().split("\\|", -1);
				out.add(DerivedState.MonthItemTotals.builder().month(p[0]).account(p[1]).itemId(Integer.parseInt(p[2]))
					.kind(p[3].isEmpty() ? null : p[3]).pool(p[4].isEmpty() ? null : p[4]).count((int) v[0]).qty(v[1])
					.proceeds(v[2]).tax(v[3]).cost(v[4]).profit(v[5]).unknownCount((int) v[6]).missingQty(v[7])
					.missingProceeds(v[8]).build());
			}
			return out;
		}
	}

	/** Adds a whole ledger's rows for the given items (null = all): active transactions and missing buys. */
	static void addLedger(Acc acc, Ledger l, Set<Integer> items, Set<String> accounts)
	{
		for (Tx t : l.activeTxs())
		{
			if ((items == null || items.contains(itemOf(t))) && (accounts == null || accounts.contains(t.account)))
			{
				acc.add(t, +1);
			}
		}
		for (Src s : l.sources())
		{
			if (s.inflow || !s.usable || s.engineMade() || (items != null && !items.contains(s.item))
				|| (accounts != null && !accounts.contains(s.account)))
			{
				continue;
			}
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
				acc.missing(s, q, v, +1);
			}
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
		java.util.Set<Src> fresh = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		fresh.addAll(l.lastNewOutflows());
		for (Src s : fresh)
		{
			if (!s.usable)
			{
				continue;
			}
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
				acc.missing(s, q, v, +1);
			}
		}
		for (Tx t : l.lastRemoved())
		{
			for (Tx.L o : t.out)
			{
				if (!fresh.contains(o.src) && !o.src.engineMade())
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
				if (!fresh.contains(o.src) && !o.src.engineMade())
				{
					Long x = o.src.value(o.from, o.to);
					acc.missing(o.src, o.qty(), x == null ? 0 : x, -1);
				}
			}
		}
	}
}
