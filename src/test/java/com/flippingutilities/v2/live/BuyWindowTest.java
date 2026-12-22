package com.flippingutilities.v2.live;

import com.flippingutilities.v2.live.BuyWindow.Buy;
import com.flippingutilities.v2.live.BuyWindow.Usage;
import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class BuyWindowTest
{
	private static final long T = 1_797_000_000_000L;
	private static final long H = 3_600_000L;
	private static final long M = 60_000L;

	private static Buy seen(long qty, long at)
	{
		return new Buy(qty, at, at, true);
	}

	private static Buy sometime(long qty, long from, long to)
	{
		return new Buy(qty, from, to, false);
	}

	private static Usage at(long now, Buy... buys)
	{
		return BuyWindow.at(Arrays.asList(buys), now);
	}

	@Test
	public void nothingBoughtHasNoWindow()
	{
		assertNull(BuyWindow.at(Collections.emptyList(), T));
	}

	@Test
	public void aWindowStartsWithTheFirstBuyAndLastsFourHours()
	{
		Buy[] buys = {seen(30, T + 2 * H), seen(10, T)};
		assertEquals(new Usage(40, T + 4 * H), at(T + 3 * H, buys));
		assertEquals("later buys don't move the reset", new Usage(40, T + 4 * H), at(T + 4 * H - 1, buys));
		assertNull("all free again at the reset, the second buy included", at(T + 4 * H, buys));
	}

	@Test
	public void theNextWindowStartsWithTheFirstBuyAfterTheReset()
	{
		Buy[] buys = {seen(10, T), seen(20, T + 3 * H), seen(5, T + 5 * H), seen(6, T + 6 * H)};
		assertEquals(new Usage(11, T + 9 * H), at(T + 7 * H, buys));
		assertEquals("a buy at the reset is in the next one", new Usage(7, T + 8 * H), at(T + 4 * H, seen(10, T), seen(7, T + 4 * H)));
	}

	@Test
	public void unitsOfOneOfferCountInTheWindowTheyFilledIn()
	{
		// an offer over the limit: it fills up to it, waits, and goes on after the reset
		assertEquals(new Usage(25, T + 8 * H + M), at(T + 5 * H, seen(70, T), seen(5, T + 3 * H), seen(25, T + 4 * H + M)));
	}

	@Test
	public void aRangeOverTheResetCountsWhollyInTheNewWindow()
	{
		// after a restart only the range of the fills is known: some of the 30 units filled in the new window, maybe all
		assertEquals(new Usage(30, T + 8 * H + 5 * M),
			at(T + 5 * H, seen(70, T), new Buy(30, T + 3 * H + 30 * M, T + 4 * H + 5 * M, true)));
		// within one window the range starts it
		assertEquals(new Usage(30, T + 4 * H), at(T + 2 * H, new Buy(30, T, T + H, true)));
	}

	@Test
	public void buysOfUnknownTimeCountAsUsed()
	{
		// logged out for 10 hours: they may all have filled a minute before the login
		assertEquals(new Usage(100, T + 14 * H), at(T + 10 * H, sometime(100, T, T + 10 * H)));
		assertEquals("in the window already running", new Usage(130, T + 13 * H),
			at(T + 11 * H, seen(30, T + 9 * H), sometime(100, T, T + 10 * H)));
	}

	@Test
	public void aBuyOfUnknownTimeNeverHidesALaterWindow()
	{
		// filled between T and T+3h, then 50 at T+5h: if it filled early, the 50 opened a new window that still runs
		Buy[] buys = {sometime(10, T, T + 3 * H), seen(50, T + 5 * H)};
		assertEquals(new Usage(60, T + 7 * H), at(T + 6 * H, buys));
		assertEquals(new Usage(50, T + 9 * H), at(T + 8 * H, buys));
	}
}
