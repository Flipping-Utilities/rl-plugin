package com.flippingutilities.controller;

import com.flippingutilities.v2.live.GeEvent;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.live.SessionState;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.api.GameState;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Review: the GE events of a world hop, screened as {@link V2Integration} does, then tracked. */
public class V2IntegrationHopTest
{
	static final int WHIP = 4151;

	@Test
	public void aHopsEmptiesAreScreenedAndItsRepeatsJournalNothing()
	{
		AtomicLong now = new AtomicLong(1_766_000_000_000L);
		AtomicInteger seq = new AtomicInteger();
		GeOfferTracker t = new GeOfferTracker("1", SessionState.EMPTY, now::get, () -> "id" + seq.incrementAndGet());
		int loginTick = 10;
		int tick = 20;
		GeEvent start = new GeEvent(0, WHIP, GrandExchangeOfferState.BUYING, 0, 100, 10, 0, tick++);
		GeEvent done = new GeEvent(0, WHIP, GrandExchangeOfferState.BOUGHT, 100, 100, 10, 1_000, tick++);
		t.observe(start, V2Integration.beforeLogin(start, true, loginTick, GameState.LOGGED_IN));
		GeOfferTracker.Result bought = t.observe(done, V2Integration.beforeLogin(done, true, loginTick, GameState.LOGGED_IN));
		String id = bought.getTrade().getId();

		for (GameState hopping : new GameState[]{GameState.HOPPING, GameState.LOADING, GameState.LOGGING_IN})
		{
			int at = tick++;
			for (int i = 0; i < 8; i++)
			{
				GeEvent empty = new GeEvent(i, 0, GrandExchangeOfferState.EMPTY, 0, 0, 0, 0, at);
				assertTrue(V2Integration.beforeLogin(empty, true, loginTick, hopping));
				assertNull(t.observe(empty, true));
			}
			GeEvent again = new GeEvent(0, WHIP, GrandExchangeOfferState.BOUGHT, 100, 100, 10, 1_000, tick++);
			assertFalse(V2Integration.beforeLogin(again, true, loginTick, GameState.LOGGED_IN));
			assertNull("a repeat, not a new order", t.observe(again, false));
			assertEquals(id, t.slot(0).getId());
		}
		assertEquals(100, t.limits(now.get()).get(WHIP).getUsed());

		// logged in, an empty is a collect
		GeEvent collect = new GeEvent(0, 0, GrandExchangeOfferState.EMPTY, 0, 0, 0, 0, tick++);
		assertFalse(V2Integration.beforeLogin(collect, true, loginTick, GameState.LOGGED_IN));
		t.observe(collect, false);
		assertNull(t.slot(0));
		// before the login completed, or at its tick: offline
		assertTrue(V2Integration.beforeLogin(done, false, loginTick, GameState.LOGGED_IN));
		assertTrue(V2Integration.beforeLogin(new GeEvent(0, WHIP, GrandExchangeOfferState.BOUGHT, 100, 100, 10, 1_000,
			loginTick), true, loginTick, GameState.LOGGED_IN));
	}
}
