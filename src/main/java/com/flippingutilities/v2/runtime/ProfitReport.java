package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.ledger.TimeSpan;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.HoldingsSnapshot;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitRow;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.IntFunction;

/** The Profit tab's figures for one period, from the ledger's totals. Runs on the sidebar's read threads. */
final class ProfitReport
{
	private final V2Runtime runtime;
	private final OldTotals oldTotals;
	private final ZoneId zone;
	private final AccountScope scope;
	private final Set<String> accounts;
	/** The accounts by their "hide history before" cut-off (0: none): each is counted from its own. */
	private final Map<Long, Set<String>> byCutOff = new TreeMap<>();

	ProfitReport(V2Runtime runtime, OldTotals oldTotals, LedgerSidebarSource.Host host, AccountScope scope, Set<String> accounts)
	{
		this.runtime = runtime;
		this.oldTotals = oldTotals;
		this.zone = host.zone();
		this.scope = scope;
		this.accounts = accounts;
		for (String a : accounts)
		{
			Long cutOff = host.hiddenBefore(a);
			byCutOff.computeIfAbsent(cutOff == null ? 0 : cutOff, k -> new TreeSet<>()).add(a);
		}
	}

	ProfitSnapshot of(Period period, long nowMs, long sessionStartMs, LiveSnapshot live, HoldingsSnapshot holdings,
		Map<String, String> accountNames, IntFunction<String> names)
	{
		long firstCutOff = byCutOff.keySet().iterator().next();
		Period.Range range = whole(period, period.resolve(nowMs, zone, sessionStartMs, firstCutOff == 0 ? null : firstCutOff));
		List<TimeSpan> spans = new ArrayList<>();
		spans.add(new TimeSpan(range.getFromMs(), range.getToMs()));
		ProfitBars bars;
		List<PeriodTotals> totals;
		if (range.getFromMs() <= 0)
		{
			// "All": the chart begins with the first sale, which the totals know
			totals = totals(spans);
			long first = totals.get(0).getFirstMs();
			bars = first == 0 ? ProfitBars.NONE : ProfitBars.of(period, new Period.Range(first, range.getToMs()), nowMs, zone, hotStart());
			totals = new ArrayList<>(totals);
			totals.addAll(totals(bars.spans()));
		}
		else
		{
			// the range and its bars in one call: the old months they cut are read once
			bars = ProfitBars.of(period, range, nowMs, zone, hotStart());
			spans.addAll(bars.spans());
			totals = totals(spans);
		}
		PeriodTotals t = totals.get(0);
		PeriodTotals.Row all = t.getTotal();
		boolean sold = all.getCount() > 0;
		List<ProfitRow> items = new ArrayList<>();
		List<ProfitRow> recipes = new ArrayList<>();
		t.getKindsByItem().forEach((item, kinds) ->
		{
			Set<String> by = scope.isAll() && accounts.size() > 1 ? t.getAccountsByItem().getOrDefault(item, Collections.emptySet())
				: Collections.emptySet();
			String account = by.size() == 1 ? accountNames.get(by.iterator().next()) : null;
			long lastAt = t.getLastByItem().getOrDefault(item, 0L);
			for (boolean recipe : new boolean[]{false, true})
			{
				ProfitRow row = row(item, names, kinds, recipe, account, lastAt);
				if (row != null)
				{
					(recipe ? recipes : items).add(row);
				}
			}
		});
		Long gpPerHour = period.getKind() == Period.Kind.SESSION && live.getAccountId() != null && scope.covers(live.getAccountId())
			? live.getSession().gpPerHour() : null;
		Long hidden = null;
		for (long cutOff : byCutOff.keySet())
		{
			hidden = cutOff == 0 ? hidden : Long.valueOf(cutOff);
		}
		long missing = 0;
		LedgerSnapshot snap = runtime.snapshot();
		for (String a : accounts)
		{
			long[] u = snap.getUnresolved().get(a);
			missing += u == null ? 0 : u[0];
		}
		boolean history = sold || missing > 0 || !holdings.getRows().isEmpty()
			|| runtime.engine().totals(0, Long.MAX_VALUE, accounts).join().getTotal().getCount() > 0;
		return ProfitSnapshot.builder().period(period).profit(all.getProfit()).flips((int) all.flips()).roi(roi(t.getByKind()))
			.gpPerHour(gpPerHour).tax(all.getTax()).notCounted(notCounted(range, (int) all.getUnknownCount()))
			.bars(sold ? bars.with(totals.subList(1, totals.size())) : Collections.emptyList()).items(items).recipes(recipes)
			.showHolding(holdings.atCost() > 0).holdingAtCost(holdings.atCost()).holdingIfSold(holdings.ifSoldNow())
			.hiddenBeforeMs(hidden).hiddenDiffers(byCutOff.size() > 1).hasHistory(history).build();
	}

