package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.v2.migration.V1Baseline;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 2.0 clients, 2.0 builds in Classic mode and Plugin Hub release (1.x) clients on one profile for a few hundred random
 * steps (docs/v2/multi-client.md, "Other plugin versions"): logins, switches, trades (1.x orders over several
 * snapshots), sidebars showing another account, saves, restarts, crashes, and clients flipping the Classic switch.
 * Afterwards:
 * <ul>
 * <li>every 2.0 trade is journaled once, and never in its v1 file (WP1: frozen; the fixture checks no 2.0 client
 * wrote a v1 file);</li>
 * <li>every order a 1.x or Classic client saved is journaled once, with the units of its last saved snapshot, whatever
 * ids its snapshots had, and shows at most once in its v1 file (another 1.x client's stale save may drop it there: 2.0
 * no longer writes it back);</li>
 * <li>no held deletions;</li>
 * <li>every v1 file loads in 1.x;</li>
 * <li>every 2.0 client shows what a single fresh client shows.</li>
 * </ul>
 * Runs a fixed list of seeds (CI); {@code -Dv2.mixed.seed=} replays one, {@code -Dv2.mixed.seeds=a,b,c} runs those, and
 * {@code -Dv2.mixed.steps=} lengthens a run.
 */
@Category(SlowTests.class)
@RunWith(Parameterized.class)
public class MixedClientsTest extends MultiClientFixture
{
	@Parameterized.Parameters(name = "seed {0,number,#}")
	public static List<Object[]> seeds()
	{
		return seeds("v2.mixed.seed", "v2.mixed.seeds", 20261216L, 95028L, 102947L, 4242L);
	}

	@Parameterized.Parameter
	public long seed;

	enum Kind
	{
		V2, CLASSIC, RELEASED
	}

	static final int ACCOUNTS = 5;
	/** Slot 0 always runs 2.0; the others start as listed and may flip the Classic switch (V2 ↔ CLASSIC). */
	static final Kind[] START = {Kind.V2, Kind.V2, Kind.V2, Kind.V2, Kind.CLASSIC, Kind.CLASSIC, Kind.RELEASED, Kind.RELEASED};

	final String[] hashes = new String[ACCOUNTS];
	final String[] names = new String[ACCOUNTS];
	final Kind[] kind = START.clone();
	final Client[] v2 = new Client[START.length];
	final V1ClientSim[] v1 = new V1ClientSim[START.length];
	final String[] at = new String[START.length];
	/** 2.0 trades: account → id → units. */
	final Map<String, Map<String, Long>> expected = new HashMap<>();
	/** Every order a 1.x client placed. */
	final List<V1ClientSim.Order> orders = new ArrayList<>();
	final List<V1ClientSim> sims = new ArrayList<>();
	final Map<String, Integer> counts = new TreeMap<>();
	int trades;
	int step;
	int cur;
	final StringBuilder trace = new StringBuilder();

	void count(String what)
	{
		count(what, "");
	}

	/** Counts a step and traces it ({@code build/ten-clients/mixed-trace.txt}). */
	void count(String what, String detail)
	{
		counts.merge(what, 1, Integer::sum);
		trace.append(step).append(" slot ").append(cur).append(' ').append(kind[cur]).append(' ').append(what)
			.append(detail).append(" at ").append(at[cur]).append('\n');
	}

	int indexOfName(String name)
	{
		return Arrays.asList(names).indexOf(name);
	}

	V1ClientSim sim(int i, Kind k)
	{
		V1ClientSim s = new V1ClientSim("slot " + i, k == Kind.RELEASED ? V1ClientSim.Flavour.RELEASED
			: V1ClientSim.Flavour.CLASSIC, root, GSON);
		sims.add(s);
		return s;
	}

	void start(int i)
	{
		at[i] = null;
		if (kind[i] == Kind.V2)
		{
			v2[i] = client();
			v1[i] = null;
		}
		else
		{
			v1[i] = sim(i, kind[i]);
			v2[i] = null;
		}
	}

	void stop(int i, boolean crash)
	{
		if (v2[i] != null)
		{
			if (crash)
			{
				crash(v2[i]);
			}
			else
			{
				close(v2[i]);
			}
		}
		else if (!crash)
		{
			closeOrders(i);
			v1[i].close();
		}
		else
		{
			// the orders go on in the game, but nothing records them any more (what reached the file is checked)
			v1[i].orders.forEach(o -> o.complete = true);
		}
		at[i] = null;
	}

