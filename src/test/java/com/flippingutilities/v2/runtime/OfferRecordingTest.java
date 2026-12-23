package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.runtime.GameSim.Order;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * From the game's events to the journal: every unit the plugin could see is recorded, once. The whole path runs (the
 * events with their quirks, {@link GeRecorder}, the tracker, the runtime, the journal); only the game is simulated
 * ({@link GameSim}).
 */
public class OfferRecordingTest extends RecordingFixture
{
	// ------------------------------------------------------------------ one situation each

	@Test
	public void anOrderFromStartToCollect() throws Exception
	{
		begin(1);
		login();
		game.place(0, 100, true, 10, 50);
		game.ticks(5);
		game.fill(0, 4);
		game.ticks(5);
		game.fill(0, 6);
		game.collect(0);
		rest();
		logout();
		assertEquals(10, units(100));
		List<TradeRecord> t = trades(c, 100);
		assertEquals(1, t.size());
		assertEquals(TradeState.COMPLETE, t.get(0).getState());
		assertEquals(500, t.get(0).getSpent());
	}

	/** A finished offer that isn't collected is sent again by every hop and login. */
	@Test
	public void finishedOffersNotCollectedSurviveHopsAndLoginsOnce() throws Exception
	{
		begin(2);
		login();
		game.place(0, 100, true, 10, 50);
		game.fill(0, 10);
		game.place(1, 101, false, 4, 90);
		game.fill(1, 2);
		game.cancel(1);
		rest();
		int shown = game.shown.size();
		for (int i = 0; i < 4; i++)
		{
			game.hop();
			rest();
		}
		assertEquals("nothing new to show, announce or record", shown, game.shown.size());
		logout();
		login();
		game.hop();
		rest();
		logout();
		assertEquals(10, units(100));
		assertEquals(2, units(101));
		assertEquals(1, trades(c, 100).size());
		assertEquals(1, trades(c, 101).size());
	}

	@Test
	public void anOfferThatFilledDuringAHopGoesOn() throws Exception
	{
		begin(3);
		login();
		game.place(0, 100, true, 10, 50);
		game.fill(0, 3);
		game.slots[0].filled = 7; // while the client was between worlds
		game.hop();
		game.fill(0, 3);
		rest();
		logout();
		assertEquals(10, units(100));
		assertEquals(1, trades(c, 100).size());
	}

	/** Cancelled on mobile and listed again at another price, same item and size: two orders. */
	@Test
	public void anOfferCancelledAndListedAgainWhileLoggedOutIsAnotherOne() throws Exception
	{
		begin(4);
		login();
		game.place(0, 100, true, 10, 50);
		game.fill(0, 4);
		rest();
		logout();
		now.addAndGet(3_600_000);
		game.slots[0] = null;
		game.place(0, 100, true, 10, 55);
		game.fill(0, 6);
		login();
		game.fill(0, 1);
		rest();
		logout();
		assertEquals("4 of the first, 7 of the second", 11, units(100));
		List<TradeRecord> t = trades(c, 100);
		assertEquals(2, t.size());
		assertEquals(TradeState.CANCELLED, t.get(0).getState());
		assertEquals(4, t.get(0).getFilledQty());
		assertEquals(7, t.get(1).getFilledQty());
	}

