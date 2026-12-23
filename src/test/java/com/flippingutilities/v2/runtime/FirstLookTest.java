package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.runtime.GameSim.Order;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;
import org.junit.experimental.categories.Category;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The first look at a GE slot after a login, every combination of what decides it ({@link com.flippingutilities.v2.model.SameOrder}):
 * what the tracker knew of the slot, what the journal says happened there since, and what the slot shows. {@code SameOrderTest}
 * tells the single cases, {@link RandomPlayTest} plays them in long sessions.
 * <p>
 * The first order is seen placed here and leaves the slot at some fill; it goes on elsewhere, or not, and may end there; the same
 * offer may be placed again there. The other side (another PC, by sync, or a 1.x client of this profile) recorded each step, or not.
 * After that the slot's order goes on here, live or while logged out again, or in 1.x before the next login: then the import
 * decides which order it is.
 */
public class FirstLookTest extends RecordingFixture
{
	private enum By
	{
		ANOTHER_PC, ONE_X
	}

	private static final int TOTAL = 10;
	private static final int PRICE = 50;

	private enum End
	{
		OPEN, COMPLETE, CANCELLED
	}

	private enum After
	{
		/** The slot's order fills up while watched. */
		LIVE,
		/** It fills up while logged out again. */
		AWAY,
		/** It gets a few units more in a 1.x client. */
		IN_1X,
		/** Nothing more happens to it. */
		NOTHING
	}

	/** One history of a slot. */
	private static final class Case
	{
		By by;
		int item;
		/** What this PC saw of the first order. */
		int here;
		/** What it got elsewhere in all, and how it was left. */
		int there;
		End end;
		boolean firstRecorded;
		/** The second order's fill at the login, -1: none (the slot is empty when the first one ended). */
		int second;
		boolean secondRecorded;
		After after;
		/** The orders; {@link Order#seen}: units this PC or a recorded line knows of. */
		Order a;
		Order b;

		@Override
		public String toString()
		{
			return by + ": first " + here + " here, " + there + " there, " + end + (firstRecorded ? " (recorded)" : " (not recorded)")
				+ (second < 0 ? ", nothing after it" : ", again " + second + (secondRecorded ? " (recorded)" : " (not recorded)")) + ", then "
				+ after;
		}
	}

	/**
	 * What nobody can tell from the game and the journal, so one order's units are missing, or two count as one: the first one's
	 * end wasn't recorded, and what the slot shows (or a 1.x file, which doesn't say what that client found) can be it, further along.
	 */
	private static boolean unknowable(Case x)
	{
		int shown = x.after == After.IN_1X ? x.second + in1x(x.second) : x.second;
		return x.second >= 0 && !x.firstRecorded && !x.secondRecorded && shown >= x.here;
	}

	/** Units an order gets in the 1.x client ({@link After#IN_1X}). */
	private static int in1x(int filled)
	{
		return filled == TOTAL - 1 ? 1 : 2;
	}

	private static List<Case> cases()
	{
		List<Case> out = new ArrayList<>();
		for (By by : By.values())
		{
			for (int here : new int[]{0, 4})
			{
				for (int there : new int[]{here, 7, TOTAL})
				{
					for (End end : End.values())
					{
						if ((end == End.COMPLETE) == (there == TOTAL))
						{
							seconds(out, by, here, there, end);
						}
					}
				}
			}
		}
		return out;
	}

