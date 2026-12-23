package com.flippingutilities.jobs;

import com.flippingutilities.utilities.SlotState;
import com.flippingutilities.v2.live.TrackedSlot;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class SlotSenderJobTest
{
	static final long PLACED = 1_797_000_000_000L;
	static final long LAST_FILL = PLACED + 600_000L;

	static TrackedSlot tracked(int slot, int itemId, boolean buy, long filled, long total, GrandExchangeOfferState state,
		Long createdAt, Long lastFill)
	{
		return TrackedSlot.builder().index(slot).id("t" + slot).itemId(itemId).buy(buy).totalQty(total).listedPrice(1_400_000)
			.createdAt(createdAt).firstSeenAt(PLACED).filledQty(filled).spent(filled * 1_300_000).state(state)
			.lastActivityAt(lastFill).build();
	}

	/**
	 * What client.getGrandExchangeOffers() shows is sent; the tracker adds when the order was placed and last filled,
	 * only when its order is the one in the slot (an order collected on mobile, or one it hasn't caught up with, gets
	 * no times).
	 */
	@Test
	public void theTrackerAddsItsTimesOnlyForTheOrderInTheSlot()
	{
		GrandExchangeOffer[] offers = new GrandExchangeOffer[8];
		offers[0] = offer(GrandExchangeOfferState.BUYING, 4151, 2, 10, 1_400_000, 2_750_000);
		offers[1] = offer(GrandExchangeOfferState.SELLING, 11802, 1, 3, 15_000_000, 15_000_000);
		offers[2] = offer(GrandExchangeOfferState.BUYING, 561, 5, 100, 100, 500);
		for (int i = 3; i < offers.length; i++)
		{
			offers[i] = offer(GrandExchangeOfferState.EMPTY, 0, 0, 0, 0, 0);
		}
		List<TrackedSlot> slots = Arrays.asList(
			tracked(0, 4151, true, 2, 10, GrandExchangeOfferState.BUYING, PLACED, LAST_FILL),
			// the tracker knew an earlier order in slot 1 (collected elsewhere since)
			tracked(1, 4151, true, 10, 10, GrandExchangeOfferState.BOUGHT, PLACED, LAST_FILL),
			// first seen at login: placed at an unknown time, last filled while logged out
			tracked(2, 561, true, 5, 100, GrandExchangeOfferState.BUYING, null, null),
			null, null, null, null, null);

		List<SlotState> sent = SlotSenderJob.currentSlots(offers, slots);

		assertEquals(8, sent.size());
		SlotState s0 = sent.get(0);
		assertEquals(Integer.valueOf(4151), s0.getItemId());
		assertEquals("the live amount spent is sent", Long.valueOf(2_750_000L), s0.getFilledPrice());
		assertEquals(Long.valueOf(1_400_000L), s0.getOfferPrice());
		assertEquals("ACTIVE", s0.getState());
		assertEquals(PLACED, s0.getOfferCreationTime().getTime());
		assertEquals(LAST_FILL, s0.getLastFilledTime().getTime());

		SlotState s1 = sent.get(1);
		assertEquals(Integer.valueOf(11802), s1.getItemId());
		assertNull(s1.getOfferCreationTime());
		assertNull(s1.getLastFilledTime());

		assertNull(sent.get(2).getOfferCreationTime());
		assertNull(sent.get(2).getLastFilledTime());
		assertNull(sent.get(3).getItemId());
	}

	@Test
	public void withoutATrackerTheClientsSlotsAreSent()
	{
		GrandExchangeOffer[] offers = new GrandExchangeOffer[8];
		for (int i = 0; i < offers.length; i++)
		{
			offers[i] = offer(GrandExchangeOfferState.EMPTY, 0, 0, 0, 0, 0);
		}
		offers[4] = offer(GrandExchangeOfferState.SOLD, 11802, 3, 3, 15_000_000, 45_000_000);
		List<SlotState> sent = SlotSenderJob.currentSlots(offers, Collections.emptyList());
		assertEquals("FILLED", sent.get(4).getState());
		assertEquals(Integer.valueOf(3), sent.get(4).getFilledQty());
		assertEquals(Boolean.FALSE, sent.get(4).getIsBuyOffer());
		assertNull(sent.get(4).getLastFilledTime());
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