	/**
	 * A period that slides with the clock and starts before the ledger's hot window ("last 90 days") starts at the hour: its
	 * first month is on disk, and a start that moves every millisecond would have it read again at each refresh.
	 */
	private Period.Range whole(Period period, Period.Range r)
	{
		boolean slides = period.getKind() == Period.Kind.LAST_HOURS || period.getKind() == Period.Kind.LAST_7D
			|| period.getKind() == Period.Kind.LAST_30D;
		return !slides || r.getFromMs() >= hotStart() || byCutOff.containsKey(r.getFromMs()) ? r
			: new Period.Range(r.getFromMs() - Math.floorMod(r.getFromMs(), 3_600_000L), r.getToMs());
	}

	private long hotStart()
	{
		return runtime.snapshot().getHotStart();
	}

	/** Every account from its own cut-off on, added up. */
	private List<PeriodTotals> totals(List<TimeSpan> spans)
	{
		LedgerEngine engine = runtime.engine();
		List<PeriodTotals> out = null;
		for (Map.Entry<Long, Set<String>> e : byCutOff.entrySet())
		{
			List<TimeSpan> own = new ArrayList<>(spans.size());
			for (TimeSpan s : spans)
			{
				long from = Math.max(s.getFromMs(), e.getKey());
				own.add(new TimeSpan(from, Math.max(from, s.getToMs())));
			}
			List<PeriodTotals> part = oldTotals.of(engine, own, e.getValue());
			if (out == null)
			{
				out = part;
				continue;
			}
			List<PeriodTotals> sum = new ArrayList<>(spans.size());
			for (int i = 0; i < spans.size(); i++)
			{
				sum.add(out.get(i).plus(part.get(i)));
			}
			out = sum;
		}
		return out;
	}

	/** Sales without a buy have no transaction: the totals don't have them. */
	private int notCounted(Period.Range range, int unknown)
	{
		int n = unknown;
		for (Map.Entry<Long, Set<String>> e : byCutOff.entrySet())
		{
			for (String a : e.getValue())
			{
				int missing = runtime.engine().salesMissingBuys(a, Math.max(e.getKey(), range.getFromMs()), range.getToMs()).join();
				if (missing < 0)
				{
					return ProfitSnapshot.SOME;
				}
				n += missing;
			}
		}
		return n;
	}

	/** What an item made without recipes, or as the product of one; null when that is nothing. */
	private static ProfitRow row(int item, IntFunction<String> names, Map<TxKind, PeriodTotals.Row> kinds, boolean recipe, String account,
		long lastAt)
	{
		Map<TxKind, PeriodTotals.Row> own = new TreeMap<>(kinds);
		// moving units between accounts makes nothing
		own.keySet().removeIf(k -> k == TxKind.TRANSFER || (k == TxKind.RECIPE) != recipe);
		PeriodTotals.Row all = PeriodTotals.Row.NONE;
		long sold = 0;
		for (Map.Entry<TxKind, PeriodTotals.Row> e : own.entrySet())
		{
			all = all.plus(e.getValue());
			sold += PeriodTotals.isSale(e.getKey()) ? e.getValue().getQty() : 0;
		}
		if (all.getCount() == 0 || all.flips() == 0 && all.getUnknownCount() == 0 && all.getProfit() == 0)
		{
			return null;
		}
		return ProfitRow.builder().key((recipe ? "r" : "i") + item).itemId(item).name(names.apply(item)).profit(all.getProfit())
			.flips((int) all.flips()).unknown((int) all.getUnknownCount()).qty(sold).recipe(recipe).roi(roi(own)).tax(all.getTax())
			.lastAt(lastAt).accountName(account).build();
	}

	/**
	 * Profit over cost, of what had a cost: not units moved to another account (their cost goes with them), nor items the
	 * player made and sold. Units written off count at what was lost with them.
	 */
	private static Double roi(Map<TxKind, PeriodTotals.Row> kinds)
	{
		long profit = 0;
		long cost = 0;
		for (Map.Entry<TxKind, PeriodTotals.Row> e : kinds.entrySet())
		{
			PeriodTotals.Row r = e.getValue();
			if (e.getKey() != TxKind.TRANSFER && e.getKey() != TxKind.PRODUCED)
			{
				profit += r.getProfit();
				cost += e.getKey() == TxKind.WRITEOFF ? Math.max(0, -r.getProfit()) : r.getCost();
			}
		}
		return cost > 0 ? (double) profit / cost : null;
	}
}
