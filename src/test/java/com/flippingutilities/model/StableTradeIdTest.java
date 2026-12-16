package com.flippingutilities.model;

import com.flippingutilities.Utils;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

/**
 * Every fill snapshot of one GE order must keep the order's id (the sync contract's trade id).
 */
public class StableTradeIdTest
{
	private static final Instant T = Instant.parse("2026-11-01T12:00:00Z");

	@Test
	public void laterSnapshotsOfAnOrderKeepTheFirstSnapshotsId()
	{
		HistoryManager history = new HistoryManager();
		OfferEvent first = Utils.offer(true, 5, 100, T, 2, GrandExchangeOfferState.BUYING, 20);
		first.setTradeStartedAt(T.minusSeconds(30));
		history.updateHistory(first);
		String id = first.getUuid();

		history.updateHistory(Utils.offer(true, 12, 100, T.plusSeconds(10), 2, GrandExchangeOfferState.BUYING, 20));
		history.updateHistory(Utils.offer(true, 20, 100, T.plusSeconds(20), 2, GrandExchangeOfferState.BOUGHT, 20));

		assertEquals(1, history.getCompressedOfferEvents().size());
		OfferEvent stored = history.getCompressedOfferEvents().get(0);
		assertEquals(id, stored.getUuid());
		assertEquals(20, stored.getCurrentQuantityInTrade());
		assertEquals(T.minusSeconds(30), stored.getCreatedAt());
	}

	@Test
	public void createdAtFallsBackToFirstSeenAndTicksToFirstFillIsKept()
	{
		HistoryManager history = new HistoryManager();
		OfferEvent first = Utils.offer(false, 1, 100, T, 0, GrandExchangeOfferState.SELLING, 0, 3, 10);
		history.updateHistory(first);
		history.updateHistory(Utils.offer(false, 10, 100, T.plusSeconds(60), 0, GrandExchangeOfferState.SOLD, 100, 103, 10));

		OfferEvent stored = history.getCompressedOfferEvents().get(0);
		assertEquals(first.getUuid(), stored.getUuid());
		assertEquals(T, stored.getCreatedAt());
		assertEquals(3, stored.getTicksToFirstFill());
		assertEquals(103, stored.getTicksSinceFirstOffer());
	}

	@Test
	public void aNewOrderInTheSameSlotGetsANewId()
	{
		HistoryManager history = new HistoryManager();
		history.updateHistory(Utils.offer(true, 20, 100, T, 2, GrandExchangeOfferState.BOUGHT, 20));
		history.updateHistory(Utils.offer(true, 3, 101, T.plusSeconds(60), 2, GrandExchangeOfferState.BUYING, 20));

		Set<String> ids = history.getCompressedOfferEvents().stream().map(OfferEvent::getUuid).collect(Collectors.toSet());
		assertEquals(2, ids.size());
	}

	@Test
	public void anInconsistentReplacementDoesNotInheritTheId()
	{
		//the old heuristic treats an incomplete offer in the same slot as the same order, even when it was cancelled
		//and replaced outside RuneLite. A smaller order cannot be the same one, so it keeps its own id.
		HistoryManager history = new HistoryManager();
		OfferEvent old = Utils.offer(true, 5, 100, T, 2, GrandExchangeOfferState.BUYING, 100);
		history.updateHistory(old);
		history.updateHistory(Utils.offer(true, 2, 100, T.plusSeconds(600), 2, GrandExchangeOfferState.BUYING, 50));

		assertEquals(1, history.getCompressedOfferEvents().size());
		assertNotEquals(old.getUuid(), history.getCompressedOfferEvents().get(0).getUuid());
	}

	@Test
	public void userEditsSurviveNewFills()
	{
		HistoryManager history = new HistoryManager();
		OfferEvent first = Utils.offer(true, 5, 100, T, 2, GrandExchangeOfferState.BUYING, 20);
		first.setNote("for my bank");
		first.setExcluded(true);
		first.setModifiedAt(123L);
		first.setRev(7L);
		history.updateHistory(first);
		history.updateHistory(Utils.offer(true, 20, 100, T.plusSeconds(20), 2, GrandExchangeOfferState.BOUGHT, 20));

		OfferEvent stored = history.getCompressedOfferEvents().get(0);
		assertEquals("for my bank", stored.getNote());
		assertTrue(stored.isExcluded());
		assertEquals(Long.valueOf(123L), stored.getModifiedAt());
		assertEquals(Long.valueOf(7L), stored.getRev());
	}

	@Test
	public void recipePartialOffersReferencingAnOrderResolveToItsLatestSnapshot()
	{
		HistoryManager history = new HistoryManager();
		OfferEvent first = Utils.offer(true, 5, 100, T, 2, GrandExchangeOfferState.BUYING, 20);
		history.updateHistory(first);
		PartialOffer partial = new PartialOffer(first.getUuid(), 3);

		history.updateHistory(Utils.offer(true, 20, 100, T.plusSeconds(20), 2, GrandExchangeOfferState.BOUGHT, 20));

		Map<String, OfferEvent> byId = new HashMap<>();
		history.getCompressedOfferEvents().forEach(o -> byId.put(o.getUuid(), o));
		partial.hydrateOffer(byId);
		assertNotNull("partial offer must not dangle after new fills", partial.getOffer());
		assertEquals(17, partial.toRemainingOfferEvent().getCurrentQuantityInTrade());

		Map<String, PartialOffer> partials = new HashMap<>();
		partials.put(partial.getOfferUuid(), partial);
		List<OfferEvent> adjusted = HistoryManager.getPartialOfferAdjustedView(history.getCompressedOfferEvents(), partials);
		assertEquals(17, adjusted.get(0).getCurrentQuantityInTrade());
	}

	@Test
	public void cloneKeepsSyncFields()
	{
		OfferEvent offer = Utils.offer(true, 5, 100, T, 2, GrandExchangeOfferState.BUYING, 20);
		offer.setNote("n");
		offer.setExcluded(true);
		offer.setDeleted(true);
		offer.setFirstSeenAt(5L);
		offer.setTicksToFirstFillOverride(1);
		offer.setModifiedAt(9L);
		offer.setSource("site");
		offer.setRev(3L);
		OfferEvent copy = offer.clone();
		assertEquals("n", copy.getNote());
		assertTrue(copy.isExcluded());
		assertTrue(copy.isDeleted());
		assertEquals(Long.valueOf(5L), copy.getFirstSeenAt());
		assertEquals(1, copy.getTicksToFirstFill());
		assertEquals(Long.valueOf(9L), copy.getModifiedAt());
		assertEquals("site", copy.getSource());
		assertEquals(Long.valueOf(3L), copy.getRev());
	}

	@Test
	public void exactSpentUsesTheExactAverage()
	{
		OfferEvent offer = Utils.offer(true, 5, 4, T, 2, GrandExchangeOfferState.BOUGHT, 5);
		offer.setExactPreTaxPrice(OfferEvent.exactAveragePrice(22, 5));
		assertEquals(22, offer.getExactSpent());
		offer.setExactPreTaxPrice(null);
		assertEquals(20, offer.getExactSpent());
	}
}
