package com.flippingutilities.model;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.Utils;
import com.google.gson.Gson;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import java.time.Instant;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

/**
 * Edge cases of a GE order's identity (its trade id) and of the exact spend, found while auditing the sync
 * foundations for v2: restarts, slot reuse, cancels, offline fills and orders replaced outside RuneLite.
 * Tests named knownLimitation* pin down behaviour that is wrong but can't be fixed from the snapshots alone.
 */
@Category(SlowTests.class)
public class TradeIdentityAuditTest
{
	private static final Instant T = Instant.parse("2026-11-01T12:00:00Z");

	private static HistoryManager roundTrip(HistoryManager history)
	{
		Gson gson = new Gson();
		return gson.fromJson(gson.toJson(history), HistoryManager.class);
	}

	@Test
	public void theIdSurvivesARestartBetweenFills()
	{
		HistoryManager history = new HistoryManager();
		OfferEvent first = Utils.offer(true, 5, 100, T, 2, GrandExchangeOfferState.BUYING, 20);
		history.updateHistory(first);

		//the client restarts: history is saved and loaded again, then the order fills further
		HistoryManager reloaded = roundTrip(history);
		reloaded.updateHistory(Utils.offer(true, 20, 100, T.plusSeconds(3600), 2, GrandExchangeOfferState.BOUGHT, 20));

		assertEquals(1, reloaded.getCompressedOfferEvents().size());
		assertEquals(first.getUuid(), reloaded.getCompressedOfferEvents().get(0).getUuid());
	}

	@Test
	public void aCancelledOrderIsNotContinuedByTheNextOrderInItsSlot()
	{
		HistoryManager history = new HistoryManager();
		OfferEvent cancelled = Utils.offer(true, 5, 100, T, 2, GrandExchangeOfferState.CANCELLED_BUY, 20);
		history.updateHistory(cancelled);
		//same item, side, slot and size, and more filled: it would pass canContinueTradeOf, but a complete
		//(cancelled) order ends the slot's history
		OfferEvent next = Utils.offer(true, 8, 100, T.plusSeconds(60), 2, GrandExchangeOfferState.BUYING, 20);
		history.updateHistory(next);

		assertEquals(2, history.getCompressedOfferEvents().size());
		assertNotEquals(cancelled.getUuid(), next.getUuid());
	}

	@Test
	public void ordersInOtherSlotsKeepTheirOwnIds()
	{
		HistoryManager history = new HistoryManager();
		OfferEvent slot1 = Utils.offer(true, 5, 100, T, 1, GrandExchangeOfferState.BUYING, 20);
		OfferEvent slot2 = Utils.offer(true, 5, 100, T, 2, GrandExchangeOfferState.BUYING, 20);
		history.updateHistory(slot1);
		history.updateHistory(slot2);
		OfferEvent slot1Later = Utils.offer(true, 9, 100, T.plusSeconds(5), 1, GrandExchangeOfferState.BUYING, 20);
		history.updateHistory(slot1Later);

		assertEquals(2, history.getCompressedOfferEvents().size());
		assertEquals(slot1.getUuid(), slot1Later.getUuid());
		assertTrue(history.getCompressedOfferEvents().contains(slot2));
	}

	@Test
	public void manuallyAddedGeHistoryOffersNeverTakeOverAnId()
	{
		HistoryManager history = new HistoryManager();
		OfferEvent live = Utils.offer(true, 5, 100, T, 2, GrandExchangeOfferState.BUYING, 20);
		history.updateHistory(live);
		//offers added from the GE history tab have slot -1 and are appended as is
		OfferEvent manual = Utils.offer(true, 20, 100, T.plusSeconds(60), -1, GrandExchangeOfferState.BOUGHT, 20);
		history.updateHistory(manual);

		assertEquals(2, history.getCompressedOfferEvents().size());
		assertNotEquals(live.getUuid(), manual.getUuid());
	}

	/**
	 * Order A (100 @ 100gp) fills 5 while RuneLite runs, is cancelled on mobile and replaced by order B, also 100
	 * items, which fills 10 before the next RuneLite login. The snapshots can't tell the two orders apart: B takes
	 * A's id and A's 5 fills are dropped. The v2 ledger must not lose them (keep A as its own trade unless the
	 * listed price and spend prove continuity, and flag it for review).
	 */
	@Test
	public void knownLimitation_anOrderReplacedOutsideRuneLiteWithTheSameSizeMergesIntoTheOldOne()
	{
		HistoryManager history = new HistoryManager();
		OfferEvent orderA = Utils.offer(true, 5, 100, T, 2, GrandExchangeOfferState.BUYING, 100);
		history.updateHistory(orderA);
		OfferEvent orderB = Utils.offer(true, 10, 90, T.plusSeconds(86400), 2, GrandExchangeOfferState.BUYING, 100);
		orderB.setBeforeLogin(true);
		history.updateHistory(orderB);

		List<OfferEvent> stored = history.getCompressedOfferEvents();
		assertEquals("order A's fills are dropped", 1, stored.size());
		assertEquals("order B continues order A's trade", orderA.getUuid(), orderB.getUuid());
		assertEquals(10, stored.get(0).getCurrentQuantityInTrade());
	}

