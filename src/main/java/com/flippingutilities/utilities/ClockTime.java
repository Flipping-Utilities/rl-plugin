package com.flippingutilities.utilities;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * The one way a time of day is written: "2:30 PM" or "14:30", by the "12-hour clock" setting. Charts are painted on the
 * client thread and the sidebar on the EDT: both read the setting here.
 */
public final class ClockTime
{
	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
	private static volatile boolean twelveHour;

	private ClockTime()
	{
	}

	public static void setTwelveHour(boolean twelveHour)
	{
		ClockTime.twelveHour = twelveHour;
	}

	public static String of(LocalTime t)
	{
		return twelveHour ? hour(t) + String.format(Locale.ROOT, ":%02d", t.getMinute()) + half(t)
			: String.format(Locale.ROOT, "%02d:%02d", t.getHour(), t.getMinute());
	}

	public static String of(ZonedDateTime t)
	{
		return of(t.toLocalTime());
	}

	/** On an axis, where most are round hours: "2 PM", "2:30 PM", "14:00". */
	public static String onAxis(LocalTime t)
	{
		return twelveHour && t.getMinute() == 0 ? hour(t) + half(t) : of(t);
	}

	/** "4 Nov 2026 14:30" */
	public static String dayAndTime(long epochMs, ZoneId zone)
	{
		return day(epochMs, zone) + " " + of(Instant.ofEpochMilli(epochMs).atZone(zone));
	}

	/** "4 Nov 2026" */
	public static String day(long epochMs, ZoneId zone)
	{
		return DAY.format(Instant.ofEpochMilli(epochMs).atZone(zone));
	}

	private static int hour(LocalTime t)
	{
		return t.getHour() % 12 == 0 ? 12 : t.getHour() % 12;
	}

	private static String half(LocalTime t)
	{
		return t.getHour() < 12 ? " AM" : " PM";
	}
}
