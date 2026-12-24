package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.ledger.Settling;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.runtime.GameSim.Order;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.fills.OfferSeen;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import net.runelite.api.GameState;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import org.junit.experimental.categories.Category;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * "Is this the same GE order?" ({@link com.flippingutilities.v2.model.SameOrder}), where the answers once differed: two
 * orders counted as one lose units, one order counted as two doubles them.
 */
public class SameOrderTest extends RecordingFixture
{
	private static final int ITEM = 100;
	private static final int V1_ITEM = 1333;

	// ------------------------------------------------------------------ the same offer placed again

	private enum Placed
	{
		/** After a login whose GE is empty: an empty GE doesn't close what is open (it may not be loaded). */
		WITH_AN_EMPTY_GE,
		WITH_ANOTHER_OFFER_OPEN,
		/** Before the GE is read, 3 s after the login. */
		AT_ONCE,
		/** And filled before that. */
		AND_FILLED_AT_ONCE,
		/** The game loads an area (or hops) when the GE is due to be read. */
		AFTER_A_LOADING_SCREEN
	}

	private void anOfferEndsAwayAndIsPlacedAgain(Placed placed) throws Exception
	{
		begin(21);
		login();
		if (placed != Placed.WITH_AN_EMPTY_GE)
		{
			game.place(5, 555, true, 10, 50);
			game.fill(5, 1);
		}
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 5);
		rest();
		logout();
		now.addAndGet(3_600_000);
		game.slots[0] = null; // cancelled (or filled) and collected on mobile
		if (placed == Placed.AND_FILLED_AT_ONCE)
		{
			game.login(name, true);
			c.rt.read(() -> null).join();
			game.pump();
		}
		else if (placed == Placed.AT_ONCE || placed == Placed.AFTER_A_LOADING_SCREEN)
		{
			game.login(name, true);
			c.rt.read(() -> null).join();
			game.pump();
			game.ticks(3);
			if (placed == Placed.AFTER_A_LOADING_SCREEN)
			{
				game.ticks(1);
				game.state = GameState.LOADING;
				game.ticks(3);
				game.state = GameState.LOGGED_IN;
				rest();
				assertEquals("the GE is read once it can be", null, game.plugin.tracker().slot(0));
			}
		}
		else
		{
			login();
		}
		game.place(0, ITEM, true, 10, 50);
		game.ticks(placed == Placed.AND_FILLED_AT_ONCE ? 0 : 2);
		game.fill(0, 10);
		rest();
		game.collect(0);
		logout();
		assertUnits("5 of the first, 10 of the second", 15, ITEM);
		assertEquals(2, trades(c, ITEM).size());
	}

	@Test
	public void placedAgainWithAnEmptyGe() throws Exception
	{
		anOfferEndsAwayAndIsPlacedAgain(Placed.WITH_AN_EMPTY_GE);
	}

	@Test
	public void placedAgainWithAnotherOfferOpen() throws Exception
	{
		anOfferEndsAwayAndIsPlacedAgain(Placed.WITH_ANOTHER_OFFER_OPEN);
	}

	@Test
	public void placedAgainBeforeTheGeIsRead() throws Exception
	{
		anOfferEndsAwayAndIsPlacedAgain(Placed.AT_ONCE);
	}

	@Test
	public void placedAgainAndFilledBeforeTheGeIsRead() throws Exception
	{
		anOfferEndsAwayAndIsPlacedAgain(Placed.AND_FILLED_AT_ONCE);
	}

	/**
	 * The same at every moment around the GE read (3 s after the login): the read can fall before the order starts, between its
	 * start and its fills, between its last fill and "sold", or after. The first order ended on mobile.
	 */
	@Test
	@Category(SlowTests.class)
	public void placedAgainAndFilledAtAnyMomentAroundTheGeRead() throws Exception
	{
		placedAgainAround(7, 0, 3, 2);
	}

	@Test
	public void placedAgainAndFilledWhileTheGeIsRead() throws Exception
	{
		placedAgainAround(3, 1, 1, 1);
	}

	private void placedAgainAround(int maxBefore, int minBetween, int maxBetween, int maxFills) throws Exception
	{
		begin(63);
		int item = 4000;
		for (int before = 1; before <= maxBefore; before++)
		{
			for (int between = minBetween; between <= maxBetween; between++)
			{
				for (int fills = 1; fills <= maxFills; fills++)
				{
					item++;
					login();
					if (game.slots[5] == null)
					{
						game.place(5, 555, true, 1_000_000, 50);
						game.fill(5, 1);
					}
					game.place(0, item, true, 10, 50);
					game.fill(0, 5);
					rest();
					logout();
					now.addAndGet(3_600_000);
					game.slots[0] = null;
					game.login(name, true);
					c.rt.read(() -> null).join();
					game.pump();
					game.ticks(before);
					game.place(0, item, true, 10, 50);
					for (int i = 0; i < fills; i++)
					{
						game.ticks(between);
						game.fill(0, 10 / fills);
						c.rt.read(() -> null).join();
						game.pump();
					}
					rest();
					game.collect(0);
					logout();
					now.addAndGet(3_600_000);
					String when = before + " ticks after the login, " + between + " between, in " + fills;
					assertUnits(when + ": 5 of the first, 10 of the second", 15, item);
					assertEquals(when, 2, trades(c, item).size());
				}
			}
		}
	}

	@Test
	public void placedAgainAfterALoadingScreen() throws Exception
	{
		anOfferEndsAwayAndIsPlacedAgain(Placed.AFTER_A_LOADING_SCREEN);
	}

	/** An order 1.x left open ended on mobile; days later the same offer is placed in its slot. */
	private void a1xOrderEndsAwayAndIsPlacedAgain(boolean anotherOpen) throws Exception
	{
		begin(22);
		login();
		if (anotherOpen)
		{
			game.place(5, 555, true, 10, 50);
			game.fill(5, 1);
		}
		rest();
		logout();
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = x.place(V1_ITEM, true, 10, 90, 3, now.get());
		x.logout();
		c.rt.checkV1Soon();
		settle();
		assertUnits("imported", 3, V1_ITEM);
		now.addAndGet(5 * 86_400_000L);
		login(); // the slot is empty: collected on mobile
		logout();
		now.addAndGet(5 * 86_400_000L);
		login();
		game.place(o.slot, V1_ITEM, true, 10, 90);
		game.ticks(3);
		game.fill(o.slot, 7);
		game.ticks(3);
		game.fill(o.slot, 3);
		rest();
		logout();
		assertUnits("3 of the 1.x order, 10 of this one", 13, V1_ITEM);
	}

	@Test
	public void placedAgainAfterA1xOrderEndedAway() throws Exception
	{
		a1xOrderEndsAwayAndIsPlacedAgain(false);
	}

	@Test
	public void placedAgainAfterA1xOrderEndedAwayWithAnotherOfferOpen() throws Exception
	{
		a1xOrderEndsAwayAndIsPlacedAgain(true);
	}

	/** The upgraded 1.x file still shows an order open that ended on mobile. */
	@Test
	public void placedAgainAfterTheUpgradeFoundOneOpen() throws Exception
	{
		name = seed(32, 0, A);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.CLASSIC, root, GSON);
		x.login(name);
		now.addAndGet(10_000);
		x.place(V1_ITEM, true, 100, 90, 40, now.get());
		x.logout();
		now.addAndGet(10 * 86_400_000L);
		game = new GameSim(A, now);
		c = client();
		awaitUpgraded(c, name);
		plugIn(c);
		assertUnits("upgraded", 40, V1_ITEM);
		login();
		logout();
		login();
		game.place(0, V1_ITEM, true, 100, 95);
		game.ticks(3);
		game.fill(0, 100);
		game.collect(0);
		rest();
		logout();
		assertUnits("40 of the 1.x order, 100 of this one", 140, V1_ITEM);
	}

	/**
	 * This client plays, another one writes the journal and is slow for a moment: an order of the last session ends here and
	 * the same offer is placed again before the journal says so.
	 */
	private void placedAgainWhileTheWriterIsBehind(boolean cancelled) throws Exception
	{
		begin(41); // c is the writer
		Client writer = c;
		c = client();
		assertFalse(c.rt.isWriter());
		plugIn(c);
		login();
		game.place(5, 555, true, 10, 50);
		game.fill(5, 1);
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 5);
		rest();
		logout();
		login();
		CountDownLatch busy = busy(writer);
		if (cancelled)
		{
			game.cancel(0);
		}
		else
		{
			game.fill(0, 5);
		}
		game.ticks(2);
		game.collect(0);
		game.ticks(8);
		game.place(0, ITEM, true, 10, 50);
		game.ticks(2);
		game.fill(0, 10);
		game.ticks(2);
		c.rt.read(() -> null).join();
		busy.countDown();
		game.collect(0);
		rest();
		logout();
		assertUnits("both orders", cancelled ? 15 : 20, ITEM);
		assertEquals(2, trades(c, ITEM).size());
	}

	@Test
	public void cancelledAndPlacedAgainWhileTheWriterIsBehind() throws Exception
	{
		placedAgainWhileTheWriterIsBehind(true);
	}

	@Test
	public void completedAndPlacedAgainWhileTheWriterIsBehind() throws Exception
	{
		placedAgainWhileTheWriterIsBehind(false);
	}

	// ------------------------------------------------------------------ it ended elsewhere, and the same offer runs there now

	/** Where the order this PC knows at 5 of 10 ends, and the same offer is placed again: another PC, whose lines sync brought. */
	private long endsOnAnotherPc(int filled) throws Exception
	{
		begin(50);
		login();
		game.place(5, 555, true, 10, 50);
		game.fill(5, 1);
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 5);
		rest();
		logout();
		TradeRecord t = trades(c, ITEM).get(0);
		long later = now.addAndGet(600_000);
		c.rt.engine().append(A, Arrays.asList(
			t.toBuilder().filledQty(filled).spent(filled * 50).state(filled == 10 ? TradeState.COMPLETE : TradeState.CANCELLED).updatedAt(later).build(),
			FillRecord.builder().tradeId(t.getId()).seq(1).account(A).itemId(ITEM).buy(true).qty(filled - 5).spent((filled - 5) * 50)
				.atMin(later).atMax(later).quality(Quality.LIVE).build())).join();
		return now.addAndGet(600_000);
	}

	/** The other PC recorded the second order too, as far as this. */
	private void recordedThere(String id, int filled, long at) throws Exception
	{
		c.rt.engine().append(A, Arrays.asList(
			TradeRecord.builder().id(id).account(A).itemId(ITEM).buy(true).slot(0).offerPrice(50L).totalQty(10).filledQty(filled)
				.spent(filled * 50).state(TradeState.ACTIVE).createdAt(at - 1000).updatedAt(at).source("plugin").build(),
			FillRecord.builder().tradeId(id).seq(0).account(A).itemId(ITEM).buy(true).qty(filled).spent(filled * 50).atMin(at)
				.atMax(at).quality(Quality.LIVE).build())).join();
	}

	private void runsNow(int filled)
	{
		now.addAndGet(600_000);
		game.slots[0] = new Order(ITEM, true, 10, 50);
		game.slots[0].filled = filled;
		game.slots[0].spent = filled * 50;
	}

	private void isFilledHere(int... fills) throws Exception
	{
		login();
		for (int f : fills)
		{
			game.fill(0, f);
			game.ticks(3);
		}
		rest();
		game.collect(0);
		rest();
		logout();
	}

	@Test
	public void completedOnAnotherPcAndPlacedAgainThere() throws Exception
	{
		endsOnAnotherPc(10);
		runsNow(7);
		isFilledHere(1, 2);
		assertUnits("10 of each", 20, ITEM);
		assertEquals(2, trades(c, ITEM).size());
		TradeRecord second = trades(c, ITEM).get(1);
		assertTrue("the first one's start isn't its own", second.getCreatedAt() > trades(c, ITEM).get(0).getUpdatedAt());
	}

	@Test
	public void completedOnAnotherPcAndPlacedAgainWhichThatOneRecorded() throws Exception
	{
		recordedThere("other-pc-2", 3, endsOnAnotherPc(10));
		runsNow(7);
		isFilledHere(1, 2);
		assertUnits("10 of each", 20, ITEM);
		assertEquals(2, trades(c, ITEM).size());
		assertEquals("other-pc-2", trades(c, ITEM).get(1).getId());
	}

	/** Cancelled there with more than this PC knew: what runs now can't be it, though it has more fills. */
	@Test
	public void cancelledOnAnotherPcAndPlacedAgainThere() throws Exception
	{
		endsOnAnotherPc(6);
		runsNow(7);
		isFilledHere(1, 2);
		assertUnits("6 of the first, 10 of the second", 16, ITEM);
		assertEquals(2, trades(c, ITEM).size());
	}

	/** The second one shows just what this PC knew of the first, so nothing seems to have changed. */
	@Test
	public void placedAgainAndFilledAsFarAsTheFirstWas() throws Exception
	{
		endsOnAnotherPc(10);
		runsNow(5);
		isFilledHere(5);
		assertUnits("10 of each", 20, ITEM);

		// and one that isn't watched to its end
		game = null;
		tearDownClients();
		clients.clear();
		setUpClients();
		endsOnAnotherPc(10);
		runsNow(5);
		login();
		logout();
		assertUnits("10 of the first, 5 of the second", 15, ITEM);
		game.fill(0, 5);
		isFilledHere();
		assertUnits("it finished while logged out", 20, ITEM);
	}

	/**
	 * Seen placed here with nothing filled, so nothing is recorded of it. It is filled and cancelled on another PC, and the same
	 * offer placed again there is over by the next login: nobody saw that one run.
	 */
	private void placedHereEndedThereAndPlacedAgain(boolean over) throws Exception
	{
		begin(57);
		login();
		game.place(0, ITEM, true, 10, 50);
		rest();
		logout();
		long at = now.addAndGet(600_000);
		c.rt.engine().append(A, Arrays.asList(
			TradeRecord.builder().id("other-pc-1").account(A).itemId(ITEM).buy(true).slot(0).offerPrice(50L).totalQty(10).filledQty(8)
				.spent(400).state(TradeState.CANCELLED).createdAt(at - 60_000).updatedAt(at).source("plugin").build(),
			FillRecord.builder().tradeId("other-pc-1").seq(0).account(A).itemId(ITEM).buy(true).qty(8).spent(400).atMin(at).atMax(at)
				.quality(Quality.LIVE).build())).join();
		runsNow(over ? 0 : 7);
		if (over)
		{
			game.fill(0, 10);
			isFilledHere();
			assertUnits("only what somebody saw", 8, ITEM);
		}
		else
		{
			isFilledHere(3);
			assertUnits("8 of the first, 10 of the second", 18, ITEM);
			assertTrue("its start isn't the first one's", trades(c, ITEM).get(1).getCreatedAt() > at);
		}
	}

	@Test
	public void placedHereEndedThereAndTheNextOneIsOverToo() throws Exception
	{
		placedHereEndedThereAndPlacedAgain(true);
	}

	@Test
	public void placedHereEndedThereAndTheNextOneRuns() throws Exception
	{
		placedHereEndedThereAndPlacedAgain(false);
	}

	/** A 1.x file holds an order before its first fill (2.0 doesn't): it goes on here as that one trade. */
	@Test
	public void a1xOrderWithNothingFilledGoesOnHere() throws Exception
	{
		begin(58);
		login();
		logout();
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = x.place(V1_ITEM, true, 10, 90, 0, now.get());
		x.logout();
		c.rt.checkV1Soon();
		settle();
		assertEquals("imported", 1, trades(c, V1_ITEM).size());
		now.addAndGet(600_000);
		game.slots[o.slot] = new Order(V1_ITEM, true, 10, 90);
		login();
		game.fill(o.slot, 4);
		rest();
		logout();
		login();
		game.fill(o.slot, 6);
		rest();
		logout();
		assertUnits("once", 10, V1_ITEM);
		assertEquals(1, trades(c, V1_ITEM).size());
	}

	/** The same from another PC's lines (a 1.x file upgraded there). */
	@Test
	public void anOrderWithNothingFilledFromAnotherPcGoesOnHere() throws Exception
	{
		begin(59);
		login();
		logout();
		long at = now.addAndGet(600_000);
		c.rt.engine().append(A, Arrays.asList(TradeRecord.builder().id("other-pc-0").account(A).itemId(ITEM).buy(true).slot(0)
			.totalQty(10).filledQty(0).spent(0).state(TradeState.ACTIVE).createdAt(at).updatedAt(at).source("plugin").build())).join();
		runsNow(0);
		isFilledHere(4, 6);
		assertUnits("once", 10, ITEM);
		assertEquals(1, trades(c, ITEM).size());
	}

	/** It waits to be collected: shown again, not a second order. */
	@Test
	public void completedOnAnotherPcAndNotCollected() throws Exception
	{
		endsOnAnotherPc(10);
		game.fill(0, 5);
		isFilledHere();
		login();
		logout();
		assertUnits("once", 10, ITEM);
		assertEquals(1, trades(c, ITEM).size());
	}

	/** The other PC has a second order in the slot, but nobody recorded how the first one ended. */
	@Test
	public void aNewerOrderIsOpenInTheSlotNextToTheOneKnownHere() throws Exception
	{
		begin(51);
		login();
		game.place(5, 555, true, 10, 50);
		game.fill(5, 1);
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 5);
		rest();
		logout();
		recordedThere("other-pc-2", 3, now.addAndGet(600_000));
		runsNow(7);
		isFilledHere(3);
		assertUnits("5 of the first, 10 of the second", 15, ITEM);
		assertEquals("the first one ended unseen", TradeState.CANCELLED, trades(c, ITEM).get(0).getState());
	}

	/**
	 * The order known here at 5 ended on another PC, which recorded only the one placed after it, just like it, to its end. A login
	 * here finds that one, and that the first is gone. Then a 1.x client shows it: that is the second one's end again, not more of the
	 * first (seed 97046).
	 */
	@Test
	public void theEndOfASecondOrderFromAnotherPcIsShownIn1x() throws Exception
	{
		begin(59);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		x.changed(0, new Order(556, true, 3, 5), now.addAndGet(600), false); // (it records what a login shows only in a slot it knows)
		x.logout();
		c.rt.checkV1Soon();
		settle();
		login();
		game.place(5, 555, true, 10, 50);
		game.fill(5, 1);
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 5);
		rest();
		logout();
		long at = now.addAndGet(600_000);
		c.rt.engine().append(A, Arrays.asList(
			TradeRecord.builder().id("other-pc-2").account(A).itemId(ITEM).buy(true).slot(0).offerPrice(50L).totalQty(10).filledQty(10)
				.spent(500).state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).source("plugin").build(),
			FillRecord.builder().tradeId("other-pc-2").seq(0).account(A).itemId(ITEM).buy(true).qty(10).spent(500).atMin(at)
				.atMax(at).quality(Quality.LIVE).build())).join();
		runsNow(0);
		game.fill(0, 10);
		login();
		logout();
		assertEquals("ended unseen", TradeState.CANCELLED, trades(c, ITEM).get(0).getState());
		assertUnits("5 of the first, 10 of the second", 15, ITEM);
		now.addAndGet(600_000);
		x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		assertTrue(x.shows(game.slots, now.addAndGet(600)).contains(0));
		x.logout();
		c.rt.checkV1Soon();
		settle();
		assertUnits("known already", 15, ITEM);
		assertEquals(2, trades(c, ITEM).size());
	}

	/** A 1.x client of this profile instead of another PC. */
	@Test
	public void completedIn1xAndPlacedAgainThere() throws Exception
	{
		begin(52);
		login();
		game.place(5, 555, true, 10, 50);
		game.fill(5, 1);
		game.place(0, V1_ITEM, true, 10, 90);
		game.fill(0, 5);
		rest();
		logout();
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = x.found(0, V1_ITEM, true, 10, 90, 5);
		x.snapshot(o, 5, now.get());
		now.addAndGet(60_000);
		x.place(V1_ITEM, true, 10, 90, 3, now.get());
		x.logout();
		c.rt.checkV1Soon();
		settle();
		assertUnits("imported", 13, V1_ITEM);
		now.addAndGet(600_000);
		game.slots[0] = new Order(V1_ITEM, true, 10, 90);
		game.slots[0].filled = 7;
		game.slots[0].spent = 630;
		isFilledHere(3);
		assertUnits("10 of each", 20, V1_ITEM);
	}

	/**
	 * An order that went on in 1.x ended on mobile and was collected: a login here finds its slot empty, or with something else in it.
	 * What 1.x places there after that is another order, also when it is just like the first and got further (seed 90034).
	 */
	@Test
	public void placedAgainIn1xAfterTheSlotWasFoundWithoutTheFirst() throws Exception
	{
		for (boolean empty : new boolean[]{true, false})
		{
			begin(empty ? 60 : 61);
			login();
			game.place(5, 555, true, 10, 50); // the GE isn't empty: it is read
			game.fill(5, 1);
			game.place(0, V1_ITEM, false, 10, 90);
			game.fill(0, 1);
			rest();
			logout();
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.login(name);
			x.shows(game.slots, now.addAndGet(600));
			game.fill(0, 7);
			x.changed(0, game.slots[0], now.addAndGet(600), false);
			x.logout();
			c.rt.checkV1Soon();
			settle();
			assertUnits("goes on in 1.x", 8, V1_ITEM);
			now.addAndGet(600_000);
			game.fill(0, 2);
			game.collect(0);
			if (!empty)
			{
				game.place(0, 556, true, 3, 5);
			}
			login();
			logout();
			now.addAndGet(600_000);
			x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.login(name);
			game.slots[0] = new Order(V1_ITEM, false, 10, 90);
			x.changed(0, game.slots[0], now.addAndGet(600), false);
			game.fill(0, 9);
			x.changed(0, game.slots[0], now.addAndGet(600), false);
			x.logout();
			c.rt.checkV1Soon();
			settle();
			assertUnits("8 of the first, 9 of the second", 17, V1_ITEM);
			login();
			game.fill(0, 1);
			rest();
			logout();
			assertUnits("the second to its end", 18, V1_ITEM);
			assertEquals(2, trades(c, V1_ITEM).size());
			tearDownClients();
			clients.clear();
			setUpClients();
		}
	}

	/**
	 * 1.x's sight counts from when it was seen, not from when its file was saved: of the order a login here found gone when it is from
	 * before that login (or of the same millisecond), else of another one.
	 */
	@Test
	public void a1xSightWithinSecondsOfTheLoginThatFoundTheSlotEmpty() throws Exception
	{
		int seed = 62;
		for (long apart : new long[]{-5_000, -1_000, -1, 0, 1, 1_000, 5_000})
		{
			begin(seed++);
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			login();
			game.place(5, 555, true, 10, 50);
			game.fill(5, 1);
			game.place(0, V1_ITEM, false, 10, 90);
			game.fill(0, 1);
			rest();
			logout();
			x.login(name);
			x.shows(game.slots, now.addAndGet(600));
			now.addAndGet(600_000);
			Order o = new Order(V1_ITEM, false, 10, 90);
			o.filled = 8;
			o.spent = 8 * 90;
			game.slots[0] = null;
			long at = now.get();
			x.changed(0, o, at + apart, false);
			game.login(name, true);
			assertEquals("the login's time", at, now.get());
			rest();
			logout();
			assertEquals("found gone", TradeState.CANCELLED, trades(c, V1_ITEM).get(0).getState());
			now.addAndGet(600_000);
			x.logout(); // saved only now
			c.rt.checkV1Soon();
			settle();
			assertUnits("apart " + apart, apart > 0 ? 1 + 8 : 8, V1_ITEM);
			assertEquals("apart " + apart, apart > 0 ? 2 : 1, trades(c, V1_ITEM).size());
			tearDownClients();
			clients.clear();
			setUpClients();
		}
	}

	/** An order only a 1.x client recorded, with 4 of 10; two more fill while nobody watches. */
	private void runsFrom1x(int seed, boolean another) throws Exception
	{
		begin(seed);
		login();
		logout();
		now.addAndGet(600_000);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		game.place(0, V1_ITEM, false, 10, 90);
		x.changed(0, game.slots[0], now.addAndGet(600), false);
		game.fill(0, 4);
		x.changed(0, game.slots[0], now.addAndGet(600), false);
		x.logout();
		c.rt.checkV1Soon();
		settle();
		assertUnits("imported", 4, V1_ITEM);
		now.addAndGet(600_000);
		game.fill(0, 2);
		if (another)
		{
			game.place(5, 555, true, 10, 50);
		}
	}

	/** The GE is read a few seconds after the login, and its offers come later than that: all of them, or this one. */
	@Test
	public void theOffersComeAfterTheGeIsRead() throws Exception
	{
		for (boolean another : new boolean[]{false, true})
		{
			runsFrom1x(another ? 70 : 71, another);
			Order o = game.slots[0];
			game.slots[0] = null;
			login();
			game.slots[0] = o;
			game.send(0);
			rest();
			game.fill(0, 4);
			rest();
			logout();
			assertUnits("to its end", 10, V1_ITEM);
			assertEquals(1, trades(c, V1_ITEM).size());
			tearDownClients();
			clients.clear();
			setUpClients();
		}
	}

	/** An order with 4 of 10 recorded, by 2.0 or by a 1.x client; two more fill while nobody watches. */
	private Order runs(int seed, boolean own) throws Exception
	{
		if (own)
		{
			begin(seed);
			login();
			game.place(0, V1_ITEM, false, 10, 90);
			game.fill(0, 4);
			rest();
			logout();
			now.addAndGet(600_000);
			game.fill(0, 2);
			game.place(5, 555, true, 10, 50);
		}
		else
		{
			runsFrom1x(seed, true);
		}
		Order o = game.slots[0];
		game.slots[0] = null;
		return o;
	}

	/**
	 * An offer whose first event has units, some time after the login that found its slot empty: soon after, it only came late; two
	 * hours after, the first one had ended on mobile, and this one was placed since and filled at once.
	 */
	@Test
	public void anOfferLongAfterTheLoginIsAnotherOne() throws Exception
	{
		for (int i = 0; i < 4; i++)
		{
			boolean own = i % 2 == 0;
			boolean late = i < 2;
			runs(200 + i, own);
			login();
			now.addAndGet(late ? 60_000 : 7_200_000);
			c.rt.tickNow().join();
			Order o = new Order(V1_ITEM, false, 10, 90);
			o.filled = 6;
			o.spent = 540;
			game.slots[0] = o;
			game.send(0);
			rest();
			game.fill(0, 4);
			rest();
			logout();
			String what = (own ? "2.0's" : "1.x's") + (late ? ", a minute later" : ", two hours later");
			assertUnits(what, late ? 10 : 14, V1_ITEM);
			assertEquals(what, late ? 1 : 2, trades(c, V1_ITEM).size());
			tearDownClients();
			clients.clear();
			setUpClients();
		}
	}

	/** Its offer didn't come at all, and the player logs out and in again. */
	@Test
	public void anOfferThatComesAtTheNextLogin() throws Exception
	{
		for (boolean own : new boolean[]{false, true})
		{
			Order o = runs(own ? 204 : 205, own);
			login();
			logout();
			now.addAndGet(20_000);
			game.slots[0] = o;
			login();
			game.fill(0, 4);
			rest();
			logout();
			assertUnits("own " + own, 10, V1_ITEM);
			assertEquals("own " + own, 1, trades(c, V1_ITEM).size());
			tearDownClients();
			clients.clear();
			setUpClients();
		}
	}

	/**
	 * What filled while logged out did by the login. The last logout can seem later than that (the clock was set back): it says
	 * nothing then, also when the next fill is recorded together with those.
	 */
	@Test
	public void aLogoutLaterThanTheLoginDatesNoFill() throws Exception
	{
		begin(206);
		login();
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 2);
		rest();
		logout();
		now.addAndGet(-3_600_000);
		game.fill(0, 5);
		game.login(name, true);
		c.rt.read(() -> null).join();
		long in = now.get();
		now.addAndGet(1000);
		game.fill(0, 1);
		logout();
		List<FillRecord> fills = fills(ITEM);
		assertEquals(2, fills.size());
		assertEquals(6, fills.get(1).getQty());
		assertTrue("one record, with the fill after the login", fills.get(1).getAtMax() > in);
		assertTrue("by the login: " + fills.get(1), fills.get(1).getAtMin() <= in);
	}

	private List<FillRecord> fills(int item) throws Exception
	{
		List<FillRecord> out = new ArrayList<>();
		c.rt.read(() ->
		{
			c.rt.profile().account(A).loadItem(item, e ->
			{
				if (e.getRecord() instanceof FillRecord)
				{
					out.add((FillRecord) e.getRecord());
				}
			});
			return null;
		}).join();
		return out;
	}

	/** The same, and the player leaves before any offer came: the order goes on in 1.x. */
	@Test
	public void theClientLeavesBeforeAnyOfferCame() throws Exception
	{
		runsFrom1x(72, false);
		Order o = game.slots[0];
		game.slots[0] = null;
		login();
		logout();
		game.slots[0] = o;
		now.addAndGet(600_000);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		x.shows(game.slots, now.addAndGet(600));
		game.fill(0, 1);
		x.changed(0, o, now.addAndGet(600), false);
		x.logout();
		c.rt.checkV1Soon();
		settle();
		assertUnits("one order", 7, V1_ITEM);
		assertEquals(1, trades(c, V1_ITEM).size());
	}

	/**
	 * The order known here ended on mobile, and 1.x placed the same offer again and saw it filled. It waits to be collected: what
	 * the slot shows is that one, also for a client that follows the one that writes the journal.
	 */
	@Test
	public void aNewerOrderFinishedIn1xIsntTheOneKnownHere() throws Exception
	{
		begin(56);
		Client writer = c;
		c = client();
		assertFalse(c.rt.isWriter());
		plugIn(c);
		login();
		game.place(5, 555, true, 10, 50);
		game.fill(5, 1);
		game.place(0, V1_ITEM, true, 10, 90);
		game.fill(0, 5);
		rest();
		logout();
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		now.addAndGet(600_000);
		x.place(V1_ITEM, true, 10, 90, 10, now.get());
		x.logout();
		writer.rt.checkV1Soon();
		settle();
		now.addAndGet(600_000);
		game.slots[0] = new Order(V1_ITEM, true, 10, 90);
		game.fill(0, 10);
		login();
		logout();
		assertUnits("5 of the first, 10 of the second", 15, V1_ITEM);
		assertEquals(2, trades(c, V1_ITEM).size());
	}

	/** An offer another client left waiting is older than the order that runs in its slot now: it doesn't end that one. */
	@Test
	public void anOldOfferThatWaitedDoesntEndANewerOrder() throws Exception
	{
		begin(53);
		login();
		game.place(5, 555, true, 10, 50);
		game.fill(5, 1);
		long old = now.get();
		now.addAndGet(600_000);
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 4);
		rest();
		logout();
		TradeRecord waited = TradeRecord.builder().id("waited").account(A).itemId(101).buy(true).slot(0).offerPrice(50L).totalQty(10)
			.filledQty(3).spent(150).state(TradeState.CANCELLED).createdAt(old).updatedAt(old).source("plugin").build();
		PreAccountStore other = new PreAccountStore(Filepath.Unchecked.getRooted(root.resolve("accounts")), "other",
			StoreOptions.defaults());
		other.add(A, new OfferSeen(waited, old, old, Quality.LIVE, OfferSeen.Start.RUNNING));
		game.login(name, true);
		c.rt.read(() -> null).join();
		assertUnits("recorded", 3, 101);
		assertEquals("still open", TradeState.ACTIVE, trades(c, ITEM).get(0).getState());
		rest();
		game.fill(0, 6);
		game.collect(0);
		rest();
		logout();
		assertUnits("one order", 10, ITEM);
		assertEquals(1, trades(c, ITEM).size());
	}

	/** Sync recalculates the account while offers come, and the client stops before that is over. */
	@Test
	public void offersDuringARecalculationSurviveTheClient() throws Exception
	{
		begin(54);
		login();
		Settling.begin(c.rt.engine(), A);
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 10);
		game.collect(0);
		c.rt.read(() -> null).join();
		assertUnits("not recorded in the middle of it", 0, ITEM);
		crash(c);
		game.close();
		c = client();
		plugIn(c);
		login();
		logout();
		assertUnits("nothing in the GE shows it any more", 10, ITEM);
	}

	@Test
	public void offersDuringARecalculationAreRecordedInOrderAfterIt() throws Exception
	{
		begin(55);
		login();
		game.place(1, 101, true, 10, 50);
		game.fill(1, 2);
		rest();
		Settling.begin(c.rt.engine(), A);
		game.fill(1, 3);
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 10);
		game.collect(0);
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 1);
		c.rt.read(() -> null).join();
		Settling.end(c.rt.engine());
		game.fill(0, 1);
		game.fill(1, 1);
		rest();
		logout();
		assertUnits("both", 12, ITEM);
		assertUnits("went on", 6, 101);
		assertEquals(2, trades(c, ITEM).size());
	}

	// ------------------------------------------------------------------ before the tracker is ready, and at the end

	/** The ledger thread is busy for the whole visit (an upgrade, a big history opening). */
	@Test
	public void offersOfAVisitOverBeforeTheTrackerIsReady() throws Exception
	{
		begin(23);
		CountDownLatch busy = busy(c);
		game.login(name, true);
		game.ticks(20);
		game.place(0, ITEM, true, 10, 50);
		game.ticks(5);
		game.fill(0, 10);
		game.collect(0);
		game.place(1, 101, true, 10, 50);
		game.fill(1, 10);
		game.ticks(5);
		game.logout();
		busy.countDown();
		rest();
		assertUnits("recorded without another login", 10, ITEM);
		login();
		logout();
		assertUnits("finished, not collected", 10, 101);
		assertUnits("once", 10, ITEM);
	}

	/** They are with the runtime as soon as they come: closing the client then saves them. */
	@Test
	public void offersBeforeTheTrackerIsReadyAreSavedWhenTheClientCloses() throws Exception
	{
		begin(26);
		CountDownLatch busy = busy(c);
		game.login(name, true);
		game.ticks(5);
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 4);
		game.close();
		new Thread(() ->
		{
			try
			{
				Thread.sleep(300);
			}
			catch (InterruptedException e)
			{
				Thread.currentThread().interrupt();
			}
			busy.countDown();
		}).start();
		close(c);
		c = client();
		plugIn(c);
		login();
		logout();
		assertUnits("both sessions", 4, ITEM);
	}

	/** The X button: no logout reaches the recorder. The start of an order without a fill is only in session.json. */
	@Test
	public void anOfferPlacedRightBeforeTheClientCloses() throws Exception
	{
		begin(24);
		login();
		game.ticks(10);
		game.place(1, 105, true, 10, 50);
		game.ticks(1);
		game.place(0, ITEM, true, 10, 50);
		game.ticks(1);
		c.rt.read(() -> null).join();
		game.close();
		close(c);
		now.addAndGet(3_600_000);
		game.fill(0, 10);
		c = client();
		plugIn(c);
		login();
		logout();
		assertUnits("seen placed, filled while away", 10, ITEM);
	}

	/** 1.x (or another PC) saw it start; it finished while logged out and is collected before the GE is read. */
	@Test
	public void finishedAwayAndCollectedAtOnce() throws Exception
	{
		begin(42);
		login();
		logout();
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = x.place(V1_ITEM, true, 10, 90, 3, now.get());
		x.logout();
		c.rt.checkV1Soon();
		settle();
		now.addAndGet(600_000);
		game.slots[o.slot] = new Order(V1_ITEM, true, 10, 90);
		game.fill(o.slot, 10);
		game.login(name, true);
		c.rt.read(() -> null).join();
		game.ticks(2);
		game.collect(o.slot);
		rest();
		logout();
		assertUnits("all of it", 10, V1_ITEM);
		assertEquals(1, trades(c, V1_ITEM).size());
	}

	/** Nobody recorded any of it: it isn't known whether it was, so it is left to the GE history import. */
	@Test
	public void anOrderFirstSeenWhenItWasOverIsNotRecorded() throws Exception
	{
		begin(43);
		login();
		logout();
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 10);
		login();
		logout();
		assertUnits("not recorded", 0, ITEM);
	}

	/** 2.0 couldn't start for a session (its offers were kept aside): orders it knew went on meanwhile. */
	@Test
	public void ordersThatWentOnInASessionWithout2() throws Exception
	{
		begin(33);
		login();
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 5);
		game.place(1, 101, true, 10, 50);
		game.fill(1, 5);
		game.place(2, 102, true, 10, 50);
		game.fill(2, 5);
		rest();
		logout();
		close(c);
		now.addAndGet(3_600_000);
		game.fill(0, 5);
		game.slots[2] = null;
		PendingRecorder kept = new PendingRecorder(Filepath.Unchecked.getRooted(root));
		game.plugIn(new GeRecorder.Records()
		{
			@Override
			public V2Runtime runtime()
			{
				return null;
			}

			@Override
			public PendingRecorder kept()
			{
				return kept;
			}

			@Override
			public boolean starting()
			{
				return false;
			}
		}, "kept-");
		game.login(name, true);
		game.ticks(10);
		game.fill(1, 2);
		game.collect(0);
		game.ticks(3);
		game.logout();
		kept.close();
		now.addAndGet(3_600_000);
		c = client();
		plugIn(c);
		login();
		logout();
		assertUnits("went on", 7, 101);
		assertUnits("finished while logged out, seen by the session without 2.0", 10, ITEM);
		assertUnits("ended unseen", 5, 102);
		assertEquals("in the slots it read", com.flippingutilities.v2.model.TradeState.CANCELLED, trades(c, 102).get(0).getState());
	}

	/** The GE history shows 5 of an order 2.0 knows (it ended on mobile), and a whole one placed and collected on mobile. */
	@Test
	public void aGeHistoryRowDoesntFinishTheTradeOfAnotherRow() throws Exception
	{
		begin(34);
		login();
		game.place(5, 555, true, 10, 50);
		game.fill(5, 1);
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 5);
		rest();
		logout();
		now.addAndGet(3_600_000);
		game.slots[0] = null;
		login();
		logout();
		GeHistoryImporter imp = new GeHistoryImporter(() -> c.rt, i -> "item " + i, now::get);
		imp.captured(A, name, java.util.Arrays.asList(new GeHistoryImporter.Entry(ITEM, true, 10, 50),
			new GeHistoryImporter.Entry(ITEM, true, 5, 50)));
		com.flippingutilities.v2.ui.model.GeImportSource.Snapshot tab = imp.tab();
		assertFalse(tab.getRows().get(0).isTracked());
		org.junit.Assert.assertTrue(tab.getRows().get(1).isTracked());
		imp.importRows(tab.getTabId(), java.util.Collections.singleton(0));
		assertUnits("both orders", 15, ITEM);
	}

	/** This PC knew the order at 5 of 10; another PC finished it, and its lines came with the sync. */
	@Test
	public void anOrderFinishedOnAnotherPcStaysFinished() throws Exception
	{
		begin(35);
		login();
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 5);
		rest();
		logout();
		TradeRecord t = trades(c, ITEM).get(0);
		long later = now.addAndGet(600_000);
		c.rt.engine().append(A, java.util.Arrays.asList(
			t.toBuilder().filledQty(10).spent(500).state(com.flippingutilities.v2.model.TradeState.COMPLETE).updatedAt(later).build(),
			com.flippingutilities.v2.model.FillRecord.builder().tradeId(t.getId()).seq(1).account(A).itemId(ITEM).buy(true).qty(5)
				.spent(250).atMin(later).atMax(later).quality(com.flippingutilities.v2.model.Quality.LIVE).build())).join();
		now.addAndGet(600_000);
		game.slots[0] = new Order(101, true, 5, 9);
		login();
		logout();
		t = trades(c, ITEM).get(0);
		assertEquals(com.flippingutilities.v2.model.TradeState.COMPLETE, t.getState());
		assertEquals(10, t.getFilledQty());
		assertUnits("once", 10, ITEM);
	}

	/** 2.0 crashed with fills it hadn't journaled yet; the order goes on in a 1.x client before 2.0 plays again. */
	@Test
	public void anOrderOfACrashedClientGoesOnInA1xClient() throws Exception
	{
		begin(36);
		login();
		game.place(0, V1_ITEM, true, 10, 90);
		game.fill(0, 4);
		c.rt.read(() -> null).join();
		game.close();
		crash(c);
		c = client();
		plugIn(c);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		now.addAndGet(10_000);
		game.slots[0].filled = 7;
		game.slots[0].spent = 630;
		x.snapshot(x.found(0, V1_ITEM, true, 10, 90, 4), 3, now.get());
		x.logout();
		c.rt.checkV1Soon();
		settle();
		assertUnits("once", 7, V1_ITEM);
		login();
		game.fill(0, 3);
		rest();
		logout();
		assertUnits("to its end", 10, V1_ITEM);
		assertEquals(1, trades(c, V1_ITEM).size());
	}

	// ------------------------------------------------------------------ one order

	private void event(int slot, GrandExchangeOfferState s, int filled)
	{
		Order o = game.slots[slot];
		o.filled = filled;
		o.spent = (long) filled * o.price;
		o.state = s;
		game.ticks(1);
		game.plugin.offerChanged(slot, o.copy());
	}

	/** The last fill of a cancelled order comes after the cancel, as a running order or in the cancelled one. */
	private void theCancelIsShownBeforeTheLastFill(boolean runningAgain) throws Exception
	{
		begin(30);
		login();
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 5);
		event(0, GrandExchangeOfferState.CANCELLED_BUY, 5);
		if (runningAgain)
		{
			event(0, GrandExchangeOfferState.BUYING, 6);
		}
		event(0, GrandExchangeOfferState.CANCELLED_BUY, 6);
		game.ticks(3);
		game.collect(0);
		rest();
		game.place(0, ITEM, true, 10, 50); // the next order in the slot is another one, whatever it looks like
		game.fill(0, 6);
		rest();
		logout();
		assertUnits("6 once, then 6 of the next", 12, ITEM);
		assertEquals(2, trades(c, ITEM).size());
	}

	@Test
	public void aFillRacesTheCancel() throws Exception
	{
		theCancelIsShownBeforeTheLastFill(true);
	}

	@Test
	public void aCancelledOrderShowsItsLastFillLate() throws Exception
	{
		theCancelIsShownBeforeTheLastFill(false);
	}

	/** Its tracked state is lost: the order goes on under another id. */
	@Test
	public void aContinuedOrderKeepsWhenItWasCreated() throws Exception
	{
		begin(25);
		login();
		game.place(0, ITEM, true, 10, 50);
		game.fill(0, 2);
		c.rt.read(() -> null).join();
		long created = c.rt.read(() -> c.rt.accountRuntime(A).player.coalescer.activeTrades().get(0).getCreatedAt()).join();
		crash(c);
		game.close();
		Files.deleteIfExists(root.resolve("accounts").resolve(A).resolve("session.json"));
		now.addAndGet(3_600_000);
		c = client();
		plugIn(c);
		login();
		game.fill(0, 2);
		game.ticks(3);
		rest();
		game.fill(0, 2);
		rest();
		logout();
		assertUnits("one order", 6, ITEM);
		assertEquals(1, trades(c, ITEM).size());
		assertEquals(created, trades(c, ITEM).get(0).getCreatedAt());
	}

	// ------------------------------------------------------------------ on in a 1.x client

	/** 2.0 saw the first part of an order, a 1.x client on the profile the rest. */
	@Test
	public void anOrderPlacedIn2GoesOnInA1xClient() throws Exception
	{
		for (V1ClientSim.Flavour flavour : V1ClientSim.Flavour.values())
		{
			tearDownClients();
			clients.clear();
			v1Seen.clear();
			setUpClients();
			begin(29);
			login();
			game.place(0, V1_ITEM, true, 10, 90);
			game.fill(0, 4, 88);
			rest();
			logout();
			V1ClientSim x = new V1ClientSim("1.x", flavour, root, GSON);
			x.login(name);
			now.addAndGet(10_000);
			V1ClientSim.Order o = x.found(0, V1_ITEM, true, 10, 89, 4);
			x.snapshot(o, 3, now.get());
			x.save();
			c.rt.checkV1Soon();
			settle();
			assertUnits(flavour + ": the fills 1.x saw are the order's", 7, V1_ITEM);
			x.snapshot(o, 3, now.addAndGet(1_000));
			x.logout();
			game.slots[0] = null;
			c.rt.checkV1Soon();
			settle();
			assertUnits(flavour + ": to its end", 10, V1_ITEM);
			login();
			logout();
			assertUnits(flavour + ": once", 10, V1_ITEM);
			TradeRecord t = trades(c, V1_ITEM).get(0);
			assertEquals(1, trades(c, V1_ITEM).size());
			assertEquals(com.flippingutilities.v2.model.TradeState.COMPLETE, t.getState());
		}
	}

	/** The 1.x client saw the order being placed: the one 2.0 had in the slot had ended, however alike the two are. */
	@Test
	public void theSameOfferPlacedAgainInA1xClient() throws Exception
	{
		begin(34);
		login();
		game.place(0, V1_ITEM, true, 10, 90);
		game.fill(0, 4);
		rest();
		logout();
		game.slots[0] = null; // cancelled and collected in the 1.x client
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		now.addAndGet(10_000);
		x.place(V1_ITEM, true, 10, 90, 10, now.get());
		x.logout();
		c.rt.checkV1Soon();
		settle();
		login();
		logout();
		assertUnits("4 of the first, 10 of the second", 14, V1_ITEM);
	}
}
