package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ui.model.Period;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

/** Ranges the Profit tab asks the engine for: old local month starts move to the UTC (index) month start. */
public class LedgerSidebarRangeTest
{
	static long utc(int y, int m, int d, int h)
	{
		return LocalDate.of(y, m, d).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() + h * 3_600_000L;
	}

	static long local(String zone, int y, int m, int d)
	{
		return LocalDate.of(y, m, d).atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli();
	}

	@Test
	public void thisYearStartsAtTheUtcYearStartInEveryZone()
	{
		long now = utc(2026, 12, 16, 12);
		for (String zone : new String[]{"America/Toronto", "Pacific/Kiritimati", "Etc/GMT+12", "Australia/Sydney", "UTC"})
		{
			Period.Range r = new Period.Range(local(zone, 2026, 1, 1), now);
			assertEquals(zone, utc(2026, 1, 1, 0), LedgerSidebarSource.indexAligned(r, now).getFromMs());
			assertEquals(now, LedgerSidebarSource.indexAligned(r, now).getToMs());
		}
	}

	@Test
	public void recentAndMidMonthStartsStayExact()
	{
		long now = utc(2026, 12, 16, 12);
		// the engine's hot window (this month and the last) is exact already
		Period.Range thisMonth = new Period.Range(local("America/Toronto", 2026, 12, 1), now);
		assertSame(thisMonth, LedgerSidebarSource.indexAligned(thisMonth, now));
		Period.Range lastMonth = new Period.Range(local("America/Toronto", 2026, 11, 1), now);
		assertSame(lastMonth, LedgerSidebarSource.indexAligned(lastMonth, now));
		// a start mid-month (a custom range, the hidden-before cut) isn't moved by more than a zone's offset
		Period.Range mid = new Period.Range(utc(2026, 3, 14, 9), now);
		assertSame(mid, LedgerSidebarSource.indexAligned(mid, now));
		Period.Range all = new Period.Range(0, Long.MAX_VALUE);
		assertSame(all, LedgerSidebarSource.indexAligned(all, now));
		// a range ending before the UTC month start it would move to isn't stretched
		Period.Range shortOne = new Period.Range(local("Australia/Sydney", 2026, 3, 1), local("Australia/Sydney", 2026, 3, 1) + 3_600_000L);
		assertSame(shortOne, LedgerSidebarSource.indexAligned(shortOne, now));
	}
}
