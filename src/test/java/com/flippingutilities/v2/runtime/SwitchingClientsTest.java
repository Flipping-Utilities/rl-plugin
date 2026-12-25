package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.runtime.GameSim.Order;
import com.flippingutilities.v2.storage.v1.V1Archive;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * One order while the player switches between 2.0 and a 1.x client of the profile: every sequence of four visits, the order
 * placed in the first one, ended in any of the first three (in front of the client or while neither was open), and collected
 * only in the last. So its end is shown again by the other client, once or twice. With and without an earlier offer 1.x still
 * has for the slot (it records what a login shows only then), and with the same offer placed again at the end. Checked as it is,
 * after a rebuild, with the 1.x file compressed, and after 1.x started another file and saved it months later.
 */
public class SwitchingClientsTest extends RecordingFixture
{
	private static final int TOTAL = 10;
	private static final int PRICE = 100;

	private static final class Case
	{
		int item;
		/** Who is open at each visit: true 2.0. */
		boolean[] in2;
		int first;
		/** The visit it ends in, and whether before that one opens. */
		int end;
		boolean away;
		boolean cancelled;
		/** 1.x has an earlier offer for the slot. */
		boolean before;
		boolean again;
		Order a;
		Order b;
		/** 2.0 saw the order run, or start, or 1.x's file says that it did. */
		boolean known2;

		@Override
		public String toString()
		{
			StringBuilder v = new StringBuilder();
			for (boolean x : in2)
			{
				v.append(x ? "2.0 " : "1.x ");
			}
			return v + "placed with " + first + ", " + (cancelled ? "cancelled" : "complete") + (away ? " before visit " : " at visit ") + end
				+ (before ? ", 1.x has an earlier offer" : "") + (again ? ", placed again" : "");
		}
	}

	private static List<Case> cases()
	{
		List<Case> out = new ArrayList<>();
		for (int visits = 0; visits < 16; visits++)
		{
			for (int first : new int[]{0, 4})
			{
				for (int end = 0; end < 3; end++)
				{
					for (int how = 0; how < 16; how++)
					{
						Case x = new Case();
						x.in2 = new boolean[]{(visits & 1) != 0, (visits & 2) != 0, (visits & 4) != 0, (visits & 8) != 0};
						x.first = first;
						x.end = end;
						x.away = (how & 1) != 0;
						x.cancelled = (how & 2) != 0;
						x.before = (how & 4) != 0;
						x.again = (how & 8) != 0;
						x.item = 40_000 + out.size();
						// (placed again or not alternates over the others: twice as fast)
						if (!(x.away && end == 0) && x.again == (x.cancelled ^ x.away ^ x.before ^ first == 0))
						{
							out.add(x);
						}
					}
				}
			}
		}
		return out;
	}

	@Test
	@Category(SlowTests.class)
	public void everySequence() throws Exception
	{
		play(cases());
	}

	/** Ordinary switching: started in one client, over in the other, opened again in the first. */
	@Test
	public void theEndIsShownAgainByTheOtherClient() throws Exception
	{
		List<Case> some = cases();
		some.removeIf(x -> x.in2[0] == x.in2[1] || x.in2[2] != x.in2[0] || x.end != 1 || x.away || x.again || x.first == 0 || x.in2[3] != x.in2[1]);
		play(some);
	}

	private void play(List<Case> all) throws Exception
	{
		begin(90);
		game.login(name, true, false);
		game.place(7, 9999, true, 1_000_000, 5);
		game.fill(7, 10);
		rest();
		logout();
		for (int from = 0; from < all.size(); )
		{
			int to = from;
			while (to < all.size() && to < from + 7 && java.util.Arrays.equals(all.get(to).in2, all.get(from).in2))
			{
				to++;
			}
			together(all.subList(from, to));
			from = to;
		}
		List<String> wrong = new ArrayList<>();
		wrong(all, "", wrong);
		rebuild();
		wrong(all, "after a rebuild, ", wrong);
		compressed();
		rebuild();
		wrong(all, "from the compressed file, ", wrong);
		System.out.println("SWITCHING " + all.size() + " cases, wrong " + wrong.size());
		wrong.forEach(w -> System.out.println("SWITCHING WRONG " + w));
		assertEquals(new ArrayList<String>(), wrong);
	}

