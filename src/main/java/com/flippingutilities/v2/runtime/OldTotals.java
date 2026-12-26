package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.ledger.TimeSpan;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import lombok.Value;

/**
 * Totals of time spans, with what they need of the journal's old months kept while it holds. The sidebar asks again after
 * every trade and price tick; a span that cuts a month before the ledger's hot window ("this year" by the player's clock, a
 * range far back) would read that month from disk each time, on the thread that records trades.
 */
final class OldTotals
{
	/** The spans of a few views: one account, all of them, the period before. */
	private static final int KEPT = 6;

	@Value
	private static class Key
	{
		List<TimeSpan> spans;
		/** The first so many spans have their items: a chart of one bar can ask for the very span of its period. */
		int withItems;
		Set<String> accounts;
		/** {@link LedgerSnapshot#getOldVersions} of the accounts: another one when an old month changed. */
		Map<String, Long> versions;
	}

	private final Map<Key, List<PeriodTotals>> kept = new LinkedHashMap<Key, List<PeriodTotals>>(16, 0.75f, true)
	{
		@Override
		protected boolean removeEldestEntry(Map.Entry<Key, List<PeriodTotals>> e)
		{
			return size() > KEPT;
		}
	};

	/** The accounts by their "hide history before" cut-off (0: none): each is counted from its own. */
	static Map<Long, Set<String>> byCutOff(LedgerSidebarSource.Host host, Set<String> accounts)
	{
		Map<Long, Set<String>> out = new TreeMap<>();
		for (String a : accounts)
		{
			Long cutOff = host.hiddenBefore(a);
			out.computeIfAbsent(cutOff == null ? 0 : cutOff, k -> new TreeSet<>()).add(a);
		}
		return out;
	}

	/**
	 * {@link #of}, every account from its own cut-off on, added up.
	 *
	 * @param withItems how many spans, from the first, are asked for their items too; the others may come without
	 */
	List<PeriodTotals> since(LedgerEngine engine, List<TimeSpan> spans, int withItems, Map<Long, Set<String>> byCutOff)
	{
		List<PeriodTotals> out = null;
		for (Map.Entry<Long, Set<String>> e : byCutOff.entrySet())
		{
			List<TimeSpan> own = new ArrayList<>(spans.size());
			for (TimeSpan s : spans)
			{
				long from = Math.max(s.getFromMs(), e.getKey());
				own.add(new TimeSpan(from, Math.max(from, s.getToMs())));
			}
			List<PeriodTotals> part = of(engine, own, withItems, e.getValue());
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

	/** One result per span, in their order. Blocks: not for the EDT or the client thread. */
	List<PeriodTotals> of(LedgerEngine engine, List<TimeSpan> spans, int withItems, Set<String> accounts)
	{
		LedgerSnapshot snap = engine.snapshot();
		long hot = snap.getHotStart();
		if (spans.stream().noneMatch(s -> s.getFromMs() < hot && s.getFromMs() > 0))
		{
			return engine.totals(spans, accounts).join();
		}
		List<TimeSpan> old = new ArrayList<>(spans.size());
		List<TimeSpan> recent = new ArrayList<>(spans.size());
		for (TimeSpan s : spans)
		{
			long cut = Math.max(s.getFromMs(), Math.min(s.getToMs(), hot));
			old.add(new TimeSpan(s.getFromMs(), cut));
			recent.add(new TimeSpan(cut, s.getToMs()));
		}
		List<PeriodTotals> before = old(engine, snap, old, withItems, accounts);
		List<PeriodTotals> after = engine.totals(recent, accounts).join();
		List<PeriodTotals> out = new ArrayList<>(spans.size());
		for (int i = 0; i < spans.size(); i++)
		{
			out.add(before.get(i).plus(after.get(i)));
		}
		return out;
	}

	private List<PeriodTotals> old(LedgerEngine engine, LedgerSnapshot snap, List<TimeSpan> spans, int withItems, Set<String> accounts)
	{
		Map<String, Long> versions = new TreeMap<>(snap.getOldVersions());
		versions.keySet().retainAll(accounts);
		Key key = new Key(spans, withItems, accounts, versions);
		synchronized (kept)
		{
			List<PeriodTotals> known = kept.get(key);
			if (known != null)
			{
				return known;
			}
		}
		// an account being settled is left out of the totals: that answer holds for no version
		boolean whole = accounts.stream().noneMatch(engine::isSettling);
		List<PeriodTotals> read = new ArrayList<>(engine.totals(spans, accounts).join());
		// the bars of a chart are many, and need no items
		read.subList(withItems, read.size()).replaceAll(PeriodTotals::withoutItems);
		if (whole && accounts.stream().noneMatch(engine::isSettling))
		{
			synchronized (kept)
			{
				kept.put(key, read);
			}
		}
		return read;
	}
}
