package com.flippingutilities.jobs;

import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.ui.widgets.SlotActivityTimer;
import com.flippingutilities.utilities.SlotState;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class SlotSenderJobTest
{
	/**
	 * The tracked offers are saved with the account and belong to the client thread: building what is sent must fill
	 * the live price, amount spent and timer info into a copy, never into the saved offer.
	 */
	@Test
	public void buildingTheSlotsNeverChangesTheTrackedOffers()
	{
		OfferEvent tracked = new OfferEvent();
		tracked.setSlot(0);
		tracked.setItemId(4151);
		tracked.setBuy(true);
		tracked.setState(GrandExchangeOfferState.BUYING);
		tracked.setCurrentQuantityInTrade(2);
		tracked.setTotalQuantityInTrade(10);
		tracked.setPrice(1_375_000);
		//saved earlier; the slot has since spent more
		tracked.setListedPrice(1_400_000);
		tracked.setSpent(2_700_000);
		tracked.setTime(Instant.parse("2026-12-20T10:00:00Z"));
		OfferEvent before = tracked.clone();
		Map<Integer, OfferEvent> lastOffers = new HashMap<>();
		lastOffers.put(0, tracked);

		SlotActivityTimer timer = new SlotActivityTimer(null, null, 0);
		timer.offerOccurredAtUnknownTime = false;
		timer.tradeStartTime = Instant.parse("2026-12-20T09:00:00Z");

		GrandExchangeOffer[] offers = new GrandExchangeOffer[8];
		offers[0] = offer(GrandExchangeOfferState.BUYING, 4151, 2, 10, 1_400_000, 2_750_000);
		for (int i = 1; i < offers.length; i++)
		{
			offers[i] = offer(GrandExchangeOfferState.EMPTY, 0, 0, 0, 0, 0);
		}

		List<SlotState> slots = SlotSenderJob.currentSlots(offers, lastOffers, Collections.singletonList(timer));

		assertEquals(8, slots.size());
		SlotState slot = slots.get(0);
		assertEquals(Integer.valueOf(4151), slot.getItemId());
		assertEquals("the live amount spent is sent", Long.valueOf(2_750_000L), slot.getFilledPrice());
		assertEquals(Long.valueOf(1_400_000L), slot.getOfferPrice());
		assertNotNull("the timer's start time is sent", slot.getOfferCreationTime());
		assertNull(slots.get(1).getItemId());

		assertSame(tracked, lastOffers.get(0));
		assertEquals("the saved offer's amount spent was changed", before.getSpent(), tracked.getSpent());
		assertEquals(before.getListedPrice(), tracked.getListedPrice());
		assertEquals(before.isBeforeLogin(), tracked.isBeforeLogin());
		assertNull("the saved offer's trade start was changed", tracked.getTradeStartedAt());
	}

	@Test
	public void backoffDoublesAfterEachFailureUpToTheCapAndResetsOnSuccess()
	{
		SlotSenderJob.Backoff backoff = new SlotSenderJob.Backoff(10_000, 300_000);
		assertTrue(backoff.ready(0));

		backoff.failure(1_000);
		assertEquals(20_000, backoff.delayMs());
		assertFalse(backoff.ready(20_999));
		assertTrue(backoff.ready(21_000));

		backoff.failure(21_000);
		assertEquals(40_000, backoff.delayMs());
		for (int i = 0; i < 40; i++)
		{
			backoff.failure(21_000);
		}
		assertEquals("capped", 300_000, backoff.delayMs());
		assertFalse(backoff.ready(320_999));
		assertTrue(backoff.ready(321_000));

		backoff.success();
		assertEquals(0, backoff.delayMs());
		assertTrue(backoff.ready(21_000));
	}

	private static GrandExchangeOffer offer(GrandExchangeOfferState state, int itemId, int sold, int total, long price,
		long spent)
	{
		return new GrandExchangeOffer()
		{
			@Override
			public int getQuantitySold()
			{
				return sold;
			}

			@Override
			public int getItemId()
			{
				return itemId;
			}

			@Override
			public int getTotalQuantity()
			{
				return total;
			}

			@Override
			public long getPrice()
			{
				return price;
			}

			@Override
			public long getSpent()
			{
				return spent;
			}

			@Override
			public GrandExchangeOfferState getState()
			{
				return state;
			}
		};
	}
}
