package com.flippingutilities.v2.data;

import com.flippingutilities.utilities.TimeRange;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;

/** Export periods: calendar ones (what people compare and file taxes by) and rolling ones. */
public enum DataPeriod
{
	ALL_TIME("All time"),
	TODAY("Today"),
	THIS_WEEK("This week"),
	THIS_MONTH("This month"),
	THIS_YEAR("This year"),
	LAST_YEAR("Last year"),
	LAST_7_DAYS("Last 7 days"),
	LAST_30_DAYS("Last 30 days");

	private final String label;

	DataPeriod(String label)
	{
		this.label = label;
	}

	public TimeRange range(Instant now, ZoneId zone)
	{
		LocalDate today = now.atZone(zone).toLocalDate();
		switch (this)
		{
			case TODAY:
				return TimeRange.from(today.atStartOfDay(zone).toInstant());
			case THIS_WEEK:
				return TimeRange.from(today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).atStartOfDay(zone).toInstant());
			case THIS_MONTH:
				return TimeRange.from(today.withDayOfMonth(1).atStartOfDay(zone).toInstant());
			case THIS_YEAR:
				return TimeRange.from(today.withDayOfYear(1).atStartOfDay(zone).toInstant());
			case LAST_YEAR:
				LocalDate start = today.withDayOfYear(1).minusYears(1);
				// the range end is inclusive
				return TimeRange.between(start.atStartOfDay(zone).toInstant(), today.withDayOfYear(1).atStartOfDay(zone).toInstant().minusNanos(1));
			case LAST_7_DAYS:
				return TimeRange.from(now.minusSeconds(7 * 86_400L));
			case LAST_30_DAYS:
				return TimeRange.from(now.minusSeconds(30 * 86_400L));
			default:
				return TimeRange.ALL;
		}
	}

	/** File-name friendly, e.g. "this-month". */
	public String slug()
	{
		return name().toLowerCase().replace('_', '-');
	}

	@Override
	public String toString()
	{
		return label;
	}
}