	/** 1.x orders end before their account leaves the client (the test keeps each order in one client). */
	void closeOrders(int i)
	{
		V1ClientSim s = v1[i];
		if (s == null || s.loggedIn == null)
		{
			return;
		}
		for (V1ClientSim.Order o : s.orders)
		{
			if (!o.complete && o.account.equals(s.loggedIn))
			{
				now.addAndGet(1_000);
				s.snapshot(o, o.total - o.filled, true, now.get());
			}
		}
	}

	void login(int i, int a)
	{
		for (int j = 0; j < at.length; j++)
		{
			if (j != i && hashes[a].equals(at[j]))
			{
				// the game lets an account be logged in once: the other session ends (logout event there) and the
				// writer writes what it played to the v1 file while this one loads in (seconds). Two 2.0 clients on one
				// account for a moment (a closing client) are covered by TenClientsTest
				int was = cur;
				cur = j;
				count("kicked");
				logout(j);
				cur = was;
				secondsPass();
			}
		}
		count(at[i] == null ? "login" : "switch");
		if (v2[i] != null)
		{
			v2[i].rt.onLogin(hashes[a], names[a], now.get());
		}
		else
		{
			closeOrders(i);
			v1[i].login(names[a]);
		}
		at[i] = hashes[a];
	}

	void logout(int i)
	{
		count("logout");
		if (v2[i] != null)
		{
			v2[i].rt.onLogout(at[i]);
			v2[i].rt.syncNow().join(); // the logout runs on its ledger thread (ms in practice)
		}
		else
		{
			closeOrders(i);
			v1[i].logout();
		}
		at[i] = null;
	}

	void trade(int i, Random rnd)
	{
		long qty = 1 + rnd.nextInt(20);
		long price = 9_000 + rnd.nextInt(2_000);
		boolean buy = rnd.nextBoolean();
		if (v2[i] != null)
		{
			String id = "t" + (trades++);
			v2[i].rt.observe(at[i], trade(id, buy, qty, qty * price, now.get()), now.get(), now.get(), Quality.LIVE);
			expected.computeIfAbsent(at[i], k -> new HashMap<>()).put(id, qty);
			count("2.0 trade", " " + id);
			return;
		}
		V1ClientSim s = v1[i];
		List<V1ClientSim.Order> open = new ArrayList<>();
		for (V1ClientSim.Order o : s.orders)
		{
			if (!o.complete && o.account.equals(s.loggedIn))
			{
				open.add(o);
			}
		}
		if (!open.isEmpty() && rnd.nextBoolean())
		{
			V1ClientSim.Order o = open.get(rnd.nextInt(open.size()));
			s.snapshot(o, 1 + rnd.nextInt(Math.max(1, o.total - o.filled)), rnd.nextInt(6) == 0, now.get());
			count(kind[i] + " snapshot", " " + o.uuids + " " + o.filled + "/" + o.total + (o.complete ? " done" : ""));
			return;
		}
		int total = (int) qty + rnd.nextInt(10);
		V1ClientSim.Order o = s.place(1000 + rnd.nextInt(4), buy, total, price, rnd.nextInt(total + 1), now.get(), orders);
		if (o != null)
		{
			orders.add(o);
			count(kind[i] + " order", " " + o.uuids + " " + o.filled + "/" + o.total);
		}
	}

	/** Every 2.0 client ticks (the writer imports v1 files at once), every 1.x client's watcher runs. */
	void settleAll()
	{
		for (int round = 0; round < 3; round++)
		{
			for (Client c : live())
			{
				c.rt.checkV1Soon();
				c.rt.syncNow().join();
			}
			watchAll();
		}
	}

	/**
	 * A step lasts a few seconds: every 1.x client's watcher has reloaded what another client wrote (at once), and the
	 * writer has imported what 1.x saved and written back what it owed (2 s), which the watchers reloaded in turn.
	 */
	void secondsPass()
	{
		watchAll();
		Client w = writer();
		if (w != null)
		{
			w.rt.checkV1Soon();
			w.rt.syncNow().join();
			watchAll();
		}
	}

	void watchAll()
	{
		for (V1ClientSim s : v1)
		{
			if (s != null)
			{
				s.watch();
				for (String e : s.events)
				{
					trace.append(step).append("   ").append(e).append('\n');
				}
				s.events.clear();
			}
		}
	}

