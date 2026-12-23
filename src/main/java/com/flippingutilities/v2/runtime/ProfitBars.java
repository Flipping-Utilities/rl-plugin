package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.ledger.TimeSpan;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitBar;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The steps of the Profit tab's chart. They cover the period without a gap or an overlap, so their totals add up to the
 * period's. "Today", "This week", "This month" and "This year" get their whole axis, so the bars don't move as time goes by.
 */
final class ProfitBars
{
	static final ProfitBars NONE = new ProfitBars(Collections.emptyList(), Collections.emptyList());

	private static final long HOUR = 3_600_000L, DAY = 24 * HOUR;

	/** Bars before their totals are known. */
	private final List<ProfitBar> steps;
	private final List<TimeSpan> spans;

	private ProfitBars(List<ProfitBar> steps, List<TimeSpan> spans)
	{
		this.steps = steps;
		this.spans = spans;
	}

	/** @param hotStart since when the ledger has every sale in memory */
	static ProfitBars of(Period period, Period.Range range, long nowMs, ZoneId zone, long hotStart)
	{
		long from = range.getFromMs();
		long to = range.getToMs();
		long end = Math.max(to, axisEnd(period, nowMs, zone));
		long length = end - from;
		ProfitBar.Unit unit;
		int size = 1;
		if (length <= 8 * HOUR)
		{
			unit = ProfitBar.Unit.MINUTES;
			size = length <= 2 * HOUR ? 5 : 15;
		}
		else if (length <= 2 * DAY + HOUR)
		{
			// a day has 25 hours once a year
			unit = ProfitBar.Unit.HOURS;
		}
		else
		{
			unit = length <= 62 * DAY + HOUR ? ProfitBar.Unit.DAYS : length <= 5 * 366 * DAY ? ProfitBar.Unit.MONTHS : ProfitBar.Unit.YEARS;
		}
		List<ProfitBar> steps = new ArrayList<>();
		List<TimeSpan> spans = new ArrayList<>();
		ZonedDateTime at = floor(Instant.ofEpochMilli(from).atZone(zone), unit, size);
		long start = from;
		while (ms(at) < end)
		{
			ZonedDateTime next = plus(at, unit, size);
			// the first step begins and the last one ends with the period, whatever the months in between do
			long stop = Math.max(start, ms(next) >= to ? to : instant(next, unit, hotStart));
			steps.add(step(at, next, unit, size, period, range, nowMs));
			spans.add(new TimeSpan(start, stop));
			start = stop;
			at = next;
		}
		return new ProfitBars(steps, spans);
	}

	private static ProfitBar step(ZonedDateTime at, ZonedDateTime next, ProfitBar.Unit unit, int size, Period period, Period.Range range, long nowMs)
	{
		// "All" begins with the first sale: nothing of that step is left out
		boolean cut = ms(at) < range.getFromMs() && period.getKind() != Period.Kind.ALL;
		ZonedDateTime from = cut ? Instant.ofEpochMilli(range.getFromMs()).atZone(at.getZone()) : at;
		boolean clock = unit == ProfitBar.Unit.MINUTES || unit == ProfitBar.Unit.HOURS;
		boolean days = !clock && from.equals(from.truncatedTo(ChronoUnit.DAYS));
		// a period that ends now goes on in its last step
		long to = range.getToMs() > nowMs ? ms(next) : Math.min(ms(next), range.getToMs());
		return new ProfitBar(at.toLocalDateTime(), unit, size, from.toLocalDateTime(), days ? null : new Period.Range(ms(from), to), ms(at) > nowMs, 0, 0, 0);
	}

	/** When a calendar period that runs now is over; 0 for the others. */
	private static long axisEnd(Period period, long nowMs, ZoneId zone)
	{
		ZonedDateTime today = Instant.ofEpochMilli(nowMs).atZone(zone).truncatedTo(ChronoUnit.DAYS);
		switch (period.getKind())
		{
			case TODAY:
				return ms(today.plusDays(1));
			case THIS_WEEK:
				return ms(today.plusDays(8 - today.getDayOfWeek().getValue()));
			case THIS_MONTH:
				return ms(today.withDayOfMonth(1).plusMonths(1));
			case THIS_YEAR:
				return ms(today.withDayOfYear(1).plusYears(1));
			default:
				return 0;
		}
	}

	private static ZonedDateTime floor(ZonedDateTime t, ProfitBar.Unit unit, int size)
	{
		switch (unit)
		{
			case MINUTES:
				return t.truncatedTo(ChronoUnit.MINUTES).minusMinutes(t.getMinute() % size);
			case HOURS:
				return t.truncatedTo(ChronoUnit.HOURS);
			case DAYS:
				return t.truncatedTo(ChronoUnit.DAYS);
			case MONTHS:
				return t.truncatedTo(ChronoUnit.DAYS).withDayOfMonth(1);
			default:
				return t.truncatedTo(ChronoUnit.DAYS).withDayOfYear(1);
		}
	}

	private static ZonedDateTime plus(ZonedDateTime t, ProfitBar.Unit unit, int n)
	{
		switch (unit)
		{
			case MINUTES:
				return t.plusMinutes(n);
			case HOURS:
				return t.plusHours(n);
			case DAYS:
				return t.plusDays(n);
			case MONTHS:
				return t.plusMonths(n);
			default:
				return t.plusYears(n);
		}
	}

	/**
	 * When a step begins. Months and years before the hot window begin at midnight UTC, not the player's: only those totals
	 * are in the ledger's index, others are read from the journal. So a sale made in the hours between the two counts under
	 * the month next to its own. The period's own start is exact.
	 */
	private static long instant(ZonedDateTime t, ProfitBar.Unit unit, long hotStart)
	{
		long at = ms(t);
		return at >= hotStart || unit != ProfitBar.Unit.MONTHS && unit != ProfitBar.Unit.YEARS ? at
			: ms(t.withZoneSameLocal(ZoneOffset.UTC));
	}

	private static long ms(ZonedDateTime t)
	{
		return t.toInstant().toEpochMilli();
	}

	/** What each bar counts. */
	List<TimeSpan> spans()
	{
		return spans;
	}

	List<ProfitBar> with(List<PeriodTotals> totals)
	{
		List<ProfitBar> out = new ArrayList<>(steps.size());
		for (int i = 0; i < steps.size(); i++)
		{
			ProfitBar b = steps.get(i);
			PeriodTotals t = totals.get(i);
			PeriodTotals.Row recipes = t.getByKind().getOrDefault(TxKind.RECIPE, PeriodTotals.Row.NONE);
			long investments = t.getInvestments().getProfit();
			out.add(new ProfitBar(b.getStart(), b.getUnit(), b.getSize(), b.getFrom(), b.getSpan(), b.isFuture(), t.getTotal().getProfit() - recipes.getProfit() - investments,
				recipes.getProfit(), investments));
		}
		return out;
	}
}
