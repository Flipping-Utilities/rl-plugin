package com.flippingutilities.v2.live;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/** What an offer makes, for the sidebar and the game's slots alike ({@link SnapshotBuilder#slot}). */
public class SlotFiguresTest
{
	private static final long NOW = 1_780_000_000_000L;
	private static final int ITEM = 4151;
	private static final MarketPrices.Window HOUR = new MarketPrices.Window(1_100L, 50, 1_000L, 50);
	private static final MarketPrices PRICES = new MarketPrices(ITEM, 1_200, NOW / 1000, 1_000, NOW / 1000, HOUR, null, null);

	private static SnapshotBuilder.SlotInput.SlotInputBuilder offer(boolean buy, long filled, long total, long price)
	{
		return SnapshotBuilder.SlotInput.builder().itemId(ITEM).itemName("Item").buy(buy).phase(SlotView.Phase.ACTIVE).filledQty(filled)
			.totalQty(total).listedPrice(price).spent(filled * price);
	}

	private static SlotView slot(SnapshotBuilder.SlotInput in, MarketPrices m, SaleResult soFar, List<OpenLot> lots)
	{
		return SnapshotBuilder.slot(in, m, soFar, lots, false, SnapshotBuilder.Settings.builder().build(), NOW);
	}

	private static OpenLot lot(long qty, Long cost)
	{
		return new OpenLot("t", NOW, qty, qty, cost);
	}

	@Test
	public void aLotAtAnUnknownPriceIsNotFree()
	{
		List<OpenLot> lots = Arrays.asList(lot(1, 900L), lot(1, null));
		SlotView v = slot(offer(false, 0, 2, 1_200).build(), PRICES, null, lots);
		assertNull(v.getProfitIfFilled());
		assertEquals(SnapshotBuilder.COST_UNKNOWN, v.getProfitUnknownReason());
		assertEquals("the oldest one's cost is known", Long.valueOf(LiveTax.netUnit(ITEM, 1_200, NOW) - 900),
			slot(offer(false, 0, 1, 1_200).build(), PRICES, null, lots).getProfitIfFilled());
		assertEquals(SnapshotBuilder.MISSING_BUY,
			slot(offer(false, 0, 2, 1_200).build(), PRICES, null, Collections.singletonList(lot(1, 900L))).getProfitUnknownReason());
	}

	@Test
	public void aCancelledOfferCountsWhatTraded()
	{
		SaleResult sold = new SaleResult("a", ITEM, "t", 2, 1_800, 2_400, 48, 552, 0, 0, false, NOW, NOW, true);
		SlotView sale = slot(offer(false, 2, 5, 1_200).phase(SlotView.Phase.DONE).build(), PRICES, sold, Collections.singletonList(lot(3, 2_700L)));
		assertEquals("not the three that came back", Long.valueOf(552), sale.getProfitIfFilled());
		SlotView buy = slot(offer(true, 2, 5, 1_000).phase(SlotView.Phase.DONE).build(), PRICES, null, null);
		assertEquals(Long.valueOf(2 * LiveTax.netUnit(ITEM, 1_100, NOW) - 2_000), buy.getProfitIfFilled());
		SlotView nothing = slot(offer(true, 0, 5, 1_000).phase(SlotView.Phase.DONE).build(), PRICES, null, null);
		assertNull(nothing.getProfitIfFilled());
		assertNull(nothing.getProfitUnknownReason());
	}

	@Test
	public void aBuyNamesThePriceItsEstimateUses()
	{
		SlotView v = slot(offer(true, 0, 1, 1_000).build(), PRICES, null, null);
		assertEquals("the hour's average, not the latest", Long.valueOf(1_100), v.getResalePrice());
		assertEquals(Long.valueOf(LiveTax.netUnit(ITEM, 1_100, NOW) - 1_000), v.getProfitIfFilled());
		assertEquals(SnapshotBuilder.NO_PRICE, slot(offer(true, 0, 1, 1_000).build(), null, null, null).getProfitUnknownReason());
	}

	@Test
	public void aSaleOfABuyAtAnUnknownPriceSaysWhy()
	{
		assertEquals(SnapshotBuilder.COST_UNKNOWN, new SaleResult("a", ITEM, "t", 0, 0, 0, 0, 0, 2, 2_400, true, null, NOW, true).unknownReason());
		assertEquals(SnapshotBuilder.MISSING_BUY, new SaleResult("a", ITEM, "t", 0, 0, 0, 0, 0, 2, 2_400, false, null, NOW, true).unknownReason());
	}
}
