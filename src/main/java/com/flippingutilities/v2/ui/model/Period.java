package com.flippingutilities.v2.ui.model;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import lombok.Value;

/**
 * A profit period: calendar (Today, This week, This month, This year), rolling (7d, 30d), the session, all time, or
 * a custom day range (#126). Resolved against "now" each time, so "Today" rolls over at midnight by itself.
 */
@Value
public class Period
{
	public enum Kind
	{
		SESSION("Session", "this session"),
		TODAY("Today", "today"),
		THIS_WEEK("This week", "this week"),
		THIS_MONTH("This month", "this month"),
		THIS_YEAR("This year", "this year"),
		LAST_7D("7d", "last 7 days"),
		LAST_30D("30d", "last 30 days"),
		ALL("All", "all time"),
		CUSTOM("Custom", "in range");

		public final String chip;
		/** Completes "Profit ..." */
		public final String phrase;

		Kind(String chip, String phrase)
		{
			this.chip = chip;
			this.phrase = phrase;
		}
	}

	/** Half-open epoch-ms range [fromMs, toMs). */
	@Value
	public static class Range
	{
		long fromMs;
		long toMs;

		public boolean contains(long atMs)
		{
			return atMs >= fromMs && atMs < toMs;
		}
	}

	public static final Period SESSION = new Period(Kind.SESSION, null, null);
	public static final Period TODAY = new Period(Kind.TODAY, null, null);
	public static final Period THIS_WEEK = new Period(Kind.THIS_WEEK, null, null);
	public static final Period LAST_30D = new Period(Kind.LAST_30D, null, null);
	public static final Period ALL = new Period(Kind.ALL, null, null);

	/** Earliest instant "All" covers. */
	public static final long BEGINNING = 0;

	Kind kind;
	/** Custom range only: first and last day, both included. */
	LocalDate from;
	LocalDate to;

	public static Period of(Kind kind)
	{
		return new Period(kind, null, null);
	}

	public static Period custom(LocalDate from, LocalDate to)
	{
		if (to.isBefore(from))
		{
			LocalDate t = from;
			from = to;
			to = t;
		}
		return new Period(Kind.CUSTOM, from, to);
	}

	/**
	 * @param sessionStartMs start of the session (login or the last "Reset session"), used by {@link Kind#SESSION}
	 * @param hiddenBeforeMs "Hide history before…" cut-off, or null: nothing before it is ever counted
	 */
	public Range resolve(long nowMs, ZoneId zone, long sessionStartMs, Long hiddenBeforeMs)
	{
		LocalDate today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate();
		long end = nowMs + 1;
		long start;
		switch (kind)
		{
			case SESSION:
				start = sessionStartMs;
				break;
			case TODAY:
				start = startOf(today, zone);
				break;
			case THIS_WEEK:
				start = startOf(today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), zone);
				break;
			case THIS_MONTH:
				start = startOf(today.withDayOfMonth(1), zone);
				break;
			case THIS_YEAR:
				start = startOf(today.withDayOfYear(1), zone);
				break;
			case LAST_7D:
				start = nowMs - 7L * 86_400_000L;
				break;
			case LAST_30D:
				start = nowMs - 30L * 86_400_000L;
				break;
			case CUSTOM:
				start = startOf(from, zone);
				end = startOf(to.plusDays(1), zone);
				break;
			case ALL:
			default:
				start = BEGINNING;
				break;
		}
		if (hiddenBeforeMs != null && hiddenBeforeMs > start)
		{
			start = hiddenBeforeMs;
		}
		return new Range(start, Math.max(start, end));
	}

	/** "this week"; "1 Dec - 7 Dec" for custom ranges. */
	public String phrase()
	{
		if (kind == Kind.CUSTOM)
		{
			return from.getDayOfMonth() + " " + month(from) + " - " + to.getDayOfMonth() + " " + month(to);
		}
		return kind.phrase;
	}

	/** Chip text. */
	public String chip()
	{
		return kind == Kind.CUSTOM ? from.getDayOfMonth() + " " + month(from) + "-" + to.getDayOfMonth() + " " + month(to) : kind.chip;
	}

	private static String month(LocalDate d)
	{
		String m = d.getMonth().name();
		return m.charAt(0) + m.substring(1, 3).toLowerCase();
	}

	private static long startOf(LocalDate day, ZoneId zone)
	{
		return day.atStartOfDay(zone).toInstant().toEpochMilli();
	}
}
