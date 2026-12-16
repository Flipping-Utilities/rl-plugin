package com.flippingutilities.flips;

import com.flippingutilities.Utils;
import com.flippingutilities.model.HistoryManager;
import com.flippingutilities.model.OfferEvent;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class ItemFlipStatsTest
{
	private static final Instant T = Instant.parse("2026-01-01T00:00:00Z");

	private static List<OfferEvent> history()
	{
		List<OfferEvent> offers = new ArrayList<>();
		offers.add(Utils.offer(false, 5, 200, T, 0, GrandExchangeOfferState.SOLD, 5));
		offers.add(Utils.offer(true, 5, 150, T.plusSeconds(10), 1, GrandExchangeOfferState.BOUGHT, 5));
		offers.add(Utils.offer(false, 5, 210, T.plusSeconds(20), 2, GrandExchangeOfferState.SOLD, 5));
		offers.add(Utils.offer(true, 8, 100, T.plusSeconds(30), 3, GrandExchangeOfferState.BOUGHT, 8));
		offers.add(Utils.offer(false, 3, 130, T.plusSeconds(40), 4, GrandExchangeOfferState.SOLD, 3));
		return offers;
	}

	@Test
	public void legacyIsTheOldCalculationOverTheInterval()
	{
		List<OfferEvent> offers = history();
		Instant start = T.plusSeconds(5);
		ItemFlipStats stats = ItemFlipStats.compute(FlipAlgorithm.LEGACY, null, offers, start);

		List<OfferEvent> interval = new ArrayList<>();
		offers.stream().filter(o -> o.getTime().isAfter(start)).forEach(interval::add);
		assertEquals(HistoryManager.getProfit(interval), stats.getProfit());
		assertEquals(HistoryManager.getValueOfMatchedOffers(interval, true), stats.getExpense());
		assertEquals(HistoryManager.countFlipQuantity(interval), stats.getQuantity());
		assertEquals(HistoryManager.getFlips(interval), stats.getFlips());
	}

	@Test
	public void fifoV2UsesTheWholeHistoryAndFiltersByCloseTime()
	{
		ItemFlipStats stats = ItemFlipStats.compute(FlipAlgorithm.FIFO_V2, null, history(), T.plusSeconds(5));
		//the first sell has no earlier buy (unmatched, and before the interval anyway).
		//sell 2 (5 @ 210, tax 4 ea) funded by buy 1 (5 @ 150): 1050 - 20 - 750 = 280
		//sell 3 (3 @ 130, tax 2 ea) funded by 3 of buy 2 (@ 100): 390 - 6 - 300 = 84
		assertEquals(364, stats.getProfit());
		assertEquals(1050, stats.getExpense());
		assertEquals(8, stats.getQuantity());
		assertEquals(2, stats.getFlips().size());
	}

	@Test
	public void excludedOffersAreIgnored()
	{
		List<OfferEvent> offers = history();
		offers.get(1).setExcluded(true);
		ItemFlipStats stats = ItemFlipStats.compute(FlipAlgorithm.FIFO_V2, null, offers, T.minusSeconds(1));
		//only sell 3 is funded now (by buy 2)
		assertEquals(84, stats.getProfit());
	}

	@Test
	public void hybridKeepsLegacyBeforeTheCutover()
	{
		List<OfferEvent> offers = history();
		Instant cutover = T.plusSeconds(25);
		ItemFlipStats stats = ItemFlipStats.compute(FlipAlgorithm.HYBRID, cutover, offers, T.minusSeconds(1));

		List<OfferEvent> before = new ArrayList<>(offers.subList(0, 3));
		long legacyProfit = HistoryManager.getProfit(before);
		//after the cutover only sell 3 closes: 84
		assertEquals(legacyProfit + 84, stats.getProfit());
	}
}
