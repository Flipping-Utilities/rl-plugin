package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.runtime.GameSim.Order;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * From the game's events to the journal: every unit the plugin could see is recorded, once. The whole path runs (the
 * events with their quirks, {@link GeRecorder}, the tracker, the runtime, the journal); only the game is simulated
 * ({@link GameSim}).
 */
public class OfferRecordingTest extends MultiClientFixture
{
	static final String A = "9701";
	String name;
	GameSim game;
	Client c;
	int plugins;

	private void begin(long seed) throws Exception
	{
		name = seed(seed, 0, A);
		game = new GameSim(A, now);
		c = client();
		awaitUpgraded(c, name);
		plugIn(c);
	}

	private void plugIn(Client on)
	{
		game.plugIn(over(on), "p" + (++plugins) + "-");
	}

	private static GeRecorder.Records over(Client on)
	{
		return new GeRecorder.Records()
		{
			@Override
			public V2Runtime runtime()
			{
				return on.rt;
			}

			@Override
			public PendingRecorder kept()
			{
				return null;
			}

			@Override
			public boolean starting()
			{
				return false;
			}
		};
	}

	/** Everything asked of the runtimes and of the client thread is done; a few seconds pass. */
	private void rest() throws Exception
	{
		for (int i = 0; i < 3; i++)
		{
			for (Client x : live())
			{
				x.rt.read(() -> null).join();
			}
			game.pump();
			game.ticks(3);
		}
		settle();
	}

	private void logout() throws Exception
	{
		game.logout();
		rest();
	}

	private void login() throws Exception
	{
		game.login(name, true);
		rest();
	}

