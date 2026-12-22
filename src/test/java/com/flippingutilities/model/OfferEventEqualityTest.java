package com.flippingutilities.model;

import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class OfferEventEqualityTest
{
	static final Instant T = Instant.parse("2026-12-01T10:00:00Z");

	static OfferEvent offer(String uuid, boolean buy, long price, Instant time, int tick)
	{
		return new OfferEvent(uuid, buy, 4151, 3, price, time, 1, buy ? GrandExchangeOfferState.BUYING : GrandExchangeOfferState.SELLING,
			tick, 2, 10, null, false, null, null, price, price * 3, null);
	}

	@Test
	public void equalOffersHashAlike()
	{
		// equality ignores the uuid, names and other bookkeeping fields: the hash must too
		OfferEvent a = offer("a", false, 1_700_000, T, 5);
		OfferEvent b = offer("b", false, 1_700_000, T, 5);
		b.setItemName("Abyssal whip");
		b.setNote("note");
		assertEquals(a, b);
		assertEquals(a.hashCode(), b.hashCode());
		Set<OfferEvent> set = new HashSet<>();
		set.add(a);
		assertTrue(set.contains(b));

		assertNotEquals(a, offer("a", false, 1_700_000, T, 6));
		assertNotEquals(a, offer("a", false, 1_700_001, T, 5));
		assertNotEquals(a, offer("a", false, 1_700_000, T.plusSeconds(1), 5));
	}

	@Test
	public void equalsAndHashCodeTolerateAMissingTime()
	{
		OfferEvent a = offer("a", true, 100, null, 5);
		OfferEvent b = offer("b", true, 100, null, 5);
		assertEquals(a, b);
		assertEquals(a.hashCode(), b.hashCode());
		assertFalse(a.equals(offer("c", true, 100, T, 5)));
		assertFalse(offer("c", true, 100, T, 5).equals(a));
	}

	@Test
	public void copiesAreEqual()
	{
		OfferEvent a = offer("a", false, 1_700_000, T, 5);
		assertEquals(a, a.clone());
		assertEquals(a.hashCode(), a.clone().hashCode());
	}
}