	private void rebuild() throws Exception
	{
		assertTrue(c.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		settle();
	}

	/** The file is compressed; 1.x starts another one and saves it again long after. */
	private void compressed() throws Exception
	{
		c.rt.confirm(A).join();
		now.addAndGet(V1Archive.AFTER_MS * 2);
		c.rt.cleanUpNow().join();
		Path file = root.resolve(name + ".json");
		assertFalse("compressed", Files.exists(file));
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.startEmpty(name);
		for (int i = 0; i < 2; i++)
		{
			now.addAndGet(40L * 86_400_000);
			x.place(2_900 + i, true, 3, 50, 3, now.get(), Collections.emptyList());
			x.save();
			c.rt.checkV1Soon();
			settle();
		}
		x.logout();
		c.rt.checkV1Soon();
		settle();
	}

	private void wrong(List<Case> all, String when, List<String> wrong) throws Exception
	{
		Map<Integer, Long> got = recorded(c);
		List<Object> asked = new ArrayList<>(c.rt.pendingDeletions(A).join().getTrades());
		if (!asked.isEmpty())
		{
			wrong.add(when + "asked about " + asked.size() + ": " + asked.get(0));
		}
		for (Case x : all)
		{
			long units = got.getOrDefault(x.item, 0L);
			long want = x.a.seen + (x.b == null ? 0 : x.b.seen);
			int trades = trades(c, x.item).size();
			int orders = (x.a.seen > 0 ? 1 : 0) + (x.b == null ? 0 : 1);
			if (units != want || trades != orders)
			{
				wrong.add(when + x + ": " + units + " units, seen " + want + "; " + trades + " trades, " + orders + " orders" + lines(c, x.item));
			}
		}
	}

	private void together(List<Case> cases) throws Exception
	{
		now.addAndGet(600_000);
		V1ClientSim old = oneX();
		for (int i = 0; i < cases.size(); i++)
		{
			// an offer of the slot that 1.x saw end, or was collected in front of it
			Order o = new Order(2_000, true, 5, 20);
			old.changed(i, o, now.addAndGet(600), false);
			o.filled = 5;
			o.spent = 100;
			o.state = GrandExchangeOfferState.BOUGHT;
			old.changed(i, o, now.addAndGet(600), false);
			if (!cases.get(i).before)
			{
				old.changed(i, null, now.addAndGet(600), false);
			}
		}
		closed(old);
		for (int v = 0; v < 4; v++)
		{
			now.addAndGet(600_000);
			for (Case x : cases)
			{
				if (x.end == v && x.away)
				{
					end(x);
				}
			}
			if (cases.get(0).in2[v])
			{
				visit2(cases, v);
			}
			else
			{
				visit1(cases, v);
			}
		}
		for (int i = 0; i < cases.size(); i++)
		{
			game.slots[i] = null;
		}
	}

	private static void end(Case x)
	{
		x.a.filled = x.cancelled ? 7 : TOTAL;
		x.a.spent = (long) x.a.filled * PRICE;
		x.a.state = x.cancelled ? GrandExchangeOfferState.CANCELLED_BUY : GrandExchangeOfferState.BOUGHT;
	}

	private void visit2(List<Case> cases, int v) throws Exception
	{
		login();
		rest();
		for (int i = 0; i < cases.size(); i++)
		{
			Case x = cases.get(i);
			if (v == 0)
			{
				x.a = game.place(i, x.item, true, TOTAL, PRICE);
				if (x.first > 0)
				{
					game.fill(i, x.first);
				}
				x.known2 = true;
			}
			else if (x.a.filled > 0 && (x.a.active() || x.known2 || x.a.seen > 0))
			{
				x.a.seen = x.a.filled; // what is over at the first look is recorded when anything was known of it
				x.known2 = true;
			}
			x.known2 |= x.a.active();
			if (x.end == v && !x.away)
			{
				end(x);
				game.send(i);
				x.a.seen = x.a.filled;
			}
			else if (v == 0)
			{
				x.a.seen = x.first;
			}
			if (v == 3)
			{
				game.collect(i);
				if (x.again)
				{
					x.b = game.place(i, x.item, true, TOTAL, PRICE);
					game.fill(i, 2);
				}
			}
		}
		rest();
		logout();
	}

	private void visit1(List<Case> cases, int v) throws Exception
	{
		V1ClientSim x1 = oneX();
		for (int i = 0; i < cases.size(); i++)
		{
			Case x = cases.get(i);
			if (v == 0)
			{
				x.a = new Order(x.item, true, TOTAL, PRICE);
				game.slots[i] = x.a;
				game.orders.add(x.a);
				x1.changed(i, x.a, now.addAndGet(600), false);
				if (x.first > 0)
				{
					x.a.filled = x.first;
					x.a.spent = (long) x.first * PRICE;
					shown(x, x1.changed(i, x.a, now.addAndGet(600), false));
				}
			}
			else
			{
				shown(x, x1.changed(i, x.a, now.addAndGet(600), true));
			}
			if (x.end == v && !x.away)
			{
				end(x);
				shown(x, x1.changed(i, x.a, now.addAndGet(600), false));
			}
			if (v == 3)
			{
				x1.changed(i, null, now.addAndGet(600), false);
				if (x.again)
				{
					x.b = new Order(x.item, true, TOTAL, PRICE);
					x1.changed(i, x.b, now.addAndGet(600), false);
					x.b.filled = 2;
					x.b.spent = 2 * PRICE;
					assertTrue(x1.changed(i, x.b, now.addAndGet(600), false));
					x.b.seen = 2;
				}
			}
		}
		for (int i = 0; i < cases.size(); i++)
		{
			cases.get(i).known2 |= v < 3 && x1.sawOpen(i, 0);
		}
		closed(x1);
	}

	private static void shown(Case x, boolean recorded)
	{
		if (recorded)
		{
			x.a.seen = x.a.filled;
		}
	}

	private V1ClientSim oneX()
	{
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		return x;
	}

	private void closed(V1ClientSim x) throws Exception
	{
		x.logout();
		c.rt.checkV1Soon();
		settle();
	}

	/** The same offer again, seen starting in 2.0 with nothing filled: it is over when 1.x shows it, just as the first one was. */
	@Test
	public void theSecondOfTwoAlikeIsKnownByItsStart() throws Exception
	{
		begin(91);
		V1ClientSim old = oneX();
		old.changed(0, new Order(2_000, true, 5, 20), now.addAndGet(600), false);
		closed(old);
		login();
		game.place(0, 50_000, true, TOTAL, PRICE);
		game.fill(0, TOTAL);
		game.collect(0);
		rest();
		game.place(0, 50_000, true, TOTAL, PRICE);
		rest();
		logout();
		now.addAndGet(600_000);
		game.fill(0, TOTAL);
		V1ClientSim x = oneX();
		assertEquals(Collections.singletonList(0), x.shows(game.slots, now.addAndGet(600)));
		closed(x);
		assertUnits("both", 2 * TOTAL, 50_000);
		assertEquals(2, trades(c, 50_000).size());
		login();
		rest();
		game.collect(0);
		rest();
		logout();
		assertUnits("still both", 2 * TOTAL, 50_000);
		assertEquals(2, trades(c, 50_000).size());
		rebuild();
		assertUnits("after a rebuild", 2 * TOTAL, 50_000);
		assertEquals(2, trades(c, 50_000).size());
	}
}
