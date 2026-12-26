package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.fills.OfferSeen;
import com.flippingutilities.v2.unresolved.RecipeIndex;
import com.flippingutilities.v2.unresolved.UnresolvedService;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import static org.junit.Assert.assertEquals;

/**
 * 2.0 went on with orders before it read the 1.x file that has them, as they were when 1.x last looked. The same order is one order:
 * its first units count once. An order that only looks like it stays another one.
 */
public class LateV1FileTest extends MultiClientFixture
{
	private static final String A = "9401";
	private static final String NEW = "Renamed Six";
	private static final int FIRST = 7_001;
	private static final int OTHER = 7_100;

	/** What became of the order in each slot after 1.x saw 3 of its 10 units, and how many units there are in all. */
	private static final List<String> CASES = Arrays.asList("goes on", "goes on to its end", "over, and placed again", "2.0 saw it before, too",
		"another item since", "2.0 saw it start", "fewer units", "over in 1.x");
	private static final long[] UNITS = {5, 10, 12, 5, 8, 8, 5, 8};

	private static int item(int slot)
	{
		return FIRST + slot;
	}

	private static OfferSeen seen(String id, int item, int slot, long filled, TradeState state, long created, long at, Quality q, OfferSeen.Start start)
	{
		return new OfferSeen(TradeRecord.builder().id(id).account(A).itemId(item).buy(true).slot(slot).offerPrice(50L).totalQty(10).filledQty(filled)
			.spent(50 * filled).state(state).createdAt(created).updatedAt(at).source("plugin").build(), 0, at, q, start);
	}

	/** A login shows it, running. */
	private void shows(Client w, String id, int item, int slot, long filled)
	{
		long at = now.addAndGet(600);
		w.rt.observe(A, seen(id, item, slot, filled, TradeState.ACTIVE, at, at, Quality.OFFLINE, OfferSeen.Start.RUNNING)).join();
	}

	/** It changes in front of the client. */
	private void live(Client w, String id, int item, int slot, long filled, long created)
	{
		long at = now.addAndGet(600);
		w.rt.observe(A, seen(id, item, slot, filled, filled == 10 ? TradeState.COMPLETE : TradeState.ACTIVE, created, at, Quality.LIVE,
			filled == 0 ? OfferSeen.Start.PLACED : OfferSeen.Start.RUNNING)).join();
	}

	/** It is placed in front of the client. */
	private void placed(Client w, String id, int item, int slot, long filled)
	{
		long at = now.get() + 600;
		live(w, id, item, slot, 0, at);
		long then = now.addAndGet(600);
		w.rt.observe(A, seen(id, item, slot, filled, TradeState.ACTIVE, at, then, Quality.LIVE, OfferSeen.Start.PLACED)).join();
	}

	private void login(Client w, String name)
	{
		w.rt.onLogin(A, name, now.addAndGet(60_000));
		w.rt.read(() -> null).join();
	}

	private void logout(Client w)
	{
		w.rt.onLogout(A);
		settle();
	}

	private void looks(Client w)
	{
		for (int i = 0; i < 3; i++)
		{
			now.addAndGet(60_000);
			w.rt.tickNow().join();
			w.rt.checkV1Soon();
			settle();
		}
	}