	private static void seconds(List<Case> out, By by, int here, int there, End end)
	{
		for (int second : end == End.OPEN ? new int[]{-1} : new int[]{-1, 0, 2, 4, 7, TOTAL})
		{
			for (int recorded = 0; recorded < 4; recorded++)
			{
				for (After after : After.values())
				{
					Case x = new Case();
					x.by = by;
					x.here = here;
					x.there = there;
					x.end = end;
					x.firstRecorded = (recorded & 1) != 0;
					x.second = second;
					x.secondRecorded = (recorded & 2) != 0;
					x.after = after;
					x.item = 3000 + out.size();
					// nothing to record (the same case as not recorded), or nothing left in the slot that could go on
					boolean nothingToRecord = x.firstRecorded && (there == 0 || there == here && end == End.OPEN) || x.secondRecorded && second <= 0
						|| recorded == 0 && by == By.ONE_X;
					boolean over = second < 0 ? end != End.OPEN : second == TOTAL;
					// a 1.x client records nothing of an order it finds with nothing filled until it has a fill: like any other
					if (!nothingToRecord && !(over && after != After.NOTHING))
					{
						out.add(x);
					}
				}
			}
		}
	}

	/** Combinations that were wrong once, or are the plainest of their kind: a few seconds. */
	private static boolean plain(Case x)
	{
		boolean endedThere = x.firstRecorded && x.end != End.OPEN;
		return endedThere && x.here == 0 && x.second == 0 && x.after == After.AWAY
			|| endedThere && x.here == 4 && x.there == TOTAL && (x.second == 4 || x.second == 7) && x.after == After.LIVE
			|| endedThere && x.here == 0 && x.there == 7 && x.second == TOTAL && !x.secondRecorded
			|| !x.firstRecorded && x.secondRecorded && x.here == 4 && x.second == 2 && x.after == After.IN_1X
			|| x.end == End.OPEN && x.after == After.AWAY;
	}

	@Test
	public void theOnesThatWereWrongOnce() throws Exception
	{
		List<Case> some = new ArrayList<>(cases());
		some.removeIf(x -> !plain(x));
		check(some, 15);
	}

	@Test
	@Category(SlowTests.class)
	public void everyCombination() throws Exception
	{
		check(cases(), 500);
	}

	private void check(List<Case> all, int atLeast) throws Exception
	{
		begin(90);
		List<String> wrong = new ArrayList<>();
		for (int i = 0; i < all.size(); i += 7)
		{
			play(all.subList(i, Math.min(all.size(), i + 7)));
		}
		int[] n = {0, 0};
		wrong(all, "", wrong, n);
		// the same facts and the 1.x file again, put together anew: nothing more, nothing less
		assertTrue(c.rt.rebuild(A, com.flippingutilities.v2.migration.MigrationMode.RECALC, null, null).join());
		settle();
		wrong(all, "after a rebuild, ", wrong, new int[2]);
		int checked = n[0];
		int unknowable = n[1];
		System.out.println("FIRST LOOK " + checked + " cases, and " + unknowable + " nobody can tell; wrong " + wrong.size());
		wrong.forEach(w -> System.out.println("FIRST LOOK WRONG " + w));
		assertTrue(checked + " cases", checked >= atLeast);
		assertEquals(new ArrayList<String>(), wrong);
	}

	private void wrong(List<Case> all, String when, List<String> wrong, int[] n) throws Exception
	{
		Map<Integer, Long> got = recorded(c);
		for (Case x : all)
		{
			long units = got.getOrDefault(x.item, 0L);
			int trades = trades(c, x.item).size();
			long want = x.a.seen + (x.b == null ? 0 : x.b.seen);
			if (unknowable(x))
			{
				n[1]++;
				// never more than there was, and all of what the slot showed
				long truth = x.a.filled + x.b.filled;
				if (units > truth || units < Math.max(x.a.seen, x.b.seen) || trades > 2)
				{
					wrong.add(when + x + ": " + units + " units of " + truth + ", " + trades + " trades" + lines(c, x.item));
				}
				continue;
			}
			n[0]++;
			int orders = (x.a.seen > 0 ? 1 : 0) + (x.b != null && x.b.seen > 0 ? 1 : 0);
			if (units != want || trades > orders)
			{
				wrong.add(when + x + ": " + units + " units, seen " + want + "; " + trades + " trades, " + orders + " orders" + lines(c, x.item));
			}
		}
	}

