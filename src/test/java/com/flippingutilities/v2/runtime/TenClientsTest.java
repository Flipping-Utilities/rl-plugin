package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.Quality;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Ten RuneLite clients on one profile for a few hundred random steps (docs/v2/multi-client.md): logins, account
 * switches, two clients briefly on one account, choices made in any client, restarts and crashes. Afterwards no trade
 * is lost or counted twice, every client shows what a single fresh client shows, and no v1 file is written (WP1: frozen;
 * the fixture checks every file's mtime and content).
 * Runs a fixed list of seeds (CI); {@code -Dv2.tenClients.seed=} replays one, {@code -Dv2.tenClients.seeds=a,b,c} runs
 * those, and {@code -Dv2.tenClients.steps=} lengthens a run.
 */
@Category(SlowTests.class)
@RunWith(Parameterized.class)
public class TenClientsTest extends MultiClientFixture
{
	static final int CLIENTS = 10, ACCOUNTS = 6;

	/** 95028 and 102947 used to fail on Linux (a follower's derivation, and a group member's saved lots). */
	@Parameterized.Parameters(name = "seed {0,number,#}")
	public static List<Object[]> seeds()
	{
		return seeds("v2.tenClients.seed", "v2.tenClients.seeds", 20261216L, 95028L, 102947L, 7L, 31337L, 271828L);
	}

	@Parameterized.Parameter
	public long seed;

	final String[] hashes = new String[ACCOUNTS];
	final String[] names = new String[ACCOUNTS];
	final Client[] slot = new Client[CLIENTS];
	final String[] at = new String[CLIENTS];
	/** account → trade id → units. */
	final Map<String, Map<String, Long>> expected = new HashMap<>();
	final Map<String, Integer> counts = new java.util.TreeMap<>();
	int trades, step = -1, cur;
	/** Every step ({@code build/ten-clients/<seed>-trace.txt}): which client did what, on which account. */
	final StringBuilder trace = new StringBuilder();

	void count(String what)
	{
		count(what, "");
	}

	void count(String what, String detail)
	{
		counts.merge(what, 1, Integer::sum);
		trace.append(step).append(" slot ").append(cur).append(' ').append(slot[cur]).append(' ').append(at[cur])
			.append(": ").append(what).append(detail).append('\n');
	}

	int indexOf(String hash)
	{
		return Arrays.asList(hashes).indexOf(hash);
	}

	void login(int i, String hash)
	{
		boolean taken = false;
		for (int j = 0; j < CLIENTS; j++)
		{
			taken |= j != i && hash.equals(at[j]);
		}
		count(taken ? "login on an account open elsewhere" : at[i] != null ? "switch" : "login");
		at[i] = hash;
		slot[i].rt.onLogin(hash, names[indexOf(hash)], now.get());
	}

	void logout(int i)
	{
		count("logout");
		slot[i].rt.onLogout(at[i]);
		at[i] = null;
	}

	void trade(int i, Random rnd)
	{
		String id = "t" + (trades++);
		boolean buy = rnd.nextBoolean();
		long qty = 1 + rnd.nextInt(20);
		long price = 9_000 + rnd.nextInt(2_000);
		slot[i].rt.observe(at[i], trade(id, buy, qty, qty * price, now.get()), now.get(), now.get(), Quality.LIVE);
		expected.computeIfAbsent(at[i], k -> new HashMap<>()).put(id, qty);
		count("trade", " " + id);
	}

	void choice(int i, Random rnd)
	{
		// regroup accounts from whichever client: it becomes the writer first
		List<String> members = new ArrayList<>(Arrays.asList(hashes[0], hashes[1]));
		if (rnd.nextBoolean())
		{
			members.add(hashes[2]);
		}
		GroupRecord g = GroupRecord.builder().id("g1").name("mains").members(members).modifiedAt(now.get()).build();
		slot[i].rt.engine().append(members.get(0), Collections.singletonList(g)).join();
		assertTrue("a choice makes its client the writer", slot[i].rt.isWriter());
		count("choice");
	}

	@Test
	public void tenClientsWithSwitchesRestartsAndCrashes() throws Exception
	{
		int steps = Integer.getInteger("v2.tenClients.steps", 300);
		Random rnd = new Random(seed);
		for (int a = 0; a < ACCOUNTS; a++)
		{
			hashes[a] = String.valueOf(2001 + a);
			names[a] = seed(100 + a, 12, hashes[a]);
		}
		slot[0] = client();
		for (String n : names)
		{
			awaitUpgraded(slot[0], n);
		}
		for (int i = 1; i < CLIENTS; i++)
		{
			slot[i] = client();
		}
		long t0 = System.nanoTime();
		for (int step = 0; step < steps; step++)
		{
			now.addAndGet(1_000 + rnd.nextInt(30_000));
			int i = rnd.nextInt(CLIENTS);
			int roll = rnd.nextInt(100);
			this.step = step;
			cur = i;
			if (roll < 35)
			{
				if (at[i] == null)
				{
					login(i, pick(i, rnd));
				}
				trade(i, rnd);
			}
			else if (roll < 50)
			{
				login(i, pick(i, rnd));
			}
			else if (roll < 60)
			{
				if (at[i] != null)
				{
					logout(i);
				}
			}
			else if (roll < 65)
			{
				count("restart");
				close(slot[i]);
				slot[i] = client();
				at[i] = null;
			}
			else if (roll < 69)
			{
				count("crash");
				crash(slot[i]);
				slot[i] = client();
				at[i] = null;
			}
			else if (roll < 74)
			{
				choice(i, rnd);
			}
			else if (roll < 80)
			{
				settle();
			}
			else
			{
				slot[i].rt.syncNow().join();
			}
		}
		long loopMs = (System.nanoTime() - t0) / 1_000_000;

		// everyone logs out; then each account is played once more, so a crashed waiting player's trades are folded in
		for (int i = 0; i < CLIENTS; i++)
		{
			if (at[i] != null)
			{
				logout(i);
			}
		}
		for (Client c : live())
		{
			c.rt.read(() -> null).join();
		}
		for (int a = 0; a < ACCOUNTS; a++)
		{
			now.addAndGet(1_000);
			slot[0].rt.onLogin(hashes[a], names[a], now.get());
			slot[0].rt.syncNow().join();
			settle();
			slot[0].rt.onLogout(hashes[a]);
			slot[0].rt.read(() -> null).join();
		}
		settle();
		settle();

		Client w = writer();
		assertNotNull("a writer", w);
		String writerView = view(w.rt);
		Map<String, String> views = new java.util.LinkedHashMap<>();
		for (Client c : live())
		{
			views.put(c.toString(), view(c.rt));
		}

		// a single client opening the profile afresh
		for (Client c : live())
		{
			if (c != w)
			{
				close(c);
			}
		}
		close(w);
		Client fresh = client();
		assertTrue(fresh.rt.isWriter());
		String expectedView = view(fresh.rt);
		dump(seed + "-fresh", expectedView);
		dump(seed + "-trace", trace.toString());
		dump(seed + "-writer", writerView);
		List<String> differ = new ArrayList<>();
		for (Map.Entry<String, String> e : views.entrySet())
		{
			if (!expectedView.equals(e.getValue()))
			{
				differ.add(e.getKey());
				dump(seed + "-" + e.getKey().replace(' ', '-').replace("(", "").replace(")", ""), e.getValue());
			}
		}
		assertEquals("clients that don't show what a fresh open shows", Collections.emptyList(), differ);
		int checked = 0;
		for (int a = 0; a < ACCOUNTS; a++)
		{
			Map<String, Long> want = expected.getOrDefault(hashes[a], Collections.emptyMap());
			Map<String, Long> got = filled(fresh.rt, hashes[a]);
			Set<String> v1 = v1Offers(root.resolve(names[a] + ".json"));
			for (Map.Entry<String, Long> e : want.entrySet())
			{
				assertEquals("account " + hashes[a] + " trade " + e.getKey() + " journaled once", e.getValue(), got.get(e.getKey()));
				assertFalse("account " + hashes[a] + " trade " + e.getKey() + ": the v1 file is frozen", v1.contains(e.getKey()));
				checked++;
			}
		}
		assertEquals(trades, checked);
		assertFalse("no held deletions", fresh.rt.notices().stream()
			.anyMatch(n -> n.getKind() == V2Runtime.Notice.Kind.DELETIONS_PENDING));
		long promotions = 0;
		for (Client c : clients)
		{
			promotions += c.rt.roleChanges()[0];
		}
		System.out.println("ten clients, seed " + seed + ", " + steps + " steps in " + loopMs + " ms: " + counts
			+ ", writer changes " + promotions + ", trades checked " + checked);
	}

	static void dump(String name, String view)
	{
		try
		{
			java.nio.file.Path d = java.nio.file.Paths.get("build", "ten-clients");
			java.nio.file.Files.createDirectories(d);
			java.nio.file.Files.write(d.resolve(name + ".txt"), view.getBytes(java.nio.charset.StandardCharsets.UTF_8));
		}
		catch (java.io.IOException e)
		{
			throw new RuntimeException(e);
		}
	}

	/** An account for client i: usually one not logged in elsewhere, sometimes one that is (a closing client). */
	String pick(int i, Random rnd)
	{
		List<String> free = new ArrayList<>();
		for (String h : hashes)
		{
			boolean taken = false;
			for (int j = 0; j < CLIENTS; j++)
			{
				taken |= j != i && h.equals(at[j]);
			}
			if (!taken)
			{
				free.add(h);
			}
		}
		if (free.isEmpty() || rnd.nextInt(10) == 0)
		{
			return hashes[rnd.nextInt(ACCOUNTS)];
		}
		return free.get(rnd.nextInt(free.size()));
	}
}
