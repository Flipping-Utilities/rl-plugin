package com.flippingutilities.v2.ui;

import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot.ChartFill;
import com.flippingutilities.v2.ui.model.Period;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/** What the item page says about prices, limits and holdings, and which trades its chart marks. */
public class ItemWordsTest
{
	private static final long NOW = 1_800_000_000_000L;
	private static final long MIN = 60_000;

	private static ItemPageSnapshot.ItemPageSnapshotBuilder page()
	{
		return ItemPageSnapshot.builder().itemId(4151).itemName("Abyssal whip").period(Period.ALL);
	}

	private static MarketQuote quote(long age)
	{
		return new MarketQuote(1_752_000L, 1_700_000L, (NOW - age) / 1000, (NOW - age) / 1000, 24_000L);
	}

	private static String text(List<Seg> s)
	{
		return s == null ? null : s.stream().map(Seg::getText).collect(Collectors.joining());
	}

	/** 1,800,000 / 0.98 is 1,836,735: "1.836M" would be a price that loses. */
	@Test
	public void theBreakEvenShownNeverLoses()
	{
		assertEquals("Breaks even at 1.837M", text(ItemWords.breakEven(page().held(6).breakEven(1_836_735L).build())));
		assertEquals("Breaks even at 14.95M", text(ItemWords.breakEven(page().held(1).breakEven(14_948_980L).build())));
		assertEquals("Breaks even at 14.95M", text(ItemWords.breakEven(page().held(1).breakEven(14_950_000L).build())));
		assertEquals("Breaks even at 115", text(ItemWords.breakEven(page().held(9).breakEven(115L).build())));
	}

	@Test
	public void anOldPriceIsNotNow()
	{
		ItemPageSnapshot s = page().limit(70).held(6).ifSoldNow(-498_000L).build();
		assertEquals("Wiki now", ItemWords.now(4151, quote(2 * MIN), false, NOW).getName());
		assertEquals("if sold now -498K", text(ItemWords.gain(s, quote(2 * MIN), NOW)));
		assertEquals("Flip a full limit of 70est +1.18M", text(ItemWords.plan(s, quote(2 * MIN), NOW)));

		assertEquals("Wiki price", ItemWords.now(4151, quote(540 * MIN), false, NOW).getName());
		assertEquals("at the old price -498K", text(ItemWords.gain(s, quote(540 * MIN), NOW)));
		assertNull(ItemWords.plan(s, quote(540 * MIN), NOW));
	}

	@Test
	public void theLimit()
	{
		assertEquals("limit 70", ItemWords.limit(page().limit(70).build(), NOW));
		assertEquals("limit unknown", ItemWords.limit(page().build(), NOW));
		assertEquals("60 of 70 left, resets 40m", ItemWords.limit(page().limit(70).limitUsed(10).limitResetAt(NOW + 40 * MIN).build(), NOW));
		assertEquals("no room for \"of 18K\"", "9.6K left, resets 2h30", ItemWords.limit(page().limit(18_000).limitUsed(8_400).limitResetAt(NOW + 150 * MIN).build(), NOW));
		assertEquals("limit hit, resets 40m", ItemWords.limit(page().limit(70).limitUsed(70).limitResetAt(NOW + 40 * MIN).build(), NOW));
		assertEquals("its window ended", "limit 70", ItemWords.limit(page().limit(70).limitUsed(70).limitResetAt(NOW - 1).build(), NOW));
	}

	/** Parts of one offer are one mark, at their average price; other sides, times and what is out of the range are not mixed in. */
	@Test
	public void theChartMarksTradesOnce()
	{
		long day = 24 * 60 * MIN;
		List<long[]> marks = ItemChart.marks(Arrays.asList(new ChartFill(NOW - 5 * MIN, 100, true, 1), new ChartFill(NOW - 9 * MIN, 200, true, 3),
			new ChartFill(NOW - 9 * MIN, 300, false, 1), new ChartFill(NOW - day / 2, 90, true, 2), new ChartFill(NOW - 2 * day, 80, true, 2)), NOW, day);
		assertEquals(3, marks.size());
		assertArrayEquals(new long[]{NOW - 8 * MIN, 175, 1}, marks.get(0));
		assertArrayEquals(new long[]{NOW - 9 * MIN, 300, 0}, marks.get(1));
		assertArrayEquals(new long[]{NOW - day / 2, 90, 1}, marks.get(2));
	}
}
