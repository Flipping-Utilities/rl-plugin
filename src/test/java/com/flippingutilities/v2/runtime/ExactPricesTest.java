package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.runtime.GameSim.Order;
import com.flippingutilities.v2.storage.fills.EstimatedFills;
import com.flippingutilities.v2.unresolved.Guesses;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Orders that ran in 1.x, which keeps a rounded average, and what 2.0 records once the game shows them to it ({@link ExactPrices}). */
public class ExactPricesTest extends RecordingFixture
{
	private static final int ITEM = 100;

	private interface Visit
	{
		void play(V1ClientSim x) throws Exception;
	}

	/** The player is in a 1.x client for a while, which saves its file; the writer imports it. */
	private void in1x(V1ClientSim.Flavour flavour, Visit visit) throws Exception
	{
		V1ClientSim x = new V1ClientSim("1.x", flavour, root, GSON);
		x.login(name);
		x.shows(game.slots, now.addAndGet(600));
		visit.play(x);
		x.logout();
		x.close();
		for (Client w : live())
		{
			w.rt.checkV1Soon();
		}
		settle();
	}

	private void fill(V1ClientSim x, int slot, int units, int each)
	{
		game.fill(slot, units, each);
		x.changed(slot, game.slots[slot], now.addAndGet(60_000), false);
	}

	/** The item's fills that count, in the order of the journal. */
	private List<FillRecord> fills(int item)
	{
		List<FillRecord> out = new ArrayList<>();
		Client w = writer();
		w.rt.read(() ->
		{
			w.rt.ledgerStore().loadItem(A, item, s ->
			{
				if (s.getRecord() instanceof FillRecord)
				{
					out.add((FillRecord) s.getRecord());
				}
			});
			return null;
		}).join();
		return out;
	}

	private int estimates(int item)
	{
		return (int) fills(item).stream().filter(EstimatedFills::isEstimate).count();
	}

	private void assertCosts(String what, Order o, int orders) throws Exception
	{
		List<FillRecord> fills = fills(o.item);
		assertEquals(what + ", orders" + lines(writer(), o.item), orders, trades(writer(), o.item).size());
		assertEquals(what + ", units " + fills, o.filled, fills.stream().mapToLong(FillRecord::getQty).sum());
		assertEquals(what + ", gp " + fills, o.spent, fills.stream().mapToLong(FillRecord::getSpent).sum());
		assertEquals(what + ", one line for each", fills.size(), fills.stream().map(FillRecord::ref).distinct().count());
		TradeRecord t = trades(writer(), o.item).get(orders - 1);
		assertEquals(what + ", the order", o.spent, t.getSpent());
		if (o.buy)
		{
			for (Client x : live())
			{
				LedgerPosition p = x.rt.snapshot().position(A, o.item);
				assertEquals(what + ", held", o.filled, p.getHeldQty());
				assertEquals(what + ", cost", o.spent, p.getCostTotal());
			}
		}
	}

	private void restartAll(int n) throws Exception
	{
		for (Client x : live())
		{
			close(x);
		}
		game.close();
		for (int i = 0; i < n; i++)
		{
			c = client();
		}
		plugIn(c);
		settle();
	}

	/** Placed, filled and left running in 1.x; then 2.0 sees it at its login. */
	@Test
	public void anOrderThatRanIn1x() throws Exception
	{
		int seed = 910;
		for (V1ClientSim.Flavour f : V1ClientSim.Flavour.values())
		{
			for (boolean buy : new boolean[]{true, false})
			{
				String what = f + (buy ? ", bought" : ", sold");
				begin(++seed);
				game.place(0, ITEM, buy, 1000, buy ? 60 : 40);
				in1x(f, x ->
				{
					fill(x, 0, 10, 49);
					fill(x, 0, 7, 52);
				});
				assertTrue(what + ": 1.x knows an average only", estimates(ITEM) > 0);
				login();
				assertEquals(what, 0, estimates(ITEM));
				assertCosts(what + ", seen", game.slots[0], 1);
				game.fill(0, 5, 57);
				for (int i = 0; i < 70; i++)
				{
					now.addAndGet(1000);
					settle();
				}
				assertCosts(what + ", goes on", game.slots[0], 1);
				game.hop();
				rest();
				assertCosts(what + ", after a hop", game.slots[0], 1);
				logout();
				restartAll(1);
				login();
				game.fill(0, 3, 58);
				game.cancel(0);
				rest();
				assertCosts(what + ", the end", game.slots[0], 1);
				startOver();
			}
		}
	}

	/** It ended in 1.x too, and is still in its slot. */
	@Test
	public void anOrderThatEndedIn1xIsShownAgain() throws Exception
	{
		begin(930);
		game.place(0, ITEM, true, 17, 60);
		in1x(V1ClientSim.Flavour.RELEASED, x ->
		{
			fill(x, 0, 10, 49);
			fill(x, 0, 7, 52);
		});
		login();
		assertCosts("shown", game.slots[0], 1);
		assertEquals(0, estimates(ITEM));
		int n = lines(writer(), ITEM).length();
		game.hop();
		rest();
		logout();
		login();
		assertEquals("once", n, lines(writer(), ITEM).length());
	}

