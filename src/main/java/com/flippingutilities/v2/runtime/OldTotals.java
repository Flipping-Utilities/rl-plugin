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

	/** One result per span, in their order. Blocks: not for the EDT or the client thread. */
	List<PeriodTotals> of(LedgerEngine engine, List<TimeSpan> spans, Set<String> accounts)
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
		List<PeriodTotals> before = old(engine, snap, old, accounts);
		List<PeriodTotals> after = engine.totals(recent, accounts).join();
		List<PeriodTotals> out = new ArrayList<>(spans.size());
		for (int i = 0; i < spans.size(); i++)
		{
			out.add(before.get(i).plus(after.get(i)));
		}
		return out;
	}

	private List<PeriodTotals> old(LedgerEngine engine, LedgerSnapshot snap, List<TimeSpan> spans, Set<String> accounts)
	{
		Map<String, Long> versions = new TreeMap<>(snap.getOldVersions());
		versions.keySet().retainAll(accounts);
		Key key = new Key(spans, accounts, versions);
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
		List<PeriodTotals> read = engine.totals(spans, accounts).join();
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