	/** Units in the journal, by item (tests give each order its own item unless they say otherwise). */
	private Map<Integer, Long> recorded(Client from) throws Exception
	{
		Map<Integer, Long> out = new LinkedHashMap<>();
		List<String> seen = new ArrayList<>();
		from.rt.read(() ->
		{
			from.rt.profile().account(A).loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord)
				{
					FillRecord f = (FillRecord) e.getRecord();
					if (!seen.contains(f.ref()))
					{
						seen.add(f.ref());
						out.merge(f.getItemId(), f.getQty(), Long::sum);
					}
				}
			});
			return null;
		}).join();
		return out;
	}

	private List<TradeRecord> trades(Client from, int item) throws Exception
	{
		Map<String, TradeRecord> out = new LinkedHashMap<>();
		from.rt.read(() ->
		{
			from.rt.profile().account(A).loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord && ((TradeRecord) e.getRecord()).getItemId() == item)
				{
					out.put(((TradeRecord) e.getRecord()).getId(), (TradeRecord) e.getRecord());
				}
			});
			return null;
		}).join();
		return new ArrayList<>(out.values());
	}

	/** The journal's lines about an item, for a failure's message. */
	private String lines(Client from, int item)
	{
		StringBuilder b = new StringBuilder();
		from.rt.read(() ->
		{
			from.rt.profile().account(A).loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord && ((FillRecord) e.getRecord()).getItemId() == item
					|| e.getRecord() instanceof TradeRecord && ((TradeRecord) e.getRecord()).getItemId() == item)
				{
					b.append("\n  ").append(e.getArrivedAt()).append(' ').append(e.getRecord());
				}
			});
			return null;
		}).join();
		return b.toString();
	}

	private long units(int item) throws Exception
	{
		return recorded(c).getOrDefault(item, 0L);
	}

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
			game.slots[o.slot].known = true;
			login();
			game.fill(o.slot, 4);
			game.collect(o.slot);
			rest();
			logout();
			assertEquals(flavour + ": the rest joined it", 10, units(item));
			assertEquals(1, trades(c, item).size());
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

	// ------------------------------------------------------------------ everything at once

	/** Seed 23 once recorded an order twice: its slot was empty at a login whose events still waited. */
	@Test
	public void randomPlayRecordsEveryUnitSeenOnce() throws Exception
	{
		for (Object[] seed : seeds("v2.recording.seed", "v2.recording.seeds", 1, 23, 31))
		{
			random((Long) seed[0], Integer.getInteger("v2.recording.steps", 60));
		}
	}

	/** {@code -Dv2.recording.seed=N} (or {@code seeds=a,b,c}, {@code steps=N}) replays; a failure names its seed. */
	@Test
	@Category(SlowTests.class)
	public void longRandomPlayRecordsEveryUnitSeenOnce() throws Exception
	{
		for (Object[] seed : seeds("v2.recording.seed", "v2.recording.seeds", 2, 3, 4, 5, 6, 7, 8, 9, 23, 41, 42, 43))
		{
			random((Long) seed[0], Integer.getInteger("v2.recording.steps", 150));
		}
	}

	/** Random play over two clients on one profile: hops, logouts, restarts, crashes. */
	private void random(long seed, int steps) throws Exception
	{
		tearDownClients();
		clients.clear();
		v1Seen.clear();
		setUpClients();
		begin(100 + seed);
		Random rnd = new Random(seed);
		int item = 1000;
		StringBuilder log = new StringBuilder("seed " + seed);
		boolean in = false;
		for (int step = 0; step < steps; step++)
		{
			now.addAndGet(1 + rnd.nextInt(120_000));
			int slot = rnd.nextInt(8);
			Order o = game.slots[slot];
			int what = rnd.nextInt(100);
			if (what < 45)
			{
				if (o == null)
				{
					log.append("\n").append(step).append(in ? " place " : " place away ").append(slot).append(" item ").append(item);
					Order placed = game.place(slot, item++, rnd.nextBoolean(), 1 + rnd.nextInt(30), 1 + rnd.nextInt(90));
					placed.known |= in;
				}
				else if (o.active())
				{
					log.append("\n").append(step).append(in ? " fill " : " fill away ").append(slot);
					game.fill(slot, 1 + rnd.nextInt(o.total));
				}
				else
				{
					log.append("\n").append(step).append(in ? " collect " : " collect away ").append(slot);
					game.collect(slot);
				}
			}
			else if (what < 52 && o != null && o.active())
			{
				log.append("\n").append(step).append(" cancel ").append(slot);
				game.cancel(slot);
			}
			else if (what < 62 && in)
			{
				log.append("\n").append(step).append(" hop");
				game.hop();
			}
			else if (what < 80)
			{
				log.append("\n").append(step).append(in ? " logout" : " login").append(" at ").append(now.get());
				if (in)
				{
					rest();
					game.logout();
				}
				else
				{
					game.login(name, rnd.nextBoolean());
				}
				if (in || rnd.nextInt(3) > 0)
				{
					rest(); // else the next events come before the tracker is ready
				}
				in = !in;
			}
			else if (what < 88)
			{
				// the client restarts (cleanly or not); the player logs in again later
				boolean crashed = rnd.nextBoolean();
				log.append("\n").append(step).append(crashed ? " crash" : " restart");
				rest();
				if (in && !crashed)
				{
					game.logout();
				}
				game.plugin = null;
				game.state = net.runelite.api.GameState.LOGIN_SCREEN;
				in = false;
				if (crashed)
				{
					crash(c);
				}
				else
				{
					close(c);
				}
				c = client();
				plugIn(c);
			}
			else if (what < 93 && !in)
			{
				log.append("\n").append(step).append(" another client");
				if (live().size() < 2)
				{
					client();
				}
				c = live().get(0) == c ? live().get(1) : live().get(0);
				plugIn(c);
			}
			else
			{
				log.append("\n").append(step).append(" rest");
				rest();
			}
		}
		rest();
		if (in)
		{
			game.logout();
			rest();
		}
		Client w = writer();
		Map<Integer, Long> got = recorded(w);
		for (Order o : game.orders)
		{
			if (o.seen != (long) got.getOrDefault(o.item, 0L))
			{
				log.append("\njournal:").append(lines(w, o.item));
			}
			assertEquals(o + ", " + log, o.seen, (long) got.getOrDefault(o.item, 0L));
			assertTrue(o + " once, " + log, trades(w, o.item).size() <= 1);
		}
		assertFalse(game.orders.isEmpty());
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
