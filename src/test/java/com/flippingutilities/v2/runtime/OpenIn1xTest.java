package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.runtime.GameSim.Order;
import java.nio.file.Files;
import java.util.concurrent.CompletableFuture;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Orders that are open in a 1.x client when 2.0 takes over, at the upgrade (the Hub updates the plugin overnight) or after a visit
 * to 1.x: placed there with nothing filled yet, or part-filled. They go on while nobody watches, and 1.x's file is all that says
 * somebody saw them run.
 */
public class OpenIn1xTest extends RecordingFixture
{
	private static final int ITEM = 50_000;
	private static final int TOTAL = 10;
	private static final int PRICE = 100;

	private interface Play
	{
		void in(V1ClientSim x) throws Exception;
	}

	/** The account in a 1.x client, before 2.0 ever ran or after it did. 2.0 doesn't look at the GE before {@link #login}. */
	private void in1x(boolean upgrade, long seed, Play p) throws Exception
	{
		if (upgrade)
		{
			name = seed(seed, 0, A);
			game = new GameSim(A, now);
		}
		else
		{
			begin(seed);
			login();
			logout();
		}
		now.addAndGet(600_000);
		visit(p);
		if (upgrade)
		{
			c = client();
			plugIn(c);
		}
		now.addAndGet(600_000);
	}

	/** The release's file doesn't say whose it is: the first login upgrades it, and what the login shows waits for that. */
	@Override
	void login() throws Exception
	{
		game.login(name, true);
		awaitUpgraded(c, linked == null ? name : linked);
		rest();
	}

	/** The name of the account's file, when that isn't the account's name any more. */
	private String linked;

	private void visit(Play p) throws Exception
	{
		visit(V1ClientSim.Flavour.RELEASED, p);
	}

	private void visit(V1ClientSim.Flavour flavour, Play p) throws Exception
	{
		V1ClientSim x = new V1ClientSim("1.x", flavour, root, GSON);
		x.login(name);
		x.shows(game.slots, now.addAndGet(600));
		p.in(x);
		x.logout();
		if (c != null)
		{
			c.rt.checkV1Soon();
			settle();
		}
	}

	private void looksAMinuteLater() throws Exception
	{
		now.addAndGet(120_000);
		c.rt.tickNow().join();
		c.rt.checkV1Soon();
		settle();
	}

	private Order placed(V1ClientSim x, int slot, int item)
	{
		Order o = new Order(item, true, TOTAL, PRICE);
		game.slots[slot] = o;
		game.orders.add(o);
		x.changed(slot, o, now.addAndGet(600), false);
		return o;
	}

	private static void ends(Order o, int filled)
	{
		o.filled = filled;
		o.spent = (long) filled * PRICE;
		o.state = filled == TOTAL ? GrandExchangeOfferState.BOUGHT : GrandExchangeOfferState.CANCELLED_BUY;
	}

