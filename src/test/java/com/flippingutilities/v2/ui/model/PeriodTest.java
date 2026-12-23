package com.flippingutilities.v2.ui.model;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.junit.Test;

public class PeriodTest
{
	private static final ZoneId ZONE = ZoneId.of("America/Toronto");
	// Tue 15 Dec 2026, 14:30 local
	private static final long NOW = ZonedDateTime.of(2026, 12, 15, 14, 30, 0, 0, ZONE).toInstant().toEpochMilli();

	private static long at(int month, int day)
	{
		return LocalDate.of(2026, month, day).atStartOfDay(ZONE).toInstant().toEpochMilli();
	}

	@Test
	public void weeksStartOnMonday()
	{
		Period.Range r = Period.THIS_WEEK.resolve(NOW, ZONE, 0, null);
		assertEquals(at(12, 14), r.getFromMs());
		assertTrue(r.contains(NOW));
		assertFalse(r.contains(at(12, 14) - 1));
	}

	@Test
	public void todayAndSessionAndAll()
	{
		assertEquals(at(12, 15), Period.TODAY.resolve(NOW, ZONE, 0, null).getFromMs());
		long session = NOW - 3_600_000L;
		assertEquals(session, Period.SESSION.resolve(NOW, ZONE, session, null).getFromMs());
		assertTrue(Period.ALL.resolve(NOW, ZONE, 0, null).contains(1L));
	}

	@Test
	public void hiddenHistoryClampsTheStartButNeverWidensIt()
	{
		long hidden = at(12, 1);
		assertEquals(hidden, Period.ALL.resolve(NOW, ZONE, 0, hidden).getFromMs());
		assertEquals(at(12, 14), Period.THIS_WEEK.resolve(NOW, ZONE, 0, hidden).getFromMs());
	}

	@Test
	public void customRangesSwapReversedDatesAndIncludeTheLastDay()
	{
		Period p = Period.custom(LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 1));
		Period.Range r = p.resolve(NOW, ZONE, 0, null);
		assertEquals(at(12, 1), r.getFromMs());
		assertTrue(r.contains(at(12, 10) + 3_600_000L));
		assertFalse(r.contains(at(12, 11) + 1));
	}

	@Test
	public void theLastHoursAsPlayersTypeThem()
	{
		for (String t : new String[]{"36h", "-36h", "36", " 36 H ", "+36hours", "36hrs"})
		{
			assertEquals(t, Period.lastHours(36), Period.parse(t));
		}
		assertEquals(Period.lastHours(72), Period.parse("3d"));
		assertEquals(Period.lastHours(14 * 24), Period.parse("2 weeks"));
		for (String t : new String[]{null, "", "h", "0h", "week", "3m", "1.5h", "99999d", "123456h", "12 Dec"})
		{
			org.junit.Assert.assertNull(t, Period.parse(t));
		}
		assertEquals("last hour", Period.lastHours(1).phrase());
		assertEquals("last 36 hours", Period.lastHours(36).phrase());
		assertEquals("last 3 days", Period.lastHours(72).phrase());
		assertEquals("4h", Period.lastHours(4).chip());
		assertEquals("3d", Period.lastHours(72).chip());
	}

	@Test
	public void aRangeInAnotherYearSaysWhich()
	{
		LocalDate mar = LocalDate.of(2024, 3, 17), apr = LocalDate.of(2024, 4, 9), jan = LocalDate.of(2025, 1, 2);
		assertEquals("17 Mar - 9 Apr", Period.custom(mar, apr).phrase(2024));
		assertEquals("17 Mar - 9 Apr 2024", Period.custom(mar, apr).phrase(2026));
		assertEquals("17 Mar 2024 - 2 Jan 2025", Period.custom(mar, jan).phrase(2025));
		assertEquals("17 Mar 2024", Period.custom(mar, mar).phrase(2026));
		assertEquals("this week", Period.THIS_WEEK.phrase(2026));
	}
}