	/** The same offer placed right after a login, whose slot showed empty: the order before it ended while nobody watched. */
	private static final class Again
	{
		int item;
		int here;
		int there;
		/** Placed before the plugin read the GE (3 s after a login), or after. */
		boolean beforeTheRead;
		/** The client closes right away, or a while later. */
		boolean closedAtOnce;
		int watched;
		After after;
		Order a;
		Order b;

		@Override
		public String toString()
		{
			return "first " + here + " here, " + there + " there, again " + (beforeTheRead ? "before" : "after") + " the read, " + watched
				+ " watched, closed " + (closedAtOnce ? "at once" : "later") + ", then " + after;
		}
	}

	private static List<Again> agains()
	{
		List<Again> out = new ArrayList<>();
		for (int how = 0; how < 4; how++)
		{
			for (int here : new int[]{0, 4})
			{
				for (int there : new int[]{here, 7, TOTAL})
				{
					for (int watched : new int[]{0, 2, 5})
					{
						for (After after : After.values())
						{
							Again x = new Again();
							x.beforeTheRead = (how & 1) != 0;
							x.closedAtOnce = (how & 2) != 0;
							x.here = here;
							x.there = there;
							x.watched = watched;
							x.after = after;
							x.item = 5000 + out.size();
							out.add(x);
						}
					}
				}
			}
		}
		return out;
	}

	/** Everything can be told here: the second order was seen starting. (Seed 1961: none of it had filled when the client closed.) */
	@Test
	@Category(SlowTests.class)
	public void theSameOfferRightAfterALogin() throws Exception
	{
		playAgain(agains());
	}

	@Test
	public void theSameOfferRightAfterALoginInShort() throws Exception
	{
		List<Again> some = agains();
		some.removeIf(x -> !(x.beforeTheRead && x.closedAtOnce && x.here == 4 && x.there == TOTAL));
		playAgain(some);
	}

	private void playAgain(List<Again> all) throws Exception
	{
		begin(90);
		for (int from = 0; from < all.size(); )
		{
			int to = from;
			while (to < all.size() && to < from + 7 && all.get(to).beforeTheRead == all.get(from).beforeTheRead
				&& all.get(to).closedAtOnce == all.get(from).closedAtOnce)
			{
				to++;
			}
			playAgainTogether(all.subList(from, to));
			from = to;
		}
		List<String> wrong = new ArrayList<>();
		for (String when : new String[]{"", "after a rebuild, "})
		{
			if (!when.isEmpty())
			{
				assertTrue(c.rt.rebuild(A, com.flippingutilities.v2.migration.MigrationMode.RECALC, null, null).join());
				settle();
			}
			Map<Integer, Long> got = recorded(c);
			for (Again x : all)
			{
				long units = got.getOrDefault(x.item, 0L);
				long want = x.a.seen + x.b.seen;
				int trades = trades(c, x.item).size();
				if (units != want || trades > (x.a.seen > 0 ? 1 : 0) + (x.b.seen > 0 ? 1 : 0))
				{
					wrong.add(when + x + ": " + units + " units, seen " + want + "; " + trades + " trades" + lines(c, x.item));
				}
			}
		}
		System.out.println("AGAIN " + all.size() + " cases, wrong " + wrong.size());
		wrong.forEach(w -> System.out.println("AGAIN WRONG " + w));
		assertEquals(new ArrayList<String>(), wrong);
	}

