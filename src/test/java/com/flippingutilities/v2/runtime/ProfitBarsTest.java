package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.ledger.TimeSpan;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitBar;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The chart's steps cover the period exactly, whatever the clocks do. */
public class ProfitBarsTest
{
	private static final ZoneId TORONTO = ZoneId.of("America/Toronto");

	private static long ms(ZoneId zone, int y, int m, int d, int h, int min)
	{
		return LocalDateTime.of(y, m, d, h, min).atZone(zone).toInstant().toEpochMilli();
	}

	/** Everything in memory: the hot window begins at the epoch. */
	private static ProfitBars bars(Period p, long now, ZoneId zone, long hotStart)
	{
		Period.Range r = p.resolve(now, zone, now - 5 * 3_600_000L, null);
		ProfitBars b = ProfitBars.of(p, r, now, zone, hotStart);
		List<TimeSpan> spans = b.spans();
		assertEquals("begins with the period", r.getFromMs(), spans.get(0).getFromMs());
		assertEquals("ends with it", r.getToMs(), spans.get(spans.size() - 1).getToMs());
		for (int i = 1; i < spans.size(); i++)
		{
			assertEquals("no gap, no overlap", spans.get(i - 1).getToMs(), spans.get(i).getFromMs());
		}
		return b;
	}

	private static List<ProfitBar> shown(ProfitBars b)
	{
		PeriodTotals none = new PeriodTotals(0, 0, PeriodTotals.Row.NONE, Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(),
			Collections.emptyMap(), false, Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(), PeriodTotals.Row.NONE, 0, Collections.emptyMap());
		return b.with(Collections.nCopies(b.spans().size(), none));
	}

	@Test
	public void aDayHasTwentyThreeTo25Hours()
	{
		long noon = ms(TORONTO, 2026, 6, 10, 12, 30);
		assertEquals(24, shown(bars(Period.TODAY, noon, TORONTO, 0)).size());
		assertEquals("clocks go forward", 23, shown(bars(Period.TODAY, ms(TORONTO, 2026, 3, 8, 12, 30), TORONTO, 0)).size());
		assertEquals("and back", 25, shown(bars(Period.TODAY, ms(TORONTO, 2026, 11, 1, 12, 30), TORONTO, 0)).size());
	}

	@Test
	public void theCalendarPeriodsShowTheirWholeAxis()
	{
		for (ZoneId zone : new ZoneId[]{TORONTO, ZoneId.of("Australia/Sydney"), ZoneId.of("Asia/Kolkata"), ZoneId.of("UTC")})
		{
			// Wednesday
			long now = ms(zone, 2026, 12, 9, 14, 40);
			List<ProfitBar> week = shown(bars(Period.THIS_WEEK, now, zone, 0));
			assertEquals(7, week.size());
			assertEquals(LocalDate.of(2026, 12, 7).atStartOfDay(), week.get(0).getStart());
			assertFalse(week.get(2).isFuture());
			assertTrue(week.get(3).isFuture());
			assertEquals(31, shown(bars(Period.of(Period.Kind.THIS_MONTH), now, zone, 0)).size());
			assertEquals(12, shown(bars(Period.of(Period.Kind.THIS_YEAR), now, zone, ms(zone, 2026, 11, 1, 0, 0))).size());
		}
	}

	/** Opening a step must show what the step counts, no more. */
	@Test
	public void aStepKnowsWhatItCounts()
	{
		long now = ms(TORONTO, 2026, 12, 9, 18, 20);
		List<ProfitBar> month = shown(bars(Period.LAST_30D, now, TORONTO, 0));
		assertTrue(month.get(0).isCut());
		assertEquals(LocalDateTime.of(2026, 11, 9, 18, 20), month.get(0).getFrom());
		assertEquals(new Period.Range(ms(TORONTO, 2026, 11, 9, 18, 20), ms(TORONTO, 2026, 11, 10, 0, 0)), month.get(0).getSpan());
		assertFalse(month.get(1).isCut());
		assertNull("whole days", month.get(1).getSpan());
		assertNull("today goes on", month.get(30).getSpan());

		// both hours from one to two when the clocks go back
		List<ProfitBar> day = shown(bars(Period.TODAY, ms(TORONTO, 2026, 11, 1, 12, 30), TORONTO, 0));
		assertEquals(day.get(1).getStart(), day.get(2).getStart());
		assertEquals(day.get(1).getSpan().getToMs(), day.get(2).getSpan().getFromMs());
		// the hour running now isn't over
		assertEquals(ms(TORONTO, 2026, 11, 1, 13, 0), day.get(13).getSpan().getToMs());

		// "All" begins with the first sale, which cuts nothing off
		Period.Range sales = new Period.Range(ms(TORONTO, 2026, 1, 20, 9, 0), now + 1);
		assertFalse(shown(ProfitBars.of(Period.ALL, sales, now, TORONTO, 0)).get(0).isCut());
	}

	/** An hour opened from a day, and what is in it. */
	@Test
	public void aSpanHasFiveMinuteSteps()
	{
		long now = ms(TORONTO, 2026, 12, 9, 18, 20);
		List<ProfitBar> hour = shown(bars(Period.span(ms(TORONTO, 2026, 12, 8, 14, 0), ms(TORONTO, 2026, 12, 8, 15, 0)), now, TORONTO, 0));
		assertEquals(12, hour.size());
		assertFalse(hour.get(11).isFuture());
	}

	@Test
	public void stepsFitTheLength()
	{
		long now = ms(TORONTO, 2026, 12, 9, 14, 40);
		assertEquals("five minutes", 13, shown(bars(Period.lastHours(1), now, TORONTO, 0)).size());
		assertEquals("a quarter", 5 * 4 + 1, shown(bars(Period.SESSION, now, TORONTO, 0)).size());
		assertEquals("an hour", 13, shown(bars(Period.lastHours(12), now, TORONTO, 0)).size());
		assertEquals("a day", 31, shown(bars(Period.LAST_30D, now, TORONTO, 0)).size());
		assertEquals(ProfitBar.Unit.MONTHS, shown(bars(Period.lastHours(24 * 120), now, TORONTO, 0)).get(0).getUnit());
		assertEquals(ProfitBar.Unit.YEARS, shown(bars(Period.lastHours(24 * 3650), now, TORONTO, 0)).get(0).getUnit());
		LocalDate day = LocalDate.of(2026, 12, 1);
		assertEquals("a chosen day by the hour", 24, shown(bars(Period.custom(day, day), now, TORONTO, 0)).size());
	}
}