	/** Filled and finished while logged out: recorded at login with an uncertain time. */
	@Test
	public void anOfferCompletedWhileLoggedOutIsRecordedAsOffline() throws Exception
	{
		begin(5);
		login();
		game.place(0, 100, true, 10, 50); // nothing filled yet
		game.place(1, 101, true, 10, 50);
		game.fill(1, 4);
		rest();
		long out = now.get();
		logout();
		now.addAndGet(3_600_000);
		game.fill(0, 10);
		game.fill(1, 6);
		login();
		logout();
		assertEquals(10, units(100));
		assertEquals(10, units(101));
		List<FillRecord> offline = new ArrayList<>();
		c.rt.read(() ->
		{
			c.rt.profile().account(A).loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord && ((FillRecord) e.getRecord()).getQuality() == Quality.OFFLINE)
				{
					offline.add((FillRecord) e.getRecord());
				}
			});
			return null;
		}).join();
		assertEquals(2, offline.size());
		for (FillRecord f : offline)
		{
			assertTrue("some time since the logout", f.getAtMin() >= out && f.getAtMax() - f.getAtMin() >= 3_500_000);
		}
	}

	/** No login event is sent then: the GE is read. */
	@Test
	public void thePluginTurnedOnWhileLoggedIn() throws Exception
	{
		begin(6);
		login();
		game.place(0, 100, true, 10, 50);
		game.fill(0, 2);
		rest();
		// turned off: 2.0 stops, the game goes on
		game.plugin = null;
		close(c);
		now.addAndGet(600_000);
		game.fill(0, 3);
		game.place(1, 101, true, 10, 50);
		game.fill(1, 5);
		game.place(2, 102, false, 3, 70);
		game.slots[2].known = false;
		// on again
		c = client();
		plugIn(c);
		game.plugin.login(A, name);
		rest();
		assertEquals("read off the GE", 5, game.plugin.tracker().slot(0).getFilledQty());
		game.fill(0, 5);
		game.fill(1, 1);
		game.fill(2, 3);
		rest();
		logout();
		assertEquals(10, units(100));
		assertEquals(1, trades(c, 100).size());
		assertEquals(6, units(101));
		assertEquals(3, units(102));
	}

	/** The session file wasn't saved before the crash: the order is recognised by its slot. */
	@Test
	public void aCrashRightAfterAnOfferStartedLosesAndDoublesNothing() throws Exception
	{
		begin(7);
		login();
		game.place(0, 100, true, 10, 50);
		game.fill(0, 4);
		c.rt.read(() -> null).join();
		crash(c);
		game.plugin = null;
		game.state = net.runelite.api.GameState.LOGIN_SCREEN;
		game.fill(0, 2);
		c = client();
		plugIn(c);
		login();
		game.fill(0, 4);
		rest();
		logout();
		assertEquals(10, units(100));
		assertEquals(1, trades(c, 100).size());
	}

	/** The Plugin Hub release runs on the same profile: it saw the first part of an order, 2.0 sees the rest. */
	@Test
	public void anOfferStartedInA1xClientGoesOnIn2() throws Exception
	{
		begin(8);
		login(); // 2.0 has played the account before: its slots.json exists
		game.place(1, 101, true, 5, 50);
		game.fill(1, 1);
		rest();
		logout();
		for (V1ClientSim.Flavour flavour : V1ClientSim.Flavour.values())
		{
			int item = flavour == V1ClientSim.Flavour.RELEASED ? 1333 : 1334;
			V1ClientSim x = new V1ClientSim("1.x " + flavour, flavour, root, GSON);
			x.login(name);
			now.addAndGet(10_000);
			V1ClientSim.Order o = x.place(item, true, 10, 9_000, 3, now.get());
			x.logout();
			c.rt.checkV1Soon();
			settle();
			assertEquals("imported", 3, units(item));

			now.addAndGet(600_000);
			game.slots[o.slot] = new Order(item, true, 10, 9_000);
			game.slots[o.slot].filled = 6;
			game.slots[o.slot].spent = 6 * 9_000;
			game.slots[o.slot].known = true;
			login();
			assertEquals("one id for the order", o.uuids.iterator().next(), game.plugin.tracker().slot(o.slot).getId());
			game.fill(o.slot, 4);
			game.collect(o.slot);
			rest();
			logout();
			assertEquals(flavour + ": the rest joined it", 10, units(item));
			assertEquals(1, trades(c, item).size());
			assertTrue("the overlay speaks of that trade too", game.shown.stream().noneMatch(r -> r.getSlot() != null
				&& r.getSlot().getItemId() == item && r.getSlot().getFilledQty() == 10 && !r.getSlot().getId().equals(o.uuids.iterator().next())));
		}
	}

	/** As above, finished while nobody watched. */
	@Test
	public void anOfferStartedInA1xClientAndFinishedWhileLoggedOut() throws Exception
	{
		begin(9);
		login();
		logout();
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = x.place(1333, true, 10, 9_000, 3, now.get());
		x.logout();
		c.rt.checkV1Soon();
		settle();
		now.addAndGet(600_000);
		game.slots[o.slot] = new Order(1333, true, 10, 9_000);
		game.fill(o.slot, 10);
		login();
		logout();
		assertEquals(10, units(1333));
		assertEquals(TradeState.COMPLETE, trades(c, 1333).get(0).getState());
	}

	/**
	 * A known limit (docs/v2/w11-strip-spike.md, "An order begun elsewhere"). 1.x doesn't save the price an order was
	 * listed at. Cancelled and listed again while logged out, same slot, item and size, the new order is told apart from
	 * the 1.x one only by what that one paid: a buy that paid 90 each wasn't listed at 80, but it can have been listed at
	 * 100. Then the two count as one order, and the first one's units are lost. The other guess would count units twice.
	 */
	@Test
	public void anOfferFrom1xListedAgainWhileLoggedOutIsToldApartByWhatItPaid() throws Exception
	{
		begin(14);
		int item = 1333;
		for (int listedAgainAt : new int[]{80, 100, 80})
		{
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.login(name);
			now.addAndGet(10_000);
			V1ClientSim.Order o = x.place(++item, true, 10, 90, 3, now.get());
			x.logout();
			c.rt.checkV1Soon();
			settle();
			now.addAndGet(600_000);
			game.place(o.slot, item, true, 10, listedAgainAt);
			game.fill(o.slot, 5);
			login();
			logout();
			boolean toldApart = listedAgainAt < 90;
			assertEquals("listed again at " + listedAgainAt + lines(c, item), toldApart ? 8 : 5, units(item));
			assertEquals(toldApart ? 2 : 1, trades(c, item).size());
			game.slots[o.slot] = null;
		}
	}

	@Test
	public void aSeasonalWorldsGeIsIgnored() throws Exception
	{
		begin(10);
		login();
		game.place(0, 100, true, 10, 50);
		game.fill(0, 4);
		rest();
		logout();
		Order main = game.slots[0];
		game.seasonal = true;
		game.slots[0] = null;
		game.place(3, 103, true, 10, 5);
		login();
		assertNull("nothing tracked", game.plugin.tracker());
		game.fill(3, 10);
		rest();
		game.logout();
		game.seasonal = false;
		game.slots[3] = null;
		game.slots[0] = main;
		login();
		game.fill(0, 6);
		rest();
		logout();
		assertEquals(0, units(103));
		assertEquals(10, units(100));
		assertEquals("still one order: the seasonal GE didn't end it", 1, trades(c, 100).size());
	}

	/** A login while 2.0 waits to start (another history folder is let go first): nothing is lost meanwhile. */
	@Test
	public void aLoginBefore2StartedWaitsForIt() throws Exception
	{
		begin(11);
		login();
		game.place(0, 100, true, 10, 50);
		game.fill(0, 4);
		rest();
		logout();
		boolean[] up = {false};
		game.plugIn(new GeRecorder.Records()
		{
			@Override
			public V2Runtime runtime()
			{
				return up[0] ? c.rt : null;
			}

			@Override
			public PendingRecorder kept()
			{
				return null;
			}

			@Override
			public boolean starting()
			{
				return !up[0];
			}
		}, "late-");
		login();
		assertNull(game.plugin.tracker());
		game.fill(0, 1);
		game.place(1, 101, true, 3, 9);
		game.fill(1, 3);
		up[0] = true;
		game.plugin.resume();
		rest();
		game.fill(0, 5);
		rest();
		logout();
		assertEquals(10, units(100));
		assertEquals("its id came back from session.json", 1, trades(c, 100).size());
		assertEquals(3, units(101));
	}

	private GeRecorder.Records starting(boolean[] up)
	{
		return new GeRecorder.Records()
		{
			@Override
			public V2Runtime runtime()
			{
				return up[0] ? c.rt : null;
			}

			@Override
			public PendingRecorder kept()
			{
				return null;
			}

			@Override
			public boolean starting()
			{
				return !up[0];
			}
		};
	}

	/** Logged in and out again before 2.0 runs, then in again. */
	@Test
	public void aVisitOverBefore2StartedIsRecorded() throws Exception
	{
		begin(15);
		boolean[] up = {false};
		game.plugIn(starting(up), "late-");
		game.login(name, true);
		game.place(0, 100, true, 10, 50);
		game.fill(0, 4);
		game.ticks(10);
		game.logout();
		long left = now.get();
		now.addAndGet(600_000);
		game.login(name, false);
		game.fill(0, 1);
		up[0] = true;
		game.plugin.resume();
		rest();
		assertEquals("the first visit ended when it did", left, (long) c.rt.read(() -> c.rt.accountRuntime(A).lastLogoutAt()).join());
		game.fill(0, 5);
		rest();
		logout();
		assertUnits("both visits", 10, 100);
		assertEquals(1, trades(c, 100).size());
	}

	/** The client closes before 2.0 runs: the offers are there at its next start. */
	@Test
	public void theClientClosesBefore2Started() throws Exception
	{
		begin(16);
		game.plugIn(starting(new boolean[1]), "late-");
		game.login(name, true);
		game.place(0, 100, true, 10, 50);
		game.fill(0, 4);
		GeRecorder closing = game.plugin;
		assertTrue(closing.hasWaiting());
		PendingRecorder kept = new PendingRecorder(net.runelite.client.util.Filepath.Unchecked.getRooted(root));
		closing.keep(kept);
		kept.close();
		assertFalse(closing.hasWaiting());
		game.close();
		close(c);
		c = client();
		plugIn(c);
		login();
		game.fill(0, 6);
		rest();
		logout();
		assertUnits("both sessions", 10, 100);
		assertEquals(1, trades(c, 100).size());
	}

	/** An ironman (not tracked) was logged in before: its offers never reach the next account. */
	@Test
	public void anUntrackedAccountsOffersAreDropped() throws Exception
	{
		begin(12);
		game.state = net.runelite.api.GameState.LOGGED_IN;
		game.place(0, 100, true, 10, 50); // no login call: the plugin doesn't track it
		game.fill(0, 10);
		game.state = net.runelite.api.GameState.LOGIN_SCREEN;
		game.plugin.loginScreen();
		game.slots[0] = null;
		login();
		logout();
		assertEquals(0, units(100));
	}

	/** What the tracker shows is what it gave to the journal (the overlay and the ledger speak of the same order). */
	@Test
	public void theTrackersIdsAreTheJournals() throws Exception
	{
		begin(13);
		login();
		game.place(0, 100, true, 10, 50);
		game.fill(0, 4);
		rest();
		GeOfferTracker t = game.plugin.tracker();
		String id = t.slot(0).getId();
		logout();
		login();
		assertEquals(id, game.plugin.tracker().slot(0).getId());
		logout();
		assertEquals(id, trades(c, 100).get(0).getId());
	}
}