	/** The next order in the slot is just like it: its total says nothing about the one before. */
	@Test
	public void theSameOrderAgainIsAnotherOne() throws Exception
	{
		begin(940);
		game.place(0, ITEM, true, 17, 60);
		in1x(V1ClientSim.Flavour.RELEASED, x ->
		{
			fill(x, 0, 10, 49);
			fill(x, 0, 7, 52);
		});
		Order first = game.slots[0];
		List<FillRecord> before = fills(ITEM);
		login();
		// (the first was shown once: exact from now on)
		long exact = fills(ITEM).stream().mapToLong(FillRecord::getSpent).sum();
		assertEquals(first.spent, exact);
		assertEquals(before.size(), fills(ITEM).size());
		game.collect(0);
		game.place(0, ITEM, true, 17, 60);
		game.fill(0, 17, 51);
		rest();
		assertEquals(first.spent + game.slots[0].spent, fills(ITEM).stream().mapToLong(FillRecord::getSpent).sum());
		assertEquals(34, fills(ITEM).stream().mapToLong(FillRecord::getQty).sum());
	}

	/** Collected before 2.0 looked, and the same offer runs in its slot: what the first cost stays an estimate. */
	@Test
	public void anEstimateNobodySeesAgainStays() throws Exception
	{
		begin(950);
		game.place(0, ITEM, true, 17, 60);
		in1x(V1ClientSim.Flavour.RELEASED, x ->
		{
			fill(x, 0, 10, 49);
			fill(x, 0, 7, 52);
			game.slots[0] = null;
			x.changed(0, null, now.addAndGet(60_000), false);
		});
		List<FillRecord> before = fills(ITEM);
		assertTrue(before.stream().anyMatch(EstimatedFills::isEstimate));
		now.addAndGet(3_600_000);
		game.place(0, ITEM, true, 17, 60);
		login();
		game.fill(0, 17, 51);
		rest();
		List<FillRecord> after = fills(ITEM);
		assertEquals("the first as it was", before, after.subList(0, before.size()));
		assertEquals(34, after.stream().mapToLong(FillRecord::getQty).sum());
		assertEquals(game.slots[0].spent, after.subList(before.size(), after.size()).stream().mapToLong(FillRecord::getSpent).sum());
	}

	/** The client that plays doesn't write the journal, and the choice about some of the units stays with them. */
	@Test
	public void aSecondClientPlays() throws Exception
	{
		begin(960);
		Client writer = c;
		game.place(0, ITEM, true, 1000, 60);
		in1x(V1ClientSim.Flavour.CLASSIC, x -> fill(x, 0, 17, 49));
		assertTrue(estimates(ITEM) == 1);
		c = client();
		plugIn(c);
		assertTrue(writer.rt.isWriter());
		writer.rt.engine().apply(A, Guesses.move(A, ITEM, fills(ITEM).get(0).ref(), 4, 9, Pool.PERSONAL, now.get()).toBuilder().id("keep")
			.type(com.flippingutilities.v2.model.DecisionType.EDIT).origin(com.flippingutilities.v2.model.Origin.USER).build(), ITEM).join();
		// 1 gp more in all: the average is the same
		game.slots[0].spent += 1;
		login();
		settle();
		assertCosts("through the inbox", game.slots[0], 1);
		for (Client x : live())
		{
			assertEquals("still kept", 5, (long) x.rt.snapshot().position(A, ITEM).getByPool().get(Pool.PERSONAL));
		}
		writer.rt.engine().rebuild(A).join();
		assertCosts("calculated again", game.slots[0], 1);
		logout();
		restartAll(2);
		login();
		assertCosts("restarted", game.slots[0], 1);
	}

	/** The writer dies when the exact line is on disk and the estimate still counts. */
	@Test
	public void aCrashInBetween() throws Exception
	{
		begin(970);
		game.place(0, ITEM, true, 1000, 60);
		in1x(V1ClientSim.Flavour.RELEASED, x ->
		{
			fill(x, 0, 10, 49);
			fill(x, 0, 7, 52);
		});
		Client writer = c;
		c = client();
		plugIn(c);
		ExactPrices.betweenForTest = () ->
		{
			throw new IllegalStateException("killed (test)");
		};
		try
		{
			login();
			assertTrue("both are there", fills(ITEM).stream().map(FillRecord::ref).distinct().count() < fills(ITEM).size());
			crash(writer);
		}
		finally
		{
			ExactPrices.betweenForTest = null;
		}
		settle();
		now.addAndGet(120_000);
		for (int i = 0; i < 70; i++)
		{
			now.addAndGet(1000);
			settle();
		}
		assertTrue(c.rt.isWriter());
		assertCosts("the next writer", game.slots[0], 1);
		assertEquals(0, estimates(ITEM));
		logout();
		restartAll(1);
		login();
		assertCosts("restarted", game.slots[0], 1);
	}

