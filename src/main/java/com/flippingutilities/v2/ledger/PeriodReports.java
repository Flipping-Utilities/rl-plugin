package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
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
 * {@link LedgerEngine#totals}: totals of {@code [from, to)} from saved transactions only. Whole months come from the
 * index, partial months from the hot window or the transactions loaded for them.
 */
final class PeriodReports
{
	// Owned by the ledger thread, like the ledger.
	private final EngineState state;
	private final SnapshotPublisher publisher;

	PeriodReports(EngineState state, SnapshotPublisher publisher)
	{
		this.state = state;
		this.publisher = publisher;
	}

	// ================================================================== snapshot and reports
	PeriodTotals doTotals(long fromMs, long toMs, Set<String> accts) throws IOException
	{
		int fm = IndexMath.epochMonth(fromMs);
		int tm = IndexMath.epochMonth(toMs - 1);
		Map<Long, long[]> acc = new HashMap<>();
		// whole months from the index
		for (Map.Entry<Long, long[]> e : state.index.rows.entrySet())
		{
			int m = IndexMath.Acc.monthOf(e.getKey());
			if (m < fm || m > tm || (accts != null && !accts.contains(state.index.accountOf(e.getKey()))))
			{
				continue;
			}
			boolean partial = (m == fm && fromMs > monthStart(m)) || (m == tm && toMs < monthStart(m + 1));
			if (partial)
			{
				continue;
			}
			acc.put(e.getKey(), e.getValue().clone());
		}
		// partial months from the transactions
		boolean disk = false;
		Set<Integer> partialMonths = new TreeSet<>();
		if (fromMs > monthStart(fm))
		{
			partialMonths.add(fm);
		}
		if (toMs < monthStart(tm + 1))
		{
			partialMonths.add(tm);
		}
		IndexMath.Acc rows = new IndexMath.Acc();
		for (int m : partialMonths)
		{
			long a = Math.max(fromMs, monthStart(m));
			long b = Math.min(toMs, monthStart(m + 1));
			Collection<TransactionRecord> source;
			Map<String, Integer> partialItems = null;
			if (monthStart(m) >= state.hotStart)
			{
				source = state.hotTx.values();
			}
			else
			{
				disk = true;
				Map<String, TransactionRecord> loaded = new HashMap<>();
				Map<String, Integer> loadedItem = new HashMap<>();
				for (String acct : accts == null ? state.accounts : accts)
				{
					state.store.loadSettling(acct, IndexMath.yearMonth(m), IndexMath.yearMonth(IndexMath.epochMonth(state.now())), a, b, s -> {
						if (s.getRecord() instanceof TransactionRecord)
						{
							TransactionRecord x = (TransactionRecord) s.getRecord();
							loaded.put(x.getId(), x);
							loadedItem.put(x.getId(), publisher.itemOfRecord(x, s.getItems()));
						}
						else if (s.getRecord() instanceof VoidRecord)
						{
							loaded.remove(((VoidRecord) s.getRecord()).getTransactionId());
						}
					});
				}
				source = loaded.values();
				partialItems = loadedItem;
			}
			for (TransactionRecord x : source)
			{
				if (x.getClosedAt() >= a && x.getClosedAt() < b && (accts == null || accts.contains(x.getAccount())))
				{
					Integer item = partialItems == null ? null : partialItems.get(x.getId());
					long[] r = rows.rows.computeIfAbsent(rows.key(m, x.getAccount(), item != null ? item : publisher.itemOfRecord(x),
						x.getType(), x.getPool()),
						k -> new long[IndexMath.WIDTH]);
					r[IndexMath.COUNT]++;
					long q = 0;
					for (Leg l : x.getOutputs())
					{
						q += l.qty();
					}
					r[IndexMath.QTY] += q;
					r[IndexMath.PROCEEDS] += x.getProceeds() == null ? 0 : x.getProceeds();
					r[IndexMath.TAX] += x.getTax();
					if (x.getProfit() == null)
					{
						r[IndexMath.UNKNOWN]++;
					}
					else
					{
						r[IndexMath.COST] += x.getCost() == null ? 0 : x.getCost();
						r[IndexMath.PROFIT] += x.getProfit();
					}
				}
			}
		}
		long[] total = new long[IndexMath.WIDTH];
		Map<Integer, long[]> byItem = new TreeMap<>();
		Map<TxKind, long[]> byKind = new EnumMap<>(TxKind.class);
		Map<Pool, long[]> byPool = new EnumMap<>(Pool.class);
		Map<String, long[]> byAccount = new TreeMap<>();
		List<Object[]> all = new ArrayList<>();
		for (Map.Entry<Long, long[]> e : acc.entrySet())
		{
			all.add(new Object[]{e.getKey(), state.index.accountOf(e.getKey()), e.getValue()});
		}
		for (Map.Entry<Long, long[]> e : rows.rows.entrySet())
		{
			all.add(new Object[]{e.getKey(), rows.accountOf(e.getKey()), e.getValue()});
		}
		for (Object[] o : all)
		{
			long k = (Long) o[0];
			long[] v = (long[]) o[2];
			add(total, v);
			add(byItem.computeIfAbsent(IndexMath.Acc.itemOf(k), x -> new long[IndexMath.WIDTH]), v);
			TxKind kind = IndexMath.Acc.kindOf(k);
			if (kind != null)
			{
				add(byKind.computeIfAbsent(kind, x -> new long[IndexMath.WIDTH]), v);
			}
			Pool pool = IndexMath.Acc.poolOf(k);
			if (pool != null)
			{
				add(byPool.computeIfAbsent(pool, x -> new long[IndexMath.WIDTH]), v);
			}
			add(byAccount.computeIfAbsent((String) o[1], x -> new long[IndexMath.WIDTH]), v);
		}
		return new PeriodTotals(fromMs, toMs, PeriodTotals.Row.of(total), rowsOf(byItem), rowsOf(byKind), rowsOf(byPool),
			rowsOf(byAccount), disk);
	}

	private static void add(long[] into, long[] v)
	{
		for (int i = 0; i < into.length; i++)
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