	private void playAgainTogether(List<Again> cases) throws Exception
	{
		login();
		if (game.slots[7] == null)
		{
			game.place(7, 9999, true, 1_000_000, 5);
			game.fill(7, 10);
		}
		for (int i = 0; i < cases.size(); i++)
		{
			Again x = cases.get(i);
			x.a = game.place(i, x.item, true, TOTAL, PRICE);
			if (x.here > 0)
			{
				game.fill(i, x.here);
			}
		}
		rest();
		logout();
		now.addAndGet(600_000);
		for (int i = 0; i < cases.size(); i++)
		{
			// it went on and ended on mobile, and was collected there
			Again x = cases.get(i);
			x.a.filled = x.there;
			game.slots[i] = null;
		}
		now.addAndGet(600_000);
		if (cases.get(0).beforeTheRead)
		{
			game.login(name, true, false);
			game.ticks(1);
		}
		else
		{
			login();
		}
		for (int i = 0; i < cases.size(); i++)
		{
			Again x = cases.get(i);
			x.b = game.place(i, x.item, true, TOTAL, PRICE);
			x.b.known = true;
			if (x.watched > 0)
			{
				game.fill(i, x.watched);
			}
		}
		if (!cases.get(0).closedAtOnce)
		{
			rest();
		}
		game.close();
		close(c);
		c = client();
		plugIn(c);
		now.addAndGet(600_000);
		V1ClientSim x = oneX();
		for (int i = 0; i < cases.size(); i++)
		{
			if (cases.get(i).after == After.IN_1X)
			{
				Order o = game.slots[i];
				V1ClientSim.Order p = x.found(i, o.item, true, TOTAL, PRICE, o.filled);
				o.filled += 2;
				o.spent += 2 * PRICE;
				o.seen = o.filled;
				x.snapshot(p, 2, false, now.addAndGet(1_000));
			}
		}
		saved(x);
		now.addAndGet(600_000);
		login();
		for (int i = 0; i < cases.size(); i++)
		{
			if (cases.get(i).after == After.LIVE)
			{
				game.fill(i, TOTAL);
			}
		}
		rest();
		logout();
		now.addAndGet(600_000);
		for (int i = 0; i < cases.size(); i++)
		{
			if (cases.get(i).after == After.AWAY)
			{
				game.fill(i, TOTAL);
			}
		}
		login();
		for (int i = 0; i < cases.size(); i++)
		{
			game.collect(i);
		}
		rest();
		logout();
		now.addAndGet(600_000);
	}

	/** Up to seven histories at once, a slot each; the eighth slot holds an order all the time (the GE is never empty). */
	private void play(List<Case> cases) throws Exception
	{
		login();
		if (game.slots[7] == null)
		{
			game.place(7, 9999, true, 1_000_000, 5);
			game.fill(7, 10);
		}
		for (int i = 0; i < cases.size(); i++)
		{
			Case x = cases.get(i);
			x.a = game.place(i, x.item, true, TOTAL, PRICE);
			if (x.here > 0)
			{
				game.fill(i, x.here);
			}
		}
		rest();
		logout();
		now.addAndGet(600_000);
		elsewhere(cases);
		now.addAndGet(600_000);
		V1ClientSim x = oneX();
		for (int i = 0; i < cases.size(); i++)
		{
			Case y = cases.get(i);
			if (y.after == After.IN_1X)
			{
				Order o = game.slots[i];
				int more = in1x(o.filled);
				V1ClientSim.Order p = x.found(i, y.item, true, TOTAL, PRICE, o.filled);
				o.filled += more;
				o.spent += more * PRICE;
				o.seen = o.filled;
				x.snapshot(p, more, false, now.addAndGet(1_000));
			}
		}
		saved(x);
		now.addAndGet(600_000);
		login();
		fill(cases, After.LIVE);
		rest();
		logout();
		now.addAndGet(600_000);
		fill(cases, After.AWAY);
		login();
		for (int i = 0; i < cases.size(); i++)
		{
			if (game.slots[i] != null)
			{
				game.collect(i);
			}
		}
		rest();
		logout();
		now.addAndGet(600_000);
	}

	private void fill(List<Case> cases, After when)
	{
		for (int i = 0; i < cases.size(); i++)
		{
			if (cases.get(i).after == when)
			{
				game.fill(i, TOTAL);
			}
		}
	}

	/** A 1.x client of the profile (the Plugin Hub release), logged in to the account. */
	private V1ClientSim oneX()
	{
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		return x;
	}

	/** It logs out; 2.0 imports what it recorded. */
	private void saved(V1ClientSim x) throws Exception
	{
		x.logout();
		c.rt.checkV1Soon();
		settle();
	}

