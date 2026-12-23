package com.flippingutilities.utilities;

import java.time.LocalTime;
import java.time.ZoneOffset;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class ClockTimeTest
{
	@After
	public void tearDown()
	{
		ClockTime.setTwelveHour(false);
	}

	@Test
	public void bothClocks()
	{
		assertEquals("14:05", ClockTime.of(LocalTime.of(14, 5)));
		assertEquals("00:00", ClockTime.onAxis(LocalTime.MIDNIGHT));
		assertEquals("4 Nov 2026 14:30", ClockTime.dayAndTime(1_793_802_600_000L, ZoneOffset.UTC));

		ClockTime.setTwelveHour(true);
		assertEquals("2:05 PM", ClockTime.of(LocalTime.of(14, 5)));
		assertEquals("12:00 AM", ClockTime.of(LocalTime.MIDNIGHT));
		assertEquals("12:30 PM", ClockTime.of(LocalTime.of(12, 30)));
		assertEquals("2 PM", ClockTime.onAxis(LocalTime.of(14, 0)));
		assertEquals("2:30 PM", ClockTime.onAxis(LocalTime.of(14, 30)));
		assertEquals("4 Nov 2026 2:30 PM", ClockTime.dayAndTime(1_793_802_600_000L, ZoneOffset.UTC));
	}
}