	/** Shown again until it is collected, by this client and after a restart, and rebuilt: the same. */
	private void assertStays(String what, int units, int trades) throws Exception
	{
		logout(); // (a fill waits a little for the next one)
		assertUnits(what, units, ITEM);
		assertEquals(what, trades, trades(c, ITEM).size());
		login();
		assertUnits(what + ", at the next login", units, ITEM);
		logout();
		close(c);
		c = client();
		c.rt.ready().join();
		plugIn(c);
		login();
		logout();
		assertUnits(what + ", after a restart", units, ITEM);
		visit(x -> { });
		assertUnits(what + ", shown to 1.x again", units, ITEM);
		assertTrue(c.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		settle();
		assertUnits(what + ", after a rebuild", units, ITEM);
		login();
		game.collect(0);
		rest();
		assertUnits(what + ", collected", units, ITEM);
		assertEquals(what, trades, trades(c, ITEM).size());
		assertEquals(0, c.rt.pendingDeletions(A).join().getTrades().size());
	}

	/** The review's steps: 0 of 100 units and no notice before. */
	@Test
	public void placedWithNothingFilledAndOverAtTheNextLogin() throws Exception
	{
		in1x(true, 71, x -> placed(x, 0, ITEM));
		ends(game.slots[0], TOTAL);
		login();
		assertStays("upgrade", TOTAL, 1);
	}

	@Test
	public void theSameAfterAVisitTo1x() throws Exception
	{
		in1x(false, 72, x -> placed(x, 0, ITEM));
		ends(game.slots[0], TOTAL);
		login();
		assertStays("switch", TOTAL, 1);
	}

	/** 1.x goes on in a file under the account's new name, and the one under its old name is still there. Or another program holds the file. */
	@Test
	public void theSameUnderANewName() throws Exception
	{
		for (int how = 0; how < 6; how++)
		{
			boolean known = how % 2 == 1, shownLater = how / 2 == 1, held = how / 2 == 2;
			begin(76);
			login();
			logout();
			linked = name;
			name = "Renamed Since";
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.startEmpty(name);
			x.place(77, true, 3, 9, 3, now.addAndGet(60_000));
			x.logout();
			if (known)
			{
				login(); // it brings the file in: what 1.x saves from now on comes in by itself
				logout();
			}
			visit(p -> placed(p, 0, ITEM));
			if (shownLater)
			{
				looksAMinuteLater();
				// the player looks at the old name in 1.x, which saves that file then
				x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
				x.view(linked);
				x.save();
				looksAMinuteLater();
			}
			now.addAndGet(600_000);
			ends(game.slots[0], TOTAL);
			try (java.nio.channels.FileChannel f = java.nio.channels.FileChannel.open(root.resolve(name + ".json"), java.nio.file.StandardOpenOption.READ,
				java.nio.file.StandardOpenOption.WRITE))
			{
				if (held)
				{
					f.lock(); // (on Windows nobody else can read it then)
				}
				login();
				if (held && known)
				{
					logout(); // it can also be let go after that
				}
			}
			assertTrue("both files stay", Files.exists(root.resolve(linked + ".json")) && Files.exists(root.resolve(name + ".json")));
			looksAMinuteLater();
			assertStays("renamed, known " + known + ", the old name shown later " + shownLater + ", held " + held, TOTAL, 1);
			linked = null;
			tearDownClients();
			clients.clear();
			c = null;
			setUpClients();
		}
	}

	/** An order of 2.0's goes on in the first file 1.x saves under the new name, and is over at a login that comes before 2.0 found the file. */
	@Test
	public void itGoesOnInAFileNobodyFoundYet() throws Exception
	{
		begin(77);
		login();
		Order o = game.place(0, ITEM, true, TOTAL, PRICE);
		game.fill(0, 3);
		rest();
		logout();
		linked = name;
		name = "Renamed Since";
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.startEmpty(name);
		x.changed(0, o, now.addAndGet(600_000), true);
		o.filled = 6;
		o.spent = 6L * PRICE;
		x.changed(0, o, now.addAndGet(60_000), false);
		x.logout();
		now.addAndGet(600_000);
		ends(o, TOTAL);
		login();
		assertStays("goes on", TOTAL, 1);
		linked = null;
	}

	/** Months later 2.0 keeps the file compressed: 1.x starts another one. */
	@Test
	public void theSameWhenTheFileIsCompressed() throws Exception
	{
		begin(70);
		login();
		logout();
		c.rt.confirm(A).join();
		for (int i = 0; i < 2; i++)
		{
			now.addAndGet(V1ArchiveTest.LATER);
			c.rt.cleanUpNow().join();
		}
		assertFalse(Files.exists(root.resolve(name + ".json")));
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.startEmpty(name);
		x.shows(game.slots, now.addAndGet(600));
		placed(x, 0, ITEM);
		x.logout();
		c.rt.checkV1Soon();
		settle();
		now.addAndGet(600_000);
		ends(game.slots[0], TOTAL);
		login();
		assertStays("compressed", TOTAL, 1);
	}

	/** Large histories: the login comes while the upgrade still runs, and its offers wait. */
	@Test
	public void theLoginComesBeforeTheUpgradeIsDone() throws Exception
	{
		name = seed(73, 0, A);
		game = new GameSim(A, now);
		visit(x -> placed(x, 0, ITEM));
		now.addAndGet(600_000);
		ends(game.slots[0], TOTAL);
		CompletableFuture<Void> gate = new CompletableFuture<>();
		c = clientWith(r -> r.holdMigrationForTest(gate));
		plugIn(c);
		game.login(name, true);
		game.ticks(5);
		gate.complete(null);
		awaitUpgraded(c, name);
		rest();
		assertStays("login first", TOTAL, 1);
	}

	@Test
	public void cancelledWithNothingFilled() throws Exception
	{
		for (boolean upgrade : new boolean[]{true, false})
		{
			in1x(upgrade, upgrade ? 74 : 75, x -> placed(x, 0, ITEM));
			ends(game.slots[0], 0);
			login();
			assertUnits("nothing was bought", 0, ITEM);
			game.collect(0);
			rest();
			// the same offer again, in front of 2.0
			game.place(0, ITEM, true, TOTAL, PRICE);
			game.fill(0, 3);
			rest();
			assertStays("the next one", 3, 1);
			tearDownClients();
			clients.clear();
			c = null;
			setUpClients();
		}
	}

	@Test
	public void cancelledWithSomeFilled() throws Exception
	{
		in1x(true, 76, x -> placed(x, 0, ITEM));
		ends(game.slots[0], 4);
		login();
		assertStays("cancelled", 4, 1);
	}

	/** Collected on mobile, and other offers since: the slot shows one that nobody saw run. */
	@Test
	public void anotherOfferIsInTheSlot() throws Exception
	{
		in1x(true, 77, x -> placed(x, 0, ITEM));
		game.slots[0] = null;
		Order other = game.place(0, ITEM + 1, true, TOTAL, PRICE);
		ends(other, TOTAL);
		login();
		assertUnits("nobody saw it", 0, ITEM + 1);
		assertUnits("gone", 0, ITEM);
		game.collect(0);
		// a larger order of the same item: not that one either
		rest();
		game.place(0, ITEM, true, 3 * TOTAL, PRICE);
		game.fill(0, 2);
		rest();
		assertStays("a larger one", 2, 1);
	}

	/** 1.x's was cancelled and the same offer placed again, on mobile: nobody can tell, and it counts once. */
	@Test
	public void anIdenticalOfferIsInTheSlot() throws Exception
	{
		in1x(false, 78, x -> placed(x, 0, ITEM));
		Order again = new Order(ITEM, true, TOTAL, PRICE);
		game.slots[0] = again;
		ends(again, TOTAL);
		login();
		assertStays("once", TOTAL, 1);
	}

	/** 2.0 looked at the slot since: what 1.x saw before that says nothing any more. */
	@Test
	public void whatIsPlacedAfter2Point0LookedIsAsBefore() throws Exception
	{
		in1x(false, 79, x -> placed(x, 0, ITEM));
		game.slots[0] = null;
		login();
		logout();
		now.addAndGet(600_000);
		Order again = new Order(ITEM, true, TOTAL, PRICE);
		game.slots[0] = again;
		ends(again, TOTAL);
		login();
		assertUnits("nobody saw it", 0, ITEM);
	}

	/** Placed on mobile: 1.x finds it with 4 filled, and records nothing until it changes. */
	@Test
	public void foundPartFilledIn1x() throws Exception
	{
		for (boolean upgrade : new boolean[]{true, false})
		{
			long seed = upgrade ? 80 : 81;
			if (upgrade)
			{
				name = seed(seed, 0, A);
				game = new GameSim(A, now);
			}
			else
			{
				begin(seed);
				login();
				logout();
			}
			Order o = new Order(ITEM, true, TOTAL, PRICE);
			game.slots[0] = o;
			o.filled = 4;
			o.spent = 400;
			visit(x -> { });
			if (upgrade)
			{
				c = client();
				plugIn(c);
			}
			now.addAndGet(600_000);
			ends(o, TOTAL);
			login();
			assertStays("found in 1.x", TOTAL, 1);
			tearDownClients();
			clients.clear();
			c = null;
			setUpClients();
		}
	}

	/** The first one ended in 2.0, or was left open there and ended in 1.x; 1.x places the same offer again with nothing filled. */
	@Test
	public void theSameOfferAgainWithNothingFilled() throws Exception
	{
		for (int in2 : new int[]{TOTAL, 4})
		{
			begin(82 + in2);
			login();
			game.place(0, ITEM, true, TOTAL, PRICE);
			game.fill(0, in2);
			rest();
			logout();
			now.addAndGet(600_000);
			visit(x ->
			{
				if (in2 < TOTAL)
				{
					ends(game.slots[0], TOTAL);
					x.changed(0, game.slots[0], now.addAndGet(600), false);
				}
				x.changed(0, null, now.addAndGet(600), false);
				placed(x, 0, ITEM);
			});
			now.addAndGet(600_000);
			ends(game.slots[0], TOTAL);
			login();
			assertStays("both, " + in2 + " in 2.0", 2 * TOTAL, 2);
			tearDownClients();
			clients.clear();
			c = null;
			setUpClients();
		}
	}

	/** Two in a row in 1.x, the second one with nothing filled when 2.0 comes. */
	@Test
	public void theSecondOfTwoIn1x() throws Exception
	{
		in1x(true, 98, x ->
		{
			ends(placed(x, 0, ITEM), TOTAL);
			x.changed(0, game.slots[0], now.addAndGet(600), false);
			x.changed(0, null, now.addAndGet(600), false);
			placed(x, 0, ITEM);
		});
		ends(game.slots[0], TOTAL);
		login();
		assertStays("both", 2 * TOTAL, 2);
	}

	/**
	 * The review's steps: 60 of 100 when 2.0 comes, it ends in 2.0, the same item is bought again in the slot, and 1.x is opened
	 * once. 1.x's file loses the first snapshot then, and a rebuild lost the 60: the trade said 100, its fills 40.
	 */
	@Test
	public void partFilledAtTheUpgradeThenDroppedBy1x() throws Exception
	{
		for (boolean in1xToo : new boolean[]{true, false})
		{
			in1x(true, in1xToo ? 99 : 100, x ->
			{
				Order o = placed(x, 0, ITEM);
				o.filled = 6;
				o.spent = 600;
				assertTrue(x.changed(0, o, now.addAndGet(600), false));
			});
			login();
			assertUnits("from the file", 6, ITEM);
			game.fill(0, 4);
			rest();
			game.collect(0);
			rest();
			game.place(0, ITEM, true, 7, PRICE);
			game.fill(0, 3);
			rest();
			logout();
			assertUnits("both", 13, ITEM);
			if (in1xToo)
			{
				visit(x -> { });
				assertFalse("1.x dropped it", V1SyncFiles.has(root.resolve(name + ".json"), 6));
			}
			assertStays("both", 13, 2);
			assertEquals(13, trades(c, ITEM).stream().mapToLong(t -> t.getFilledQty()).sum());
			tearDownClients();
			clients.clear();
			c = null;
			setUpClients();
		}
	}

	/** Part-filled at the upgrade and never seen again by 2.0 before 1.x dropped it: what the file had of it stays. */
	@Test
	public void partFilledAtTheUpgradeAndGoneBeforeTheFirstLogin() throws Exception
	{
		in1x(true, 101, x ->
		{
			Order o = placed(x, 0, ITEM);
			o.filled = 6;
			o.spent = 600;
			x.changed(0, o, now.addAndGet(600), false);
		});
		c.rt.onLogin(A, name, now.addAndGet(60_000)); // (the GE didn't load)
		awaitUpgraded(c, name);
		c.rt.onLogout(A);
		settle();
		visit(x ->
		{
			x.changed(0, null, now.addAndGet(600), false);
			Order o = placed(x, 0, ITEM);
			o.filled = 2;
			o.spent = 200;
			x.changed(0, o, now.addAndGet(600), false);
		});
		assertUnits("both", 8, ITEM);
		login();
		assertStays("both", 8, 2);
	}

	/**
	 * Part-filled at the upgrade, a unit more in 1.x at a lower price, then 2.0 again. 1.x keeps the average rounded down (10 for 130 / 12),
	 * and the import put the total at 131: more than the GE says, so 2.0 counted it as another order (seed 3169).
	 */
	@Test
	public void theAverageFallsBetweenTwoVisitsTo1x() throws Exception
	{
		in1x(true, 103, x ->
		{
			Order o = new Order(ITEM, true, 14, 11);
			game.slots[0] = o;
			x.changed(0, o, now.addAndGet(600), false);
			o.filled = 11;
			o.spent = 121;
			x.changed(0, o, now.addAndGet(600), false);
		});
		login();
		logout();
		assertUnits("from the file", 11, ITEM);
		visit(x ->
		{
			game.slots[0].filled = 12;
			game.slots[0].spent = 130;
			assertTrue(x.changed(0, game.slots[0], now.addAndGet(600), false));
		});
		assertUnits("one more in 1.x", 12, ITEM);
		login();
		assertStays("the same order", 12, 1);
	}

	/**
	 * An earlier beta's Classic mode gives the next offer of a slot the id of the one before: that id was one order's, and is another's
	 * since. A rebuild took the second for the first, and counted it twice (seed 3061).
	 */
	@Test
	public void anIdThatWentOnAsAnotherOrder() throws Exception
	{
		begin(102);
		visit(x -> x.changed(0, new Order(2_000, true, 5, 20), now.addAndGet(600), false));
		login();
		game.place(0, ITEM, true, 22, 50);
		game.fill(0, 7);
		rest();
		logout();
		visit(x -> { });
		game.slots[0] = null;
		game.place(0, ITEM, true, 22, 45);
		game.fill(0, 21);
		login();
		logout();
		assertUnits("both", 28, ITEM);
		visit(V1ClientSim.Flavour.CLASSIC, x -> { });
		assertUnits("both, in 1.x too", 28, ITEM);
		assertTrue(c.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		settle();
		assertUnits("both, after a rebuild", 28, ITEM);
		assertEquals(2, trades(c, ITEM).size());
	}

	private static final class V1SyncFiles
	{
		static boolean has(java.nio.file.Path file, int filled) throws Exception
		{
			return com.flippingutilities.v2.migration.V1Baseline.load(net.runelite.client.util.Filepath.Unchecked.getRooted(file), GSON).getTrades().stream()
				.flatMap(i -> i.getHistory().getCompressedOfferEvents().stream()).anyMatch(o -> o.getCurrentQuantityInTrade() == filled);
		}
	}
}
