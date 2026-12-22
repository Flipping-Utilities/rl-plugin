package com.flippingutilities.v2.ledger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import lombok.Value;

/** Epoch milliseconds {@code [fromMs, toMs)}. */
@Value
public class TimeSpan
{
	long fromMs;
	long toMs;

	public boolean contains(long ms)
	{
		return ms >= fromMs && ms < toMs;
	}

	/** The same times as few, disjoint spans in order: a chart's days in a row become one span. */
	static List<TimeSpan> union(Collection<TimeSpan> spans)
	{
		List<TimeSpan> sorted = new ArrayList<>(spans);
		sorted.sort(Comparator.comparingLong(TimeSpan::getFromMs));
		List<TimeSpan> out = new ArrayList<>();
		for (TimeSpan s : sorted)
		{
			TimeSpan last = out.isEmpty() ? null : out.get(out.size() - 1);
			if (last != null && s.fromMs <= last.toMs)
			{
				out.set(out.size() - 1, new TimeSpan(last.fromMs, Math.max(last.toMs, s.toMs)));
			}
			else if (s.toMs > s.fromMs)
			{
				out.add(s);
			}
		}
		return out;
	}
}