	/**
	 * When a smaller replacement can't be the same order, the old order's snapshot is still dropped (pre-existing
	 * heuristic): its fills disappear locally although the site keeps the trade that was already pushed.
	 */
	@Test
	public void knownLimitation_anInconsistentReplacementStillDropsTheOldSnapshot()
	{
		HistoryManager history = new HistoryManager();
		OfferEvent old = Utils.offer(true, 5, 100, T, 2, GrandExchangeOfferState.BUYING, 100);
		history.updateHistory(old);
		OfferEvent replacement = Utils.offer(true, 2, 100, T.plusSeconds(600), 2, GrandExchangeOfferState.BUYING, 50);
		history.updateHistory(replacement);

		assertEquals(1, history.getCompressedOfferEvents().size());
		assertSame(replacement, history.getCompressedOfferEvents().get(0));
		assertNotEquals(old.getUuid(), replacement.getUuid());
	}

	@Test
	public void ticksToFirstFillIsUnknownWhenTheFirstFillHappenedWhileLoggedOut()
	{
		//the order's first observed fill arrived at login: tSFO is a difference of tick counters from two sessions
		OfferEvent offline = Utils.offer(true, 1, 100, T, 2, GrandExchangeOfferState.BOUGHT, 500, 1, 1);
		offline.setBeforeLogin(true);
		assertEquals(OfferEvent.UNKNOWN_TICKS, offline.getTicksToFirstFill());
		assertTrue("legacy margin check detection (tSFO) is unchanged, so this is still a legacy margin check", offline.isMarginCheck());
	}

	@Test
	public void ticksToFirstFillStaysUnknownForLaterFillsOfAnOfflineFilledOrder()
	{
		HistoryManager history = new HistoryManager();
		OfferEvent offline = Utils.offer(true, 3, 100, T, 2, GrandExchangeOfferState.BUYING, 500, 7, 10);
		offline.setBeforeLogin(true);
		history.updateHistory(offline);
		OfferEvent live = Utils.offer(true, 10, 100, T.plusSeconds(30), 2, GrandExchangeOfferState.BOUGHT, 550, 57, 10);
		history.updateHistory(live);

		assertEquals(offline.getUuid(), live.getUuid());
		assertEquals(OfferEvent.UNKNOWN_TICKS, live.getTicksToFirstFill());
	}

	@Test
	public void ticksToFirstFillObservedLiveSurvivesALaterOfflineSnapshot()
	{
		HistoryManager history = new HistoryManager();
		OfferEvent live = Utils.offer(true, 3, 100, T, 2, GrandExchangeOfferState.BUYING, 500, 4, 10);
		history.updateHistory(live);
		//same tSFO by coincidence: the override must still be kept, as the offline snapshot's own ticks are unknown
		OfferEvent offline = Utils.offer(true, 10, 100, T.plusSeconds(3600), 2, GrandExchangeOfferState.BOUGHT, 20, 4, 10);
		offline.setBeforeLogin(true);
		history.updateHistory(offline);

		assertEquals(4, offline.getTicksToFirstFill());
	}

	@Test
	public void ticksToFirstFillSurvivesARestart()
	{
		HistoryManager history = new HistoryManager();
		history.updateHistory(Utils.offer(false, 1, 100, T, 0, GrandExchangeOfferState.SELLING, 10, 3, 10));
		history.updateHistory(Utils.offer(false, 4, 100, T.plusSeconds(60), 0, GrandExchangeOfferState.SELLING, 110, 103, 10));
		HistoryManager reloaded = roundTrip(history);
		reloaded.updateHistory(Utils.offer(false, 10, 100, T.plusSeconds(90), 0, GrandExchangeOfferState.SOLD, 160, 153, 10));

		assertEquals(3, reloaded.getCompressedOfferEvents().get(0).getTicksToFirstFill());
	}

	/**
	 * RuneLite's GrandExchangeOffer.getSpent() is a long (gross gp before tax). The exact spend is stored as a
	 * double average per item, which must give the spend back exactly for any realistic order.
	 */
	@Test
	public void exactSpentRoundTripsThroughTheStoredAverage()
	{
		Random random = new Random(42);
		long[][] edge = {
			{Integer.MAX_VALUE, 3}, {Integer.MAX_VALUE - 1L, 2_147_483_646L}, {2_147_483_647L, 7},
			{1, 3}, {22_000_000_001L, 11}, {(1L << 40) + 1, 1_000_003}, {(1L << 52) - 3, 13},
		};
		for (long[] c : edge)
		{
			assertSpentRoundTrips(c[0], (int) c[1]);
		}
		for (int i = 0; i < 200_000; i++)
		{
			int qty = 1 + random.nextInt(i % 2 == 0 ? 30_000 : Integer.MAX_VALUE - 1);
			long unit = 1 + (long) (random.nextDouble() * (i % 3 == 0 ? 3_000_000_000L : 50_000));
			long spent = Math.min(Long.MAX_VALUE / 4, unit * (long) Math.min(qty, 1000) + random.nextInt(qty));
			assertSpentRoundTrips(spent, qty);
		}
	}

	private static void assertSpentRoundTrips(long spent, int qty)
	{
		OfferEvent o = Utils.offer(true, qty, 0, T, 1, GrandExchangeOfferState.BOUGHT, qty);
		o.setPrice(spent / qty);
		o.setExactPreTaxPrice(OfferEvent.exactAveragePrice(spent, qty));
		OfferEvent loaded = new Gson().fromJson(new Gson().toJson(o), OfferEvent.class);
		assertEquals("spent " + spent + " qty " + qty, spent, loaded.getExactSpent());
	}
}
