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
}