	int pick(int i, Random rnd)
	{
		List<Integer> free = new ArrayList<>();
		for (int a = 0; a < ACCOUNTS; a++)
		{
			boolean taken = false;
			for (int j = 0; j < at.length; j++)
			{
				taken |= j != i && hashes[a].equals(at[j]);
			}
			if (!taken)
			{
				free.add(a);
			}
		}
		if (free.isEmpty() || rnd.nextInt(12) == 0)
		{
			return rnd.nextInt(ACCOUNTS);
		}
		return free.get(rnd.nextInt(free.size()));
	}

	@Test
	public void mixedVersionsOnOneProfile() throws Exception
	{
		int steps = Integer.getInteger("v2.mixed.steps", 300);
		Random rnd = new Random(seed);
		V1ClientSim.UUIDS.set(0);
		for (int a = 0; a < ACCOUNTS; a++)
		{
			hashes[a] = String.valueOf(6001 + a);
			names[a] = seed(200 + a, 12, hashes[a]);
		}
		start(0);
		for (String n : names)
		{
			awaitUpgraded(v2[0], n);
		}
		for (int i = 1; i < START.length; i++)
		{
			start(i);
		}
		long t0 = System.nanoTime();
		for (step = 0; step < steps; step++)
		{
			now.addAndGet(1_000 + rnd.nextInt(30_000));
			int i = rnd.nextInt(START.length);
			cur = i;
			int roll = rnd.nextInt(100);
			if (roll < 35)
			{
				if (at[i] == null)
				{
					login(i, pick(i, rnd));
				}
				trade(i, rnd);
			}
			else if (roll < 47)
			{
				login(i, pick(i, rnd));
			}
			else if (roll < 55)
			{
				if (at[i] != null)
				{
					logout(i);
				}
			}
			else if (roll < 59)
			{
				count("restart");
				stop(i, false);
				start(i);
			}
			else if (roll < 61 && i != 0)
			{
				count("crash");
				stop(i, true);
				start(i);
			}
			else if (roll < 64 && i != 0 && kind[i] != Kind.RELEASED)
			{
				// the Classic switch: 2.0 stops and 1.x reloads the files 2.0 wrote (V2Integration.stopKeepingSession),
				// or 2.0 starts over what 1.x saved
				count(kind[i] == Kind.V2 ? "classic on" : "classic off");
				stop(i, false);
				kind[i] = kind[i] == Kind.V2 ? Kind.CLASSIC : Kind.V2;
				start(i);
			}
			else if (roll < 70 && v1[i] != null)
			{
				String shown = names[rnd.nextInt(ACCOUNTS)];
				count("1.x sidebar shows another account", " " + shown);
				v1[i].view(shown);
			}
			else if (roll < 76 && v1[i] != null)
			{
				count("1.x periodic save", " " + v1[i].unsaved);
				v1[i].save();
			}
			else if (roll < 80)
			{
				Client w = writer();
				if (w != null)
				{
					count("minute tick");
					w.rt.tickNow().join();
				}
			}
			else if (roll < 86)
			{
				settleAll();
			}
			else if (v2[i] != null)
			{
				v2[i].rt.checkV1Soon();
				v2[i].rt.syncNow().join();
			}
			secondsPass();
		}
		long loopMs = (System.nanoTime() - t0) / 1_000_000;

		// every client logs out; 1.x clients save and close; each account is played once more in 2.0
		for (int i = 0; i < START.length; i++)
		{
			if (at[i] != null)
			{
				logout(i);
			}
			if (v1[i] != null)
			{
				v1[i].close();
				v1[i] = null;
			}
			secondsPass();
		}
		for (Client c : live())
		{
			c.rt.read(() -> null).join();
		}
		settleAll();
		for (int a = 0; a < ACCOUNTS; a++)
		{
			now.addAndGet(1_000);
			v2[0].rt.onLogin(hashes[a], names[a], now.get());
			v2[0].rt.syncNow().join();
			settleAll();
			v2[0].rt.onLogout(hashes[a]);
			v2[0].rt.read(() -> null).join();
		}
		settleAll();
		Client w = writer();
		assertNotNull("a writer", w);
		w.rt.tickNow().join();
		settleAll();
		w.rt.tickNow().join();
		settleAll();

		Map<String, String> views = new LinkedHashMap<>();
		for (Client c : live())
		{
			views.put(c.toString(), view(c.rt));
		}
		for (Client c : live())
		{
			if (c != w)
			{
				close(c);
			}
		}
		close(w);
		Client fresh = client();
		String expectedView = view(fresh.rt);
		TenClientsTest.dump("mixed-" + seed + "-fresh", expectedView);
		TenClientsTest.dump("mixed-" + seed + "-trace", trace.toString());
		List<String> differ = new ArrayList<>();
		for (Map.Entry<String, String> e : views.entrySet())
		{
			if (!expectedView.equals(e.getValue()))
			{
				differ.add(e.getKey());
				TenClientsTest.dump("mixed-" + seed + "-" + e.getKey().replace(' ', '-').replace("(", "").replace(")", ""), e.getValue());
			}
		}

		List<String> problems = new ArrayList<>();
		int checked = 0;
		for (int a = 0; a < ACCOUNTS; a++)
		{
			Map<String, Long> got = filled(fresh.rt, hashes[a]);
			Map<String, TradeRecord> latest = OtherVersionsTest.trades(fresh.rt, hashes[a]);
			java.nio.file.Path file = root.resolve(names[a] + ".json");
			Map<String, Integer> inFile = offersInFile(file);
			for (Map.Entry<String, Long> e : expected.getOrDefault(hashes[a], Collections.emptyMap()).entrySet())
			{
				checked++;
				if (!e.getValue().equals(got.get(e.getKey())))
				{
					problems.add(names[a] + ": 2.0 trade " + e.getKey() + " journaled " + got.get(e.getKey()) + ", want " + e.getValue());
				}
				if (inFile.containsKey(e.getKey()))
				{
					problems.add(names[a] + ": 2.0 trade " + e.getKey() + " written into the frozen v1 file");
				}
			}
			for (V1ClientSim.Order o : orders)
			{
				if (!o.account.equals(names[a]))
				{
					continue;
				}
				checked++;
				long units = OtherVersionsTest.units(got, o);
				int live = OtherVersionsTest.liveTrades(latest, o);
				int shown = 0;
				for (String id : o.uuids)
				{
					shown += inFile.getOrDefault(id, 0);
				}
				if (o.saved == 0)
				{
					if (units != 0 || live > 1)
					{
						problems.add(names[a] + ": unsaved order " + o.uuids + " journaled " + units + " in " + live);
					}
					continue;
				}
				if (units != o.saved || live != 1)
				{
					problems.add(names[a] + ": order " + o.uuids + " journaled " + units + " units in " + live
						+ " trades, want " + o.saved + " in 1");
				}
				if (shown > 1)
				{
					problems.add(names[a] + ": order " + o.uuids + " shows " + shown + " times in the v1 file");
				}
			}
		}
		boolean held = OtherVersionsTest.held(fresh.rt);
		int dropped = 0;
		int droppedBy2 = 0;
		int stale = 0;
		for (V1ClientSim s : sims)
		{
			dropped += s.droppedByReload;
			droppedBy2 += s.droppedBy2;
			stale += s.staleSaves;
		}
		System.out.println("mixed clients, seed " + seed + ", " + steps + " steps in " + loopMs + " ms: " + counts
			+ ", orders " + orders.size() + ", checked " + checked + ", 1.x stale saves " + stale
			+ ", 1.x offers dropped by a reload " + dropped + " (" + droppedBy2 + " by a 2.0 write)");
		problems.forEach(System.out::println);
		assertEquals("clients that don't show what a fresh open shows", Collections.emptyList(), differ);
		assertEquals("1.x offers a 2.0 write made 1.x drop (it reloads the file it plays)", 0, droppedBy2);
		assertEquals("trades lost or doubled, or 2.0 trades in a v1 file", Collections.emptyList(), problems);
		assertTrue("no held deletions", !held);
	}

	/** Offers per id in a v1 file, read the way 1.x loads it (fails if 1.x couldn't load it). */
	static Map<String, Integer> offersInFile(java.nio.file.Path file) throws java.io.IOException
	{
		AccountData d = V1Baseline.load(Filepath.Unchecked.getRooted(file), GSON);
		assertNotNull("1.x loads " + file.getFileName(), d);
		Map<String, Integer> out = new HashMap<>();
		for (FlippingItem i : d.getTrades())
		{
			for (OfferEvent o : i.getHistory().getCompressedOfferEvents())
			{
				if (o.getUuid() != null)
				{
					out.merge(o.getUuid(), 1, Integer::sum);
				}
			}
		}
		return out;
	}
}
