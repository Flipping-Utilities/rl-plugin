package com.flippingutilities.v2.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.time.LocalDate;
import org.junit.Test;

public class UiFormatTest
{
	@Test
	public void gpIsExactBelowTenThousandThenThreeSignificantDigits()
	{
		assertEquals("0", UiFormat.gp(0));
		assertEquals("9,999", UiFormat.gp(9_999));
		assertEquals("12.3K", UiFormat.gp(12_345));
		assertEquals("999K", UiFormat.gp(999_999));
		assertEquals("1.23M", UiFormat.gp(1_239_999));
		assertEquals("41.6M", UiFormat.gp(41_650_000));
		assertEquals("1.40B", UiFormat.gp(1_402_000_000));
	}

	@Test
	public void signsAreExplicitAndUnknownIsADash()
	{
		assertEquals("+952K", UiFormat.signedGp(952_000));
		assertEquals("-46.0K", UiFormat.signedGp(-46_000));
		assertEquals("0", UiFormat.signedGp(0));
		assertEquals(UiFormat.UNKNOWN, UiFormat.signedGp((Long) null));
		assertEquals(UiFormat.UNKNOWN, UiFormat.gp((Long) null));
		assertEquals(UiFormat.UNKNOWN, UiFormat.price((Long) null));
	}

	@Test
	public void pricesKeepFourSignificantDigits()
	{
		assertEquals("99,999", UiFormat.price(99_999));
		assertEquals("14.65M", UiFormat.price(14_650_000));
		assertEquals("14.98M", UiFormat.price(14_989_999));
		assertEquals("1.402B", UiFormat.price(1_402_000_000));
	}

	@Test
	public void durationsAreCompact()
	{
		assertEquals("now", UiFormat.duration(30_000L));
		assertEquals("4m", UiFormat.duration(4 * 60_000L));
		assertEquals("2h14", UiFormat.duration((2 * 60 + 14) * 60_000L));
		assertEquals("2d", UiFormat.duration(2 * 86_400_000L + 3_600_000L));
		assertEquals(UiFormat.UNKNOWN, UiFormat.duration(null));
		assertEquals("~2d", UiFormat.approxDuration(2 * 86_400_000L));
	}

	@Test
	public void percentHasOneDecimalAndNoNegativeZero()
	{
		assertEquals("2.4%", UiFormat.percent(0.0242));
		assertEquals("-0.3%", UiFormat.percent(-0.003));
		assertEquals("0.0%", UiFormat.percent(-0.0001));
		assertEquals(UiFormat.UNKNOWN, UiFormat.percent(null));
		assertEquals(UiFormat.UNKNOWN, UiFormat.percent(Double.NaN));
	}

	@Test
	public void limitsAndDays()
	{
		assertEquals("5/8", UiFormat.limit(5, 8));
		assertEquals("Sat 12 Dec", UiFormat.day(LocalDate.of(2026, 12, 12)));
		assertEquals("1 flip", UiFormat.plural(1, "flip", "flips"));
		assertEquals("2,056 flips", UiFormat.plural(2_056, "flip", "flips"));
	}

	@Test
	public void parsesGpAmounts()
	{
		assertEquals(Long.valueOf(1_400_000_000L), UiFormat.parseGp("1.4b"));
		assertEquals(Long.valueOf(950_000_000L), UiFormat.parseGp("950m"));
		assertEquals(Long.valueOf(12_000L), UiFormat.parseGp("12,000"));
		assertNull(UiFormat.parseGp("abc"));
	}
}