	/** What happens to the slots in the other client: how each first order ended, then what was placed after it. */
	private void elsewhere(List<Case> cases) throws Exception
	{
		V1ClientSim oneX = cases.stream().anyMatch(x -> x.by == By.ONE_X) ? oneX() : null;
		for (int i = 0; i < cases.size(); i++)
		{
			Case x = cases.get(i);
			long at = now.addAndGet(1_000);
			if (x.firstRecorded && x.by == By.ONE_X)
			{
				oneX.snapshot(oneX.found(i, x.item, true, TOTAL, PRICE, x.here), x.there - x.here, x.end == End.CANCELLED, at);
				x.a.seen = x.there;
			}
			else if (x.firstRecorded)
			{
				// the other PC has this one's journal: the same trade, or its own when nothing was recorded here
				List<TradeRecord> known = trades(c, x.item);
				record(i, x.item, known.isEmpty() ? "there-a-" + x.item : known.get(0).getId(), x.there, x.there - x.here, x.end,
					known.isEmpty() ? at - 500 : known.get(0).getCreatedAt(), at, known.isEmpty() ? 0 : 1);
				x.a.seen = x.there;
			}
			x.a.filled = x.there;
			x.a.spent = x.there * PRICE;
			x.a.state = state(x.end);
			if (x.end != End.OPEN)
			{
				game.slots[i] = null;
			}
		}
		now.addAndGet(60_000);
		for (int i = 0; i < cases.size(); i++)
		{
			Case x = cases.get(i);
			if (x.second < 0)
			{
				continue;
			}
			long at = now.addAndGet(1_000);
			x.b = new Order(x.item, true, TOTAL, PRICE);
			x.b.filled = x.second;
			x.b.spent = x.second * PRICE;
			End end = x.second == TOTAL ? End.COMPLETE : End.OPEN;
			x.b.state = state(end);
			game.slots[i] = x.b;
			if (x.secondRecorded)
			{
				x.b.seen = x.second;
				x.b.known = true;
				if (x.by == By.ONE_X)
				{
					place(oneX, i, x, at);
				}
				else
				{
					record(i, x.item, "there-b-" + x.item, x.second, x.second, end, at - 500, at, 0);
				}
			}
		}
		if (oneX != null)
		{
			saved(oneX);
		}
		settle();
	}

	private void place(V1ClientSim oneX, int slot, Case x, long at)
	{
		List<V1ClientSim.Order> taken = new ArrayList<>();
		for (int i = 0; i < 8; i++)
		{
			if (i != slot)
			{
				taken.add(new V1ClientSim.Order(name, i, 1, true, 1, 1, java.time.Instant.ofEpochMilli(1)));
			}
		}
		oneX.place(x.item, true, TOTAL, PRICE, x.second, at, taken);
	}

	private static GrandExchangeOfferState state(End e)
	{
		return e == End.OPEN ? GrandExchangeOfferState.BUYING : e == End.COMPLETE ? GrandExchangeOfferState.BOUGHT
			: GrandExchangeOfferState.CANCELLED_BUY;
	}

	private void record(int slot, int item, String id, int filled, int more, End end, long created, long at, int seq) throws Exception
	{
		List<LedgerRecord> lines = new ArrayList<>();
		lines.add(TradeRecord.builder().id(id).account(A).itemId(item).buy(true).slot(slot).offerPrice((long) PRICE).totalQty(TOTAL)
			.filledQty(filled).spent(filled * PRICE).state(end == End.OPEN ? TradeState.ACTIVE : end == End.COMPLETE ? TradeState.COMPLETE
				: TradeState.CANCELLED).createdAt(created).updatedAt(at).source("plugin").build());
		if (more > 0)
		{
			lines.add(FillRecord.builder().tradeId(id).seq(seq).account(A).itemId(item).buy(true).qty(more).spent(more * PRICE).atMin(at)
				.atMax(at).quality(Quality.LIVE).build());
		}
		c.rt.engine().append(A, lines).join();
	}
}