	/** The order gets dearer in 1.x: what the new units cost more isn't lost, and rounding of the first ones isn't charged to one unit. */
	@Test
	public void anOrderThatGetsDearerIn1x() throws Exception
	{
		begin(980);
		login();
		game.place(0, ITEM, true, 5_000, 90);
		game.fill(0, 100, 40);
		rest();
		logout();
		in1x(V1ClientSim.Flavour.RELEASED, x -> fill(x, 0, 100, 60));
		assertEquals("2.0 saw what the first 100 cost, and 1.x knows the average", 10_000, fills(ITEM).stream().mapToLong(FillRecord::getSpent).sum());
		in1x(V1ClientSim.Flavour.RELEASED, x -> fill(x, 0, 1_500, 71));
		long before = fills(ITEM).stream().mapToLong(FillRecord::getSpent).sum();
		assertTrue(before + " of " + game.slots[0].spent, before <= game.slots[0].spent && before > game.slots[0].spent - 2 * 1_700);
		in1x(V1ClientSim.Flavour.RELEASED, x -> fill(x, 0, 1, 90));
		FillRecord one = fills(ITEM).get(fills(ITEM).size() - 1);
		assertEquals(1, one.getQty());
		assertTrue("one unit for " + one.getSpent(), one.getSpent() <= 90);
		assertTrue("not known exactly", EstimatedFills.isEstimate(one));
		login();
		assertCosts("seen", game.slots[0], 1);
		assertEquals(0, estimates(ITEM));
	}

	/** Orders that go on in 1.x and in 2.0 by turns: what 2.0 saw at the end is what the game says, to the gp. */
	@Test
	public void byTurns() throws Exception
	{
		for (int seed = Integer.getInteger("v2.exact.seed", 1), left = Integer.getInteger("v2.exact.runs", 15); left > 0; seed++, left--)
		{
			StringBuilder story = new StringBuilder("seed " + seed);
			try
			{
				byTurns(new Random(seed), 1_000 + seed, story);
			}
			catch (Exception | AssertionError e)
			{
				throw new AssertionError(story + "\n" + e.getMessage(), e);
			}
		}
	}

	private void byTurns(Random rnd, int seed, StringBuilder story) throws Exception
	{
		begin(seed);
		List<Order> all = new ArrayList<>();
		for (int turn = 0; turn < 8; turn++)
		{
			boolean old = rnd.nextInt(3) > 0;
			story.append("\n").append(turn).append(old ? " 1.x:" : " 2.0:");
			if (old)
			{
				in1x(rnd.nextBoolean() ? V1ClientSim.Flavour.RELEASED : V1ClientSim.Flavour.CLASSIC, x -> steps(rnd, x, all, story));
			}
			else
			{
				login();
				steps(rnd, null, all, story);
				if (rnd.nextInt(4) == 0)
				{
					story.append(" crash");
					crash(c);
					game.close();
					c = client();
					plugIn(c);
					login();
				}
				rest();
				logout();
			}
		}
		login();
		game.ticks(30);
		rest();
		for (Order o : all)
		{
			if (o.filled == 0)
			{
				continue;
			}
			List<FillRecord> fills = fills(o.item);
			assertEquals("item " + o.item + ", units" + lines(writer(), o.item), o.filled, fills.stream().mapToLong(FillRecord::getQty).sum());
			assertEquals("item " + o.item + ", gp" + lines(writer(), o.item) + "\n" + fills, o.spent,
				fills.stream().mapToLong(FillRecord::getSpent).sum());
			assertFalse(fills.stream().anyMatch(EstimatedFills::isEstimate) && fills.stream().noneMatch(f -> f.getQty() > 1));
		}
		startOver();
	}

	private void startOver() throws Exception
	{
		game.close();
		tearDownClients();
		clients.clear();
		setUpClients();
	}

	/** Every order has an item of its own, and stays in its slot to the end. */
	private void steps(Random rnd, V1ClientSim x, List<Order> all, StringBuilder story)
	{
		for (int i = 0; i < 4; i++)
		{
			int slot = rnd.nextInt(4);
			Order o = game.slots[slot];
			if (o == null)
			{
				boolean buy = rnd.nextBoolean();
				o = game.place(slot, 200 + all.size(), buy, 500, buy ? 60 : 40);
				all.add(o);
				story.append(" place ").append(o.item);
			}
			else if (o.active() && rnd.nextInt(8) == 0)
			{
				game.cancel(slot);
				story.append(" cancel ").append(o.item);
			}
			else if (o.active())
			{
				int units = 1 + rnd.nextInt(30), each = 41 + rnd.nextInt(19);
				game.fill(slot, units, each);
				story.append(' ').append(o.item).append('+').append(units).append('@').append(each);
			}
			if (x != null)
			{
				x.changed(slot, o, now.addAndGet(20_000), false);
			}
			else
			{
				game.ticks(1 + rnd.nextInt(25));
			}
		}
	}
}