	private Map<Integer, Long> units(Client w)
	{
		Map<String, FillRecord> fills = new HashMap<>();
		w.rt.read(() ->
		{
			w.rt.profile().account(A).loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord)
				{
					fills.put(((FillRecord) e.getRecord()).ref(), (FillRecord) e.getRecord());
				}
			});
			return null;
		}).join();
		Map<Integer, Long> out = new HashMap<>();
		fills.values().forEach(f -> out.merge(f.getItemId(), f.getQty(), Long::sum));
		return out;
	}

	private void assertUnits(String when, Client w, long first)
	{
		Map<Integer, Long> all = units(w);
		StringBuilder wrong = new StringBuilder();
		for (int i = 0; i < CASES.size(); i++)
		{
			long got = all.getOrDefault(item(i), 0L), want = i == 0 ? first : UNITS[i];
			if (got != want)
			{
				wrong.append(CASES.get(i)).append(": ").append(got).append(" for ").append(want).append("; ");
			}
		}
		assertEquals(when, "", wrong.toString());
	}

	private void again() throws Exception
	{
		tearDownClients();
		clients.clear();
		setUpClients();
	}

	/** Read while the player has long been playing: it says whose it is. */
	@Test
	public void theFileIsReadLongAfterTheLogin() throws Exception
	{
		late(true, true);
	}

	/** Also at the next login under its name, and without a start that 1.x noted. */
	@Test
	@Category(SlowTests.class)
	public void theFileIsReadLongAfterTheLoginInEveryWay() throws Exception
	{
		late(true, false);
		again();
		late(false, true);
		again();
		late(false, false);
	}

	/** The 1.x file as it is written, with the account's id when it says whose it is. */
	private void writes(Path f, byte[] b, boolean says) throws Exception
	{
		JsonObject o = new JsonParser().parse(new String(b, StandardCharsets.UTF_8)).getAsJsonObject();
		if (says)
		{
			o.addProperty("accountId", A);
		}
		Files.write(f, o.toString().getBytes(StandardCharsets.UTF_8));
		v1MayChange(f);
	}

	private void late(boolean says, boolean start) throws Exception
	{
		String what = (says ? "says whose it is" : "read at the next login") + (start ? "" : ", 1.x saw none start");
		String old = seed(603, 10, A);
		Client w = client();
		awaitUpgraded(w, old);
		login(w, old);
		shows(w, "early", item(3), 3, 2);
		logout(w);

		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.startEmpty(NEW);
		now.addAndGet(600_000);
		for (int i = 0; i < 8; i++)
		{
			boolean placed = start && i != 3;
			V1ClientSim.Order o = placed ? x.place(item(i), true, 10, 50, 0, now.addAndGet(600)) : x.found(i, item(i), true, 10, 50, 2);
			assertEquals(i, o.slot);
			x.snapshot(o, placed ? 3 : 1, i == 7, now.addAndGet(600));
		}
		x.logout();
		Path f = root.resolve(NEW + ".json");
		byte[] saved = Files.readAllBytes(f);
		Files.delete(f);

		now.addAndGet(600_000);
		login(w, old);
		for (int i : new int[]{0, 1, 2, 3, 7})
		{
			shows(w, "s" + i, item(i), i, 5);
		}
		shows(w, "s6", item(6), 6, 2);
		placed(w, "s5", item(5), 5, 5);
		live(w, "s1", item(1), 1, 10, now.get());
		live(w, "s2", item(2), 2, 10, now.get());
		placed(w, "s2-again", item(2), 2, 2);
		shows(w, "s4", OTHER, 4, 4);
		logout(w);
		login(w, old);
		shows(w, "s4-since", item(4), 4, 5);
		if (!says)
		{
			logout(w);
		}
		writes(f, saved, says);
		looks(w);
		if (!says)
		{
			login(w, NEW);
			looks(w);
		}
		logout(w);
		assertUnits(what, w, 5);

		// 1.x goes on with the first, and saves everything else as it was
		x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(NEW);
		x.snapshot(x.found(0, item(0), true, 10, 50, 5), 1, now.addAndGet(600_000));
		x.logout();
		writes(f, Files.readAllBytes(f), says);
		looks(w);
		login(w, NEW);
		shows(w, "last", item(0), 0, 6);
		logout(w);
		assertUnits(what + ", saved again", w, 6);
		w.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
		settle();
		assertUnits(what + ", rebuilt", w, 6);
		close(w);
		Client next = client();
		login(next, NEW);
		looks(next);
		logout(next);
		assertUnits(what + ", after a restart", next, 6);
	}

	private interface Plays
	{
		void in(V1ClientSim x) throws Exception;
	}

	/** 1.x plays and saves its file, and 2.0 can't read that yet. Returns what it saved. */
	private byte[] unreadable(String name, Plays plays) throws Exception
	{
		Path f = root.resolve(name + ".json");
		byte[] before = Files.readAllBytes(f);
		FileTime then = Files.getLastModifiedTime(f);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		plays.in(x);
		x.logout();
		byte[] saved = Files.readAllBytes(f);
		Files.write(f, before);
		Files.setLastModifiedTime(f, then);
		now.addAndGet(60_000);
		return saved;
	}

	private void readable(Client w, String name, byte[] saved) throws Exception
	{
		Files.write(root.resolve(name + ".json"), saved);
		v1MayChange(root.resolve(name + ".json"));
		looks(w);
	}

	private void assertUnits(String when, Client w, Long... units)
	{
		Map<Integer, Long> all = units(w);
		Long[] got = new Long[units.length];
		Arrays.setAll(got, i -> all.get(item(i)));
		assertEquals(when, Arrays.asList(units), Arrays.asList(got));
	}

	/** The next login, a rebuild and the next start all have the same units. */
	private void assertStays(Client w, String name, Long... units) throws Exception
	{
		assertUnits("read", w, units);
		login(w, name);
		logout(w);
		assertUnits("the next login", w, units);
		w.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
		settle();
		assertUnits("rebuilt", w, units);
		close(w);
		Client next = client();
		login(next, name);
		looks(next);
		logout(next);
		assertUnits("next start", next, units);
	}

	/**
	 * Placed in 2.0, filled a bit and cancelled in 1.x, and placed again there: 2.0, which hasn't read that, takes the second for the first.
	 * The file tells of an order that ended, so it isn't the one that runs, or that got further.
	 */
	@Test
	public void theOrderEndedIn1xAndTheSameRunsAgain() throws Exception
	{
		String name = seed(607, 10, A);
		Client w = client();
		awaitUpgraded(w, name);
		login(w, name);
		long[] placed = new long[4];
		for (int i = 0; i < 4; i++)
		{
			placed[i] = now.get() + 600;
			live(w, "mine" + i, item(i), i, 0, placed[i]);
		}
		logout(w);
		byte[] saved = unreadable(name, x ->
		{
			for (int i = 0; i < 4; i++)
			{
				x.snapshot(x.found(i, item(i), true, 10, 50, 0), i == 3 ? 10 : 2, true, now.addAndGet(60_000));
			}
		});
		login(w, name);
		long[] again = {3, 1, 8, 7}; // more units than the first one got, and fewer; the last two complete in 2.0
		for (int i = 0; i < 4; i++)
		{
			// (its tracker has seen the first one start)
			w.rt.observe(A, seen("mine" + i, item(i), i, again[i], TradeState.ACTIVE, placed[i], now.addAndGet(600), Quality.OFFLINE,
				OfferSeen.Start.PLACED)).join();
		}
		looks(w); // (what filled until the login has a record of its own)
		live(w, "mine2", item(2), 2, 10, placed[2]);
		live(w, "mine3", item(3), 3, 10, placed[3]);
		logout(w);
		readable(w, name, saved);
		assertUnits("read", w, 5L, 3L, 12L, 20L);
		login(w, name);
		shows(w, "mine0", item(0), 0, 6);
		shows(w, "mine1", item(1), 1, 4);
		logout(w);
		assertStays(w, name, 8L, 6L, 12L, 20L);
	}

	/** Both files have two like it: the first ended in 1.x, the second went on in 2.0 and completed there. */
	@Test
	public void theOrderEndedIn1xAndTheNextOneWentOnHere() throws Exception
	{
		String name = seed(608, 10, A);
		Client w = client();
		awaitUpgraded(w, name);
		login(w, name);
		long placed = now.get() + 600;
		placed(w, "mine", item(0), 0, 1);
		logout(w);
		byte[] saved = unreadable(name, x ->
		{
			GameSim.Order o = new GameSim.Order(item(0), true, 10, 50);
			for (int filled : new int[]{1, 3})
			{
				o.filled = filled;
				o.spent = 50L * filled;
				x.changed(0, o, now.addAndGet(60_000), filled == 1);
			}
			o.state = net.runelite.api.GrandExchangeOfferState.CANCELLED_BUY;
			x.changed(0, o, now.addAndGet(600), false);
			x.changed(0, null, now.addAndGet(600), false);
			GameSim.Order next = new GameSim.Order(item(0), true, 10, 50);
			x.changed(0, next, now.addAndGet(600), false);
			next.filled = 4;
			next.spent = 200;
			x.changed(0, next, now.addAndGet(60_000), false);
		});
		login(w, name);
		w.rt.observe(A, seen("mine", item(0), 0, 6, TradeState.ACTIVE, placed, now.addAndGet(600), Quality.OFFLINE, OfferSeen.Start.PLACED)).join();
		looks(w);
		live(w, "mine", item(0), 0, 10, placed);
		logout(w);
		readable(w, name, saved);
		assertStays(w, name, 13L);
	}

	/**
	 * The first one completes in 1.x, and 2.0 goes on with the second under the first one's id, up to as many units: that id can be the
	 * first one's as well as the second's. The first one was over with more than 2.0 saw next, so it is the second's.
	 */
	@Test
	public void theOrderCompletedIn1xAndTheNextOneCompletesHere() throws Exception
	{
		String name = seed(611, 10, A);
		Client w = client();
		awaitUpgraded(w, name);
		login(w, name);
		long[] placed = new long[5];
		for (int i = 0; i < 5; i++)
		{
			placed[i] = now.get() + 600;
			placed(w, "mine" + i, item(i), i, 3);
		}
		logout(w);
		GameSim.Order[] game = new GameSim.Order[8];
		byte[] saved = unreadable(name, x ->
		{
			for (int i = 0; i < 5; i++)
			{
				game[i] = new GameSim.Order(item(i), true, 10, 50);
				for (int filled : i == 3 ? new int[]{3, 10, 0, 10, 0, 6} : new int[]{3, 10, 0, 6}) // one more in between
				{
					if (filled == 0)
					{
						x.changed(i, null, now.addAndGet(600), false);
						game[i] = new GameSim.Order(item(i), true, 10, 50);
					}
					filled(game[i], filled);
					x.changed(i, game[i], now.addAndGet(60_000), filled == 3);
				}
			}
		});
		login(w, name);
		for (int i = 0; i < 5; i++)
		{
			filled(game[i], 9);
			w.rt.observe(A, seen("mine" + i, item(i), i, 9, TradeState.ACTIVE, placed[i], now.addAndGet(600), Quality.OFFLINE,
				OfferSeen.Start.PLACED)).join();
		}
		looks(w);
		live(w, "mine0", item(0), 0, 10, placed[0]);
		live(w, "mine3", item(3), 3, 10, placed[3]);
		w.rt.observe(A, seen("mine2", item(2), 2, 9, TradeState.CANCELLED, placed[2], now.addAndGet(600), Quality.LIVE,
			OfferSeen.Start.RUNNING)).join();
		readable(w, name, saved);
		assertUnits("read while two are running", w, 20L, 19L, 19L, 30L, 19L);
		live(w, "mine1", item(1), 1, 10, placed[1]);
		logout(w);
		assertUnits("and completed", w, 20L, 20L, 19L, 30L, 19L);

		// 1.x is shown how they ended, and goes on with the last one
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		for (int i : new int[]{0, 1, 3, 4})
		{
			filled(game[i], 10);
		}
		game[2] = null;
		x.shows(game, now.addAndGet(60_000));
		x.logout();
		v1MayChange(root.resolve(name + ".json"));
		looks(w);
		assertEquals("one order or two isn't asked", 0, questions(w));
		assertStays(w, name, 20L, 20L, 19L, 30L, 20L);
	}

	private long questions(Client w)
	{
		try (UnresolvedService review = new UnresolvedService(w.rt.engine(), UnresolvedService.Options.builder().clock(now::get).inline(true)
			.recipes(new RecipeIndex(() -> null)).build()))
		{
			review.start();
			review.fullPass();
			return review.view().getSuggestions().stream().filter(s -> s.getKey().startsWith("broken:")).count();
		}
	}

	private static void filled(GameSim.Order o, int units)
	{
		o.filled = units;
		o.spent = 50L * units;
		if (units == o.total)
		{
			o.state = net.runelite.api.GrandExchangeOfferState.BOUGHT;
		}
	}

	/** 1.x's order was over, and somebody saw another item in the slot, before the same was placed again: 1.x or 2.0. Nothing of it filled. */
	@Test
	public void anotherItemWasInTheSlotInBetween() throws Exception
	{
		String name = seed(609, 10, A);
		Client w = client();
		awaitUpgraded(w, name);
		byte[] saved = unreadable(name, x ->
		{
			for (int i = 0; i < 3; i++)
			{
				GameSim.Order o = new GameSim.Order(item(i), true, 10, 50);
				x.changed(i, o, now.addAndGet(600), false);
				o.filled = 3;
				o.spent = 150;
				x.changed(i, o, now.addAndGet(600), false);
			}
			// the next time 1.x is open
			x.changed(0, new GameSim.Order(OTHER, true, 10, 50), now.addAndGet(600_000), true);
			x.changed(0, null, now.addAndGet(600), false);
		});
		login(w, name);
		live(w, "other", OTHER, 1, 0, now.get() + 600);
		logout(w);
		now.addAndGet(600_000);
		login(w, name);
		for (int i = 0; i < 3; i++)
		{
			shows(w, "s" + i, item(i), i, 5); // (nobody saw anything else in the last one's slot: it is that order)
		}
		logout(w);
		readable(w, name, saved);
		assertStays(w, name, 8L, 8L, 5L);
	}

	/** 2.0 reads the file while 1.x writes it. By the time it has failed to, 1.x is done: that file isn't read yet. */
	@Test
	public void theFileIsReadWhileItIsWritten() throws Exception
	{
		String name = seed(610, 10, A);
		Client w = client();
		awaitUpgraded(w, name);
		byte[] saved = unreadable(name, x -> x.place(item(0), true, 10, 50, 3, now.addAndGet(600)));
		Path f = root.resolve(name + ".json");
		onFailedImport = () ->
		{
			try
			{
				Files.write(f, saved);
				v1MayChange(f);
			}
			catch (java.io.IOException e)
			{
				throw new java.io.UncheckedIOException(e);
			}
		};
		Files.write(f, Arrays.copyOf(saved, saved.length / 2));
		v1MayChange(f);
		looks(w);
		assertEquals("the import failed once", null, onFailedImport);
		assertStays(w, name, 3L);
	}

	/** Known limit: 2.0 is shown the end of an order it knows nothing of. Its first units come in with the file, the last ones never. */
	@Test
	public void anOrderThatIsOverBeforeItsFileIsRead() throws Exception
	{
		String old = seed(606, 10, A);
		Client w = client();
		awaitUpgraded(w, old);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.startEmpty(NEW);
		x.place(item(0), true, 10, 50, 3, now.addAndGet(60_000));
		x.logout();
		Path f = root.resolve(NEW + ".json");
		byte[] saved = Files.readAllBytes(f);
		Files.delete(f);
		login(w, old);
		long at = now.addAndGet(600);
		w.rt.observe(A, seen("over", item(0), 0, 10, TradeState.COMPLETE, at, at, Quality.OFFLINE, OfferSeen.Start.OVER)).join();
		logout(w);
		assertEquals(null, units(w).get(item(0)));
		writes(f, saved, true);
		looks(w);
		assertEquals(3, units(w).get(item(0)).longValue());
	}

	/** The login waits for the site. Meanwhile 1.x plays on and saves the account's file again: what 2.0 saw is older than that. */
	@Test
	public void theFileIsSavedAgainWhileTheLoginWaits() throws Exception
	{
		for (boolean over : new boolean[]{false, true})
		{
			String name = seed(604, 10, A);
			Client z = client();
			awaitUpgraded(z, name);
			close(z);
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.login(name);
			V1ClientSim.Order o = x.place(item(0), true, 10, 50, 3, now.addAndGet(60_000));
			x.logout();
			now.addAndGet(600_000);
			CompletableFuture<Void> pull = new CompletableFuture<>();
			Client w = clientWith(V2Runtime::expectOtherPcs);
			w.rt.setOtherPcs(new V2Runtime.OtherPcs()
			{
				@Override
				public CompletableFuture<?> pull()
				{
					return pull;
				}

				@Override
				public void push()
				{
				}
			});
			login(w, name);
			long at = now.addAndGet(600);
			w.rt.observe(A, seen("seen", item(0), o.slot, 5, TradeState.ACTIVE, at, at, Quality.OFFLINE, OfferSeen.Start.RUNNING));
			w.rt.observe(A, seen("mine", item(1), (o.slot + 1) % 8, 7, TradeState.ACTIVE, at, at, Quality.OFFLINE, OfferSeen.Start.RUNNING));
			w.rt.read(() -> null).join();
			x.login(name);
			x.snapshot(o, over ? 7 : 3, now.addAndGet(1_000));
			x.logout();
			pull.complete(null);
			looks(w);
			logout(w);
			String what = over ? "complete" : "running";
			assertEquals(what, over ? 10 : 6, units(w).get(item(0)).longValue());
			assertEquals(what, 7, units(w).get(item(1)).longValue());
			close(w);
			Client next = client();
			login(next, name);
			if (!over)
			{
				shows(next, "after", item(0), o.slot, 8);
			}
			looks(next);
			logout(next);
			assertEquals(what + ", next start", over ? 10 : 8, units(next).get(item(0)).longValue());
			assertEquals(what + ", next start", 7, units(next).get(item(1)).longValue());
			again();
		}
	}
}
