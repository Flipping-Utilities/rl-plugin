package com.flippingutilities.v2.ingame;

import com.flippingutilities.model.Option;
import com.flippingutilities.utilities.InvalidOptionException;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.live.SnapshotBuilder;
import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.assertEquals;

/** The 1.x OptionHandler precision cases, now on {@link ChipResolver} (which hotkeys and chips share). */
public class LongPriceOptionTest
{
	static final int WHIP = 4151;
	static final ChipResolver.Settings SETTINGS = ChipResolver.Settings.builder().build();

	static LiveSnapshot snapshotWithHigh(long high)
	{
		MarketPrices m = W11Fixtures.market(WHIP, 1, high, 60, 1000);
		return SnapshotBuilder.build(1, W11Fixtures.NOW, SnapshotBuilder.Inputs.builder()
			.market(Collections.singletonMap(WHIP, m)).build());
	}

	static OfferContext ctx(long coins, long price)
	{
		return OfferContext.builder().itemId(WHIP).itemName("Abyssal whip").buy(true).price(price).coins(coins)
			.nowMs(W11Fixtures.NOW).build();
	}

	static long value(long high, String modifier, boolean quantity) throws InvalidOptionException
	{
		return ChipResolver.value(snapshotWithHigh(high), ctx(0, 0), SETTINGS, Option.WIKI_BUY, modifier, quantity);
	}

	@Test
	public void priceHotkeysKeepSingleCoinPrecisionAboveIntRange() throws Exception
	{
		assertEquals(3_000_000_002L, value(3_000_000_001L, "+1", false));
		assertEquals(3_000_000_000L, value(3_000_000_001L, "-1", false));
		assertEquals(3_150_000_001L, value(3_000_000_001L, "*1.05", false));
	}

	@Test(expected = InvalidOptionException.class)
	public void quantityHotkeysRejectAmountsAboveTheStackLimit() throws Exception
	{
		value(3_000_000_001L, "+0", true);
	}

	@Test(expected = InvalidOptionException.class)
	public void priceModifierOverflowIsReportedInsteadOfClamped() throws Exception
	{
		value(Long.MAX_VALUE, "+1", false);
	}

	@Test
	public void cashStackQuantityRoundsDownUsingTheSetupPrice() throws Exception
	{
		assertEquals(3L, ChipResolver.value(snapshotWithHigh(1), ctx(1_000, 300), SETTINGS, Option.CASHSTACK, "+0", true));
	}

	@Test
	public void cashStackQuantitySupportsSetupPricesAboveIntRange() throws Exception
	{
		assertEquals(0L, ChipResolver.value(snapshotWithHigh(1), ctx(Integer.MAX_VALUE, 3_000_000_001L), SETTINGS, Option.CASHSTACK, "+0", true));
	}

	@Test(expected = InvalidOptionException.class)
	public void cashStackQuantityRejectsAnUnavailableSetupPrice() throws Exception
	{
		ChipResolver.value(snapshotWithHigh(1), ctx(1_000, 0), SETTINGS, Option.CASHSTACK, "+0", true);
	}
}
