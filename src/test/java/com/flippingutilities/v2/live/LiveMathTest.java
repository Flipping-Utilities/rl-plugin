package com.flippingutilities.v2.live;

import com.flippingutilities.utilities.Constants;
import com.flippingutilities.v2.ui.UiFormat;
import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class LiveMathTest
{
	static final long NOW = 1_797_000_000_000L; // Dec 2026, after the 2% rate change
	static final long BEFORE_INCREASE = (Constants.GE_TAX_INCREASED - 86_400L) * 1000;
	static final int WHIP = 4151;

	@Test
	public void breakEvenIsTheLowestPriceThatGetsTheCostBack()
	{
		Random r = new Random(7);
		int exempt = Constants.NEW_TAX_EXEMPT_ITEMS.iterator().next();
		for (int i = 0; i < 5_000; i++)
		{
			long qty = 1 + r.nextInt(20_000);
			long unitCost = i % 10 == 0 ? 240_000_000L + r.nextInt(20_000_000) : 1 + (long) (Math.pow(10, r.nextDouble() * 9));
			long cost = unitCost * qty + r.nextInt((int) Math.min(qty, 1000));
			int item = i % 7 == 0 ? exempt : WHIP;
			long at = i % 5 == 0 ? BEFORE_INCREASE : NOW;
			long p = LiveTax.breakEvenSell(item, cost, qty, at);
			long need = LiveTax.ceilDiv(cost, qty);
			assertTrue("covers cost at " + p, LiveTax.netUnit(item, p, at) >= need);
			assertTrue("minimal at " + p, p == 0 || LiveTax.netUnit(item, p - 1, at) < need);
		}
	}

	@Test
	public void breakEvenExamples()
	{
		// 2 Armadyl godswords bought for 14.65M each: 2% tax
		assertEquals(Long.valueOf(14_948_979L), LiveTax.breakEvenSell(11802, 29_300_000L, 2, NOW));
		// above the cap the tax is a flat 5M
		assertEquals(Long.valueOf(1_405_000_000L), LiveTax.breakEvenSell(20997, 1_400_000_000L, 1, NOW));
		assertNull(LiveTax.breakEvenSell(WHIP, 100, 0, NOW));
	}

	@Test
	public void profitIfSoldIsAfterTax()
	{
		// sell 2 at 15,209,999: tax floor(2%) = 304,199 each
		assertEquals(2 * (15_209_999L - 304_199L) - 29_300_000L, LiveTax.profitIfSold(11802, 15_209_999L, 2, 29_300_000L, NOW));
	}

	@Test
	public void compactFormat()
	{
		assertEquals("9,999", UiFormat.gp(9_999));
		assertEquals("15.2K", UiFormat.gp(15_299));
		assertEquals("952K", UiFormat.gp(952_400));
		assertEquals("4.10M", UiFormat.gp(4_104_000));
		assertEquals("1.18M", UiFormat.gp(1_189_999));
		assertEquals("1.48B", UiFormat.gp(1_480_000_000L));
		assertEquals("+612K", UiFormat.signedGp(612_000));
		assertEquals("-184K", UiFormat.signedGp(-184_000));
		assertEquals("0", UiFormat.signedGp(0));
		assertEquals(UiFormat.UNKNOWN, UiFormat.signedGp((Long) null));
		assertEquals("+1,180,000", UiFormat.signedExact(1_180_000));
		assertEquals("4.6%", UiFormat.percent(0.0461));
	}

	@Test
	public void durations()
	{
		assertEquals("now", UiFormat.duration(30_000L));
		assertEquals("4m", UiFormat.duration(4 * 60_000L));
		assertEquals("2h14", UiFormat.duration((2 * 60 + 14) * 60_000L));
		assertEquals("2h", UiFormat.duration(2 * 3_600_000L));
		assertEquals("9h05", UiFormat.duration((9 * 60 + 5) * 60_000L));
		assertEquals("30h", UiFormat.duration(30 * 3_600_000L));
		assertEquals("2d", UiFormat.duration(50 * 3_600_000L));
	}

	@Test
	public void valuationFallsBackFromRareWindows()
	{
		MarketPrices.Window empty1h = new MarketPrices.Window(null, 0, null, 0);
		MarketPrices.Window six = new MarketPrices.Window(1_000L, 4, 900L, 3);
		MarketPrices.Window day = new MarketPrices.Window(1_100L, 40, 950L, 30);
		MarketPrices m = new MarketPrices(WHIP, 1_200, 10, 1_000, 10, empty1h, six, day);
		assertEquals(MarketPrices.Source.AVG_6H, m.sellValuation(1).getSource());
		assertEquals(1_000L, m.sellValuation(1).getPrice());
		assertEquals(MarketPrices.Source.AVG_24H, m.sellValuation(10).getSource());
		assertEquals(MarketPrices.Source.LATEST, m.sellValuation(100).getSource());
		assertEquals(1_200L, m.sellValuation(100).getPrice());
		MarketPrices nothing = new MarketPrices(WHIP, 0, 0, 0, 0, null, null, null);
		assertNull(nothing.sellValuation(1));
		assertEquals(Long.valueOf(70), new MarketPrices(WHIP, 1_200, 0, 1_000, 0, null, null, day).volume24h());
	}
}
