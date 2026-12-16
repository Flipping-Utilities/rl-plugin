package com.flippingutilities.flips;

import com.flippingutilities.sync.Trade;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class FlipCalculatorTest
{
	@Test
	public void sharesAlwaysAddUpToTheTotal()
	{
		long total = 1_000_003;
		long q = 7;
		long sum = 0;
		for (long a = 0; a < q; a++)
		{
			sum += FlipCalculator.share(total, a, a + 1, q);
		}
		assertEquals(total, sum);
		assertEquals(FlipCalculator.share(total, 0, 3, q) + FlipCalculator.share(total, 3, 7, q), total);
	}

	@Test
	public void sharesDoNotOverflow()
	{
		//total * b overflows a long here; the result must still be exact
		long total = 4_000_000_000_000_000L;
		long q = 2_000_000_000L;
		assertEquals(2_000_000_000_000_000L, FlipCalculator.share(total, 0, 1_000_000_000L, q));
		assertEquals(total, FlipCalculator.share(total, 0, q, q));
	}

	@Test
	public void algorithmNamesRoundTrip()
	{
		for (FlipAlgorithm a : FlipAlgorithm.values())
		{
			assertEquals(a, FlipAlgorithm.fromWire(a.wireName()));
		}
	}

	@Test
	public void hybridWithoutCutoverIsLegacy()
	{
		//sell before buy: legacy funds it with the later buy, v2 wouldn't
		Trade s = trade("s", false, 5, 600, 1_767_225_600_000L);
		Trade b = trade("b", true, 5, 500, 1_767_225_660_000L);
		FlipReport hybrid = FlipCalculator.compute(FlipAlgorithm.HYBRID, null, Arrays.asList(b, s));
		FlipReport legacy = FlipCalculator.compute(FlipAlgorithm.LEGACY, null, Arrays.asList(b, s));
		assertEquals(1, hybrid.getFlips().size());
		assertEquals(legacy.getFlips(), hybrid.getFlips());
		assertTrue(hybrid.getUnmatched().isEmpty());
	}

	private static Trade trade(String id, boolean buy, long qty, long spent, long at)
	{
		Trade t = new Trade();
		t.setId(id);
		t.setAccountId("A");
		t.setItemId(4151);
		t.setBuy(buy);
		t.setFilledQty(qty);
		t.setTotalQty(qty);
		t.setSpent(spent);
		t.setState(Trade.COMPLETE);
		t.setCreatedAt(at);
		t.setUpdatedAt(at);
		t.setTicksToFirstFill(10);
		return t;
	}
}
