package com.flippingutilities.v2.ui.model;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Value;

/**
 * A profit period: calendar (Today, This week, This month, This year), rolling (7d, 30d, any number of hours), the session, all time, or
 * a custom day range (#126), or a part of a day. Resolved against "now" each time, so "Today" rolls over at midnight by itself.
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
		CUSTOM("Custom", "in range"),
		/** The last {@link Period#getHours} hours. */
		LAST_HOURS("Hours", "last hours"),
		/** Part of a day: a bar of a chart by the hour. Only ever looked at, not kept in the view state. */
		SPAN("Hour", "in this hour");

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

	public static final Period SESSION = of(Kind.SESSION);
	public static final Period TODAY = of(Kind.TODAY);
	public static final Period THIS_WEEK = of(Kind.THIS_WEEK);
	public static final Period LAST_30D = of(Kind.LAST_30D);
	public static final Period ALL = of(Kind.ALL);

	/** Earliest instant "All" covers. */
	public static final long BEGINNING = 0;

	Kind kind;
	/** Custom range only: first and last day, both included. */
	LocalDate from;
	LocalDate to;
	/** Last hours only. */
	Integer hours;
	/** Part of a day only. */
	Range span;

	/** The longest {@link #lastHours}: 10 years. */
	static final int MAX_HOURS = 24 * 3650;

	public static Period of(Kind kind)
	{
		return new Period(kind, null, null, null, null);
	}

	public static Period lastHours(int hours)
	{
		return new Period(Kind.LAST_HOURS, null, null, Math.max(1, Math.min(MAX_HOURS, hours)), null);
	}

	private static final Pattern TYPED = Pattern.compile("[-+]?\\s*(\\d{1,5})\\s*(h|hrs?|hours?|d|days?|w|weeks?)?");

	/** What a player types for the last hours, days or weeks: "36h", "-36h" (as 1.x had it), "36", "3d", "2w". Null: none of them. */
	public static Period parse(String typed)
	{
		Matcher m = TYPED.matcher(typed == null ? "" : typed.trim().toLowerCase(Locale.ROOT));
		if (!m.matches())
		{
			return null;
		}
		String unit = m.group(2) == null ? "h" : m.group(2);
		long hours = Long.parseLong(m.group(1)) * (unit.startsWith("h") ? 1 : unit.startsWith("d") ? 24 : 24 * 7);
		return hours < 1 || hours > MAX_HOURS ? null : lastHours((int) hours);
	}

	public static Period custom(LocalDate from, LocalDate to)
	{
		if (to.isBefore(from))
		{
			LocalDate t = from;
			from = to;
			to = t;
		}
		return new Period(Kind.CUSTOM, from, to, null, null);
	}

	public static Period span(long fromMs, long toMs)
	{
		return new Period(Kind.SPAN, null, null, null, new Range(fromMs, toMs));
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
			case LAST_HOURS:
				start = nowMs - hours * 3_600_000L;
				break;
			case SPAN:
				start = span.getFromMs();
				end = span.getToMs();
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

	/** "this week"; "1 Dec - 7 Dec" (or "1 Dec") for custom ranges, with the year when it isn't {@code thisYear}; "last 36 hours". */
	public String phrase(int thisYear)
	{
		if (kind == Kind.CUSTOM && (from.getYear() != thisYear || to.getYear() != thisYear))
		{
			String end = day(to) + " " + to.getYear();
			return from.equals(to) ? end : day(from) + (from.getYear() == to.getYear() ? "" : " " + from.getYear()) + " - " + end;
		}
		return phrase();
	}

	/** {@link #phrase(int)} without a year. */
	public String phrase()
	{
		if (kind == Kind.CUSTOM)
		{
			return day(from) + (from.equals(to) ? "" : " - " + day(to));
		}
		if (kind == Kind.LAST_HOURS)
		{
			boolean days = hours >= 48 && hours % 24 == 0;
			return hours == 1 ? "last hour" : "last " + (days ? hours / 24 + " days" : hours + " hours");
		}
		return kind.phrase;
	}

	/** Chip text. */
	public String chip()
	{
		if (kind == Kind.LAST_HOURS)
		{
			return hours >= 48 && hours % 24 == 0 ? hours / 24 + "d" : hours + "h";
		}
		return kind == Kind.CUSTOM ? day(from) + (from.equals(to) ? "" : "-" + day(to)) : kind.chip;
	}

	private static String day(LocalDate d)
	{
		return d.getDayOfMonth() + " " + month(d);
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
