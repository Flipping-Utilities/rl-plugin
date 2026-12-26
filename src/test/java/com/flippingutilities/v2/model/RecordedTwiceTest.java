package com.flippingutilities.v2.model;

import com.flippingutilities.v2.model.RecordedTwice.Verdict;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Whether two records are of one GE order ({@link RecordedTwice}). Times are seconds. */
public class RecordedTwiceTest
{
	private static final int MIN = 60, HOUR = 3600;

	/** A record of a buy of 1,000 at 100 each, and how it was seen. */
	private static final class Seen
	{
		private final String id;
		private final long created;
		private final List<FillRecord> fills = new ArrayList<>();
		private long units;
		private long spent;
		private long at;
		private TradeState state = TradeState.ACTIVE;
		private String extra;
		private Long price = 100L;
		private boolean buy = true;

		private Seen(String id, long created)
		{
			this.id = id;
			this.created = created;
			this.at = created;
		}

		/** It had this many at a login. */
		private Seen found(long units, long at)
		{
			return to(units, units * 100, at, Quality.OFFLINE);
		}

		/** It filled up to this many while its PC watched. */
		private Seen filled(long units, long at)
		{
			return to(units, units * 100, at, Quality.LIVE);
		}

		private Seen to(long units, long spent, long at, Quality how)
		{
			long from = how == Quality.LIVE ? at : fills.isEmpty() ? 0 : this.at;
			fills.add(FillRecord.builder().tradeId(id).seq(fills.size()).itemId(560).buy(true).qty(units - this.units).spent(spent - this.spent)
				.atMin(from * 1000).atMax(at * 1000).quality(how).build());
			this.units = units;
			this.spent = spent;
			this.at = at;
			return this;
		}

		/** The 1.x file had it like this, by its average: that keeps no listed price. */
		private Seen in1x(long units, long each, long at)
		{
			price = null;
			return to(units, units * each, at, Quality.LEGACY);
		}

		/** What it is listed at was seen since. */
		private Seen listed(long price)
		{
			this.price = price;
			return this;
		}

		private Seen sale()
		{
			buy = false;
			return this;
		}

		private Seen cancelled(long at)
		{
			this.at = at;
			state = TradeState.CANCELLED;
			return this;
		}

		/** Its PC noted that its slot was without it. */
		private Seen collected(long at)
		{
			extra = SameOrder.collected(trade(), at * 1000).getExtra();
			return this;
		}

		/** Its slot was found without it. */
		private Seen gone(long at)
		{
			extra = "{\"unobs\":1}";
			return cancelled(at);
		}

		private TradeRecord trade()
		{
			return TradeRecord.builder().id(id).account("acc").itemId(560).buy(buy).slot(3).offerPrice(price).totalQty(1000).filledQty(units).spent(spent)
				.state(units == 1000 ? TradeState.COMPLETE : state).createdAt(created * 1000).updatedAt(at * 1000).extra(extra).source("plugin").build();
		}

		private RecordedTwice.Order order()
		{
			return new RecordedTwice.Order(trade(), fills);
		}
	}

	private static Seen seen(String id, long created)
	{
		return new Seen(id, created);
	}

	private static Verdict verdict(Seen a, Seen b, Seen... others)
	{
		List<RecordedTwice.Order> all = new ArrayList<>(Arrays.asList(a.order(), b.order()));
		Arrays.stream(others).forEach(o -> all.add(o.order()));
		Verdict v = RecordedTwice.verdict(all.get(0), all.get(1), all, (t, from, to) -> false);
		assertEquals("either way", v, RecordedTwice.verdict(all.get(1), all.get(0), all, (t, from, to) -> false));
		return v;
	}

	/** A login finds the units and the gp of the last sight on the other PC. */
	@Test
	public void foundAsTheOtherPcLeftIt()
	{
		Seen a = seen("a", 0).filled(300, 60);
		assertEquals(Verdict.ONE, verdict(a, seen("b", HOUR).found(300, HOUR)));
		assertEquals("and it went on there", Verdict.ONE, verdict(a, seen("b", HOUR).found(300, HOUR).filled(1000, 2 * HOUR)));
		assertEquals("weeks later", Verdict.ONE, verdict(a, seen("b", 1000 * HOUR).found(300, 1000 * HOUR)));
		assertEquals("cancelled since", Verdict.ONE, verdict(a, seen("b", HOUR).found(300, HOUR).cancelled(HOUR)));
		assertEquals("other gp", Verdict.TWO, verdict(a, seen("b", HOUR).to(300, 29_000, HOUR, Quality.OFFLINE)));
		// back on the first one
		assertEquals(Verdict.ONE, verdict(seen("a", 0).filled(300, 60).found(500, 3 * HOUR), seen("b", HOUR).found(400, HOUR).filled(500, 2 * HOUR)));
	}

	/** It filled while nobody was logged in; or it ended there and was placed again. */
	@Test
	public void foundWithMore()
	{
		Seen a = seen("a", 0).filled(300, 60);
		assertEquals(Verdict.UNSURE, verdict(a, seen("b", HOUR).found(400, HOUR)));
		assertEquals(Verdict.UNSURE, verdict(a, seen("b", HOUR).found(1000, HOUR)));
		assertEquals("more units for less gp", Verdict.TWO, verdict(a, seen("b", HOUR).to(400, 29_000, HOUR, Quality.OFFLINE)));
	}

	/** That whole orders are alike proves nothing: who buys the same all day has many of them. */
	@Test
	public void bothWhole()
	{
		assertEquals(Verdict.UNSURE, verdict(seen("a", 0).filled(300, 60).found(1000, 2 * HOUR), seen("b", HOUR).found(1000, HOUR)));
		assertEquals("bought at once, twice", Verdict.TWO, verdict(seen("a", 0).filled(1000, 1), seen("b", 100).filled(1000, 101)));
		assertEquals("its end shown again until it is collected, or the next one's", Verdict.UNSURE,
			verdict(seen("a", 0).filled(1000, 60), seen("b", HOUR).found(1000, HOUR)));
		assertEquals("its PC had collected it when it logged out", Verdict.TWO,
			verdict(seen("a", 0).filled(1000, 60).collected(120), seen("b", HOUR).found(1000, HOUR)));
	}

	@Test
	public void unitsBothWatched()
	{
		Seen a = seen("a", 0).filled(300, 60);
		assertEquals("each saw its first units come", Verdict.TWO, verdict(a, seen("b", 30).filled(200, 40)));
		assertEquals("only one PC at a time is logged in", Verdict.TWO, verdict(a, seen("b", 30).found(200, 30)));
		assertEquals("(before any of them)", Verdict.TWO, verdict(seen("a", 0).filled(300, 2 * HOUR), seen("b", 30).found(300, 30)));
	}

	@Test
	public void afterItsEnd()
	{
		Seen ended = seen("a", 0).filled(300, 60).cancelled(120);
		assertEquals("it had no more", Verdict.TWO, verdict(ended, seen("b", HOUR).found(400, HOUR)));
		assertEquals("as many as another one had", Verdict.TWO, verdict(ended, seen("b", HOUR + 200).found(300, HOUR + 200)));
		assertEquals("its slot was found without it", Verdict.TWO, verdict(seen("a", 0).filled(300, 60).gone(HOUR), seen("b", 2 * HOUR).found(300, 2 * HOUR)));
		assertEquals("a login ended it that knew it by the other id", Verdict.ONE,
			verdict(seen("a", 0).filled(300, 60).gone(HOUR), seen("b", HOUR).found(300, HOUR)));
	}

	/** The PC of one of them is ahead or behind. What the clock says against one order counts from an hour on; without proof, from a minute. */
	@Test
	public void wrongClocks()
	{
		for (long ahead : new long[]{5, 5 * MIN, 50 * MIN})
		{
			// one after the other, each watched on its PC
			long t = 10 * HOUR;
			assertEquals(Verdict.TWO, verdict(seen("a", t + ahead).filled(1000, t + ahead + 60), seen("b", t + 90).filled(500, t + 200)));
			assertEquals(Verdict.TWO, verdict(seen("a", t).filled(1000, t + 60), seen("b", t + 90 - ahead).filled(500, t + 200 - ahead)));
			// one order, found as it was left: that the first one's sight is later doesn't make it two
			Verdict v = verdict(seen("a", t + ahead).filled(300, t + ahead + 60), seen("b", t + 90).found(300, t + 90).filled(1000, t + 200));
			assertTrue(v.toString(), v != Verdict.TWO);
		}
		assertEquals("no clock is that wrong", Verdict.TWO, verdict(seen("a", 0).filled(300, 60).filled(400, 3 * HOUR), seen("b", 5 * HOUR).found(300, 5 * HOUR)));
	}

	/**
	 * Both PCs knew an order with 330 units. One saw the rest of it; the other one took the next order for it. What both knew is in both
	 * records, and is of the first one.
	 */
	@Test
	public void theirFirstUnitsAreOfTheOneBefore()
	{
		for (long units : new long[]{330, 460, 1000})
		{
			Seen first = seen("a", 0).filled(330, 60).filled(400, 120).cancelled(130);
			Seen next = seen("a.x", 0).filled(330, 60);
			next = units == 330 ? next.filled(500, 3 * HOUR) : next.found(units, 3 * HOUR);
			Seen other = seen("b", 2 * HOUR).filled(460, 2 * HOUR + 60);
			List<RecordedTwice.Order> all = Arrays.asList(first.order(), next.order(), other.order());
			RecordedTwice.withoutTheOneBefore(all);
			RecordedTwice.Others none = (t, from, to) -> false;
			assertEquals(units == 460 ? Verdict.ONE : units == 1000 ? Verdict.UNSURE : Verdict.TWO, RecordedTwice.verdict(all.get(1), all.get(2), all, none));
			assertEquals(Verdict.TWO, RecordedTwice.verdict(all.get(0), all.get(1), all, none));
			assertEquals(Verdict.TWO, RecordedTwice.verdict(all.get(0), all.get(2), all, none));
			assertEquals(units == 330 ? 2 : 1, all.get(1).fills().size());
			assertEquals(330, all.get(0).fills().get(0).getQty());
		}
	}

	/** Three in a row, all alike: one of them ended in between, or was watched from its start. */
	@Test
	public void anotherOneJustLikeItInBetween()
	{
		Seen a = seen("a", 0).filled(300, 60), c = seen("c", 3 * HOUR).found(300, 3 * HOUR);
		assertEquals(Verdict.ONE, verdict(a, c));
		assertEquals(Verdict.TWO, verdict(a, c, seen("z", HOUR).filled(1000, 2 * HOUR)));
		assertEquals("it's the same one again", Verdict.ONE, verdict(a, c, seen("z", HOUR).found(300, HOUR)));
		assertEquals("(after both: the second one's slot was found without it later still)", Verdict.ONE,
			verdict(a, seen("c", 3 * HOUR).found(300, 3 * HOUR).gone(9 * HOUR), seen("z", 4 * HOUR).filled(1000, 5 * HOUR)));
	}

	/** What is known of the copies counts for the order. */
	/** A PC that never played the account found its end long after: it could have been collected, and the next one was there since. */
	@Test
	public void itsEndWasFoundLater()
	{
		Seen a = seen("a", 0).filled(260, 60), c = seen("c", HOUR).found(980, HOUR).filled(1000, HOUR + 60);
		a.found(1000, 2 * HOUR);
		a.fills.set(1, a.fills.get(1).toBuilder().atMin(a.fills.get(1).getAtMax()).build());
		assertEquals(Verdict.UNSURE, verdict(a, c, seen("z", HOUR + 200).filled(1000, HOUR + 300)));
	}

	@Test
	public void anOrderWithItsCopies()
	{
		RecordedTwice.Order a = seen("a", 0).filled(300, 60).order(), b = seen("b", HOUR).found(300, HOUR).filled(1000, HOUR + 60).order(),
			c = seen("c", 2 * HOUR).found(400, 2 * HOUR).order();
		assertEquals(Verdict.UNSURE, RecordedTwice.verdict(a, c, Arrays.asList(a, c), (t, from, to) -> false));
		a.isAlso(b);
		assertEquals("it was whole by then", Verdict.TWO, RecordedTwice.verdict(a, c, Arrays.asList(a, c), (t, from, to) -> false));
	}

	@Test
	public void whichOnesLookAlike()
	{
		TradeRecord t = seen("a", 0).filled(300, 60).trade();
		List<FillRecord> fills = seen("b", 0).filled(300, 60).fills;
		for (TradeRecord o : new TradeRecord[]{t.toBuilder().offerPrice(101L).build(), t.toBuilder().slot(4).build(), t.toBuilder().totalQty(1001).build(),
			t.toBuilder().buy(false).build(), t.toBuilder().itemId(561).build()})
		{
			assertTrue(o.toString(), RecordedTwice.alike(Arrays.asList(new RecordedTwice.Order(t, fills), new RecordedTwice.Order(o, fills))).isEmpty());
		}
		TradeRecord noSlot = t.toBuilder().slot(null).build();
		assertTrue("not known", RecordedTwice.alike(Arrays.asList(new RecordedTwice.Order(noSlot, fills), new RecordedTwice.Order(noSlot, fills))).isEmpty());
		assertEquals(1, RecordedTwice.alike(Arrays.asList(new RecordedTwice.Order(t, fills), new RecordedTwice.Order(t.toBuilder().id("b").build(), fills))).size());
	}

	private static boolean alike(Seen a, Seen b)
	{
		List<List<RecordedTwice.Order>> lists = RecordedTwice.alike(Arrays.asList(a.order(), b.order()));
		assertEquals("either way", lists.size(), RecordedTwice.alike(Arrays.asList(b.order(), a.order())).size());
		assertEquals(!lists.isEmpty(), SameOrder.alike(a.trade(), b.trade()));
		return !lists.isEmpty();
	}

	/** Both PCs' 1.x files had the order while it was running. A buy costs at most what it is listed at, a sale brings at least that. */
	@Test
	public void theListedPriceIsntKnown()
	{
		assertTrue(alike(seen("a", 0).in1x(300, 98, 60), seen("b", 0).in1x(200, 97, 50)));
		assertTrue(alike(seen("a", 0).in1x(300, 98, 60), seen("b", 0).in1x(300, 98, 60).listed(98)));
		assertTrue("filled cheaper", alike(seen("a", 0).in1x(300, 98, 60), seen("b", 0).in1x(300, 98, 60).listed(120)));
		assertFalse("it cost more", alike(seen("a", 0).in1x(300, 98, 60), seen("b", 0).in1x(300, 90, 60).listed(97)));
		assertTrue(alike(seen("a", 0).sale().in1x(300, 98, 60), seen("b", 0).sale().in1x(300, 98, 60).listed(98)));
		assertTrue("sold dearer", alike(seen("a", 0).sale().in1x(300, 98, 60), seen("b", 0).sale().in1x(300, 98, 60).listed(80)));
		assertFalse("it brought less", alike(seen("a", 0).sale().in1x(300, 98, 60), seen("b", 0).sale().in1x(300, 105, 60).listed(100)));
		assertFalse("they are compared by what is known", alike(seen("a", 0).in1x(300, 98, 60), seen("b", 0).sale().in1x(300, 98, 60)));
		assertFalse("over in the 1.x file", alike(seen("a", 0).in1x(300, 98, 60).cancelled(70), seen("b", 0).in1x(300, 98, 60)));
		assertFalse("whole there", alike(seen("a", 0).in1x(1000, 98, 60), seen("b", 0).in1x(300, 98, 60).listed(98)));
		// with each price that fits
		Seen a = seen("a", 0).in1x(300, 98, 60), b = seen("b", 0).in1x(300, 98, 60).listed(98), c = seen("c", 0).in1x(300, 98, 60).listed(99);
		assertEquals("[[a, b], [a, c]]", RecordedTwice.alike(Arrays.asList(a.order(), b.order(), c.order())).stream()
			.map(l -> l.stream().map(o -> o.trade.getId()).sorted().collect(java.util.stream.Collectors.toList())).sorted(java.util.Comparator.comparing(String::valueOf))
			.collect(java.util.stream.Collectors.toList()).toString());
	}

	/** It is asked: a 1.x file can be old, and orders just alike have been placed since. What proves two orders still does. */
	@Test
	public void anOrderOf1xIsNeverJoinedByItself()
	{
		assertEquals(Verdict.UNSURE, verdict(seen("a", 0).in1x(300, 98, 60), seen("b", 0).in1x(300, 98, 60)));
		assertEquals("the other file is behind", Verdict.UNSURE, verdict(seen("a", 0).in1x(300, 98, 60), seen("b", 0).in1x(200, 98, 50)));
		assertEquals("it went on", Verdict.UNSURE, verdict(seen("a", 0).in1x(300, 98, 60), seen("b", 0).in1x(300, 98, 60).listed(98).to(700, 68_600, HOUR, Quality.LIVE)));
		assertEquals("found as it was left", Verdict.UNSURE, verdict(seen("a", 0).in1x(300, 98, 60), seen("b", HOUR).listed(98).to(300, 29_400, HOUR, Quality.OFFLINE)));
		assertEquals("it went on in both, and one found what the other's file had", Verdict.UNSURE, verdict(
			seen("a", 0).in1x(300, 98, 60).listed(98).to(400, 39_200, HOUR, Quality.OFFLINE).to(1000, 98_000, 2 * HOUR, Quality.LIVE),
			seen("b", 0).in1x(400, 98, 90).listed(98).to(1000, 98_000, 3 * HOUR, Quality.OFFLINE)));
		assertEquals("(only one is of a 1.x file: as any other)", Verdict.ONE,
			verdict(seen("a", 0).in1x(300, 98, 60).listed(98), seen("b", HOUR).listed(98).to(300, 29_400, HOUR, Quality.OFFLINE)));
		assertEquals("weeks ago", Verdict.UNSURE, verdict(seen("a", 0).in1x(300, 98, 60), seen("b", 1000 * HOUR).in1x(300, 98, 1000 * HOUR)));
		assertEquals("it had more before", Verdict.TWO, verdict(seen("a", 0).in1x(300, 98, 60), seen("b", 5 * HOUR).in1x(200, 98, 5 * HOUR)));
		assertEquals("it ended before that", Verdict.TWO, verdict(seen("a", 0).in1x(300, 98, 60).listed(98).to(400, 39_200, HOUR, Quality.LIVE).cancelled(HOUR + 60),
			seen("b", 5 * HOUR).in1x(500, 98, 5 * HOUR)));
	}

	/** While it runs an answer would say what is in the slot: an end that somebody saw comes first, not one that was guessed. */
	@Test
	public void anOrderOf1xIsAskedAboutOnceItIsOver()
	{
		RecordedTwice.Order runs = seen("a", 0).in1x(300, 98, 60).order(), other = seen("b", 0).in1x(300, 98, 60).order(),
			over = seen("b", 0).in1x(300, 98, 60).listed(98).to(1000, 98_000, HOUR, Quality.LIVE).order(),
			cancelled = seen("b", 0).in1x(300, 98, 60).listed(98).cancelled(HOUR).order(),
			gone = seen("b", 0).in1x(300, 98, 60).gone(HOUR).order(),
			priced = seen("b", 0).in1x(300, 98, 60).listed(98).order(), of2 = seen("c", HOUR).listed(98).to(400, 39_200, HOUR, Quality.OFFLINE).order();
		assertTrue(RecordedTwice.asksLater(runs, other));
		assertTrue(RecordedTwice.asksLater(runs, gone));
		assertTrue(RecordedTwice.asksLater(runs, of2));
		assertTrue("both are of 1.x files", RecordedTwice.asksLater(priced, seen("a", 0).in1x(300, 98, 60).listed(98).order()));
		assertFalse(RecordedTwice.asksLater(runs, over));
		assertFalse(RecordedTwice.asksLater(cancelled, runs));
		assertFalse("as any two of 2.0", RecordedTwice.asksLater(priced, of2));
	}

	/** 1.x keeps an average that is rounded down: up to 1 gp for each unit is missing, in either file. */
	@Test
	public void theAverageOf1xIsRounded()
	{
		for (boolean buy : new boolean[]{true, false})
		{
			for (long gp : new long[]{29_399, 29_400, 29_550, 29_699, 29_700})
			{
				Seen a = seen("a", 0).in1x(300, 98, 60), b = seen("b", HOUR).listed(buy ? 200 : 50).to(300, gp, HOUR, Quality.OFFLINE);
				if (!buy)
				{
					a.sale();
					b.sale();
				}
				assertEquals(gp + "", gp < 29_400 || gp > 29_699 ? Verdict.TWO : Verdict.UNSURE, verdict(a, b));
			}
		}
		// a sale for 98.9 each isn't listed at 99, whole gp or not
		assertTrue(alike(seen("a", 0).sale().in1x(300, 98, 60), seen("b", 0).sale().in1x(300, 98, 60).listed(98)));
		assertEquals("more units, for less gp", Verdict.TWO, verdict(seen("a", 0).in1x(300, 98, 60), seen("b", HOUR).listed(200).to(301, 29_399, HOUR, Quality.OFFLINE)));
		assertEquals("(another file's average, 1 gp apart)", Verdict.TWO, verdict(seen("a", 0).in1x(300, 98, 60), seen("b", 0).in1x(300, 99, 60)));
	}

	/** A copy has what the other one does; more is known of both later. */
	@Test
	public void whatWasACopyCanBeAnotherOrder()
	{
		Seen a = seen("a", 0).filled(300, 60), b = seen("b", HOUR).found(300, HOUR);
		assertTrue(RecordedTwice.stillOne(a.trade(), a.fills, b.trade(), b.fills));
		b.filled(700, HOUR + 60);
		assertTrue(RecordedTwice.stillOne(a.trade(), a.fills, b.trade(), b.fills));
		a.filled(1000, HOUR + 30);
		assertFalse("each PC saw units 300 to 700 come", RecordedTwice.stillOne(a.trade(), a.fills, b.trade(), b.fills));
	}

	/** They were joined once, and aren't any more: what the first one got from the other isn't something its PC saw. */
	@Test
	public void theyWereJoinedOnce()
	{
		Seen b = seen("b", HOUR).found(300, HOUR).filled(700, HOUR + 60);
		assertEquals(Verdict.ONE, verdict(seen("a", 0).filled(300, 60).filled(700, HOUR + 60), b));
		assertEquals("only the player said so", Verdict.UNSURE, verdict(seen("a", 0).filled(200, 60).found(300, HOUR).filled(700, HOUR + 60), b));
	}

	/** What isn't compared is two orders: the same as when each is compared with every other one. */
	@Test
	public void onlyNeighboursAreCompared()
	{
		int[] pairs = new int[3];
		for (long seed = 0; seed < 4_000; seed++)
		{
			java.util.Random r = new java.util.Random(seed);
			long at = 0, step = r.nextBoolean() ? 2 * HOUR : 20 * MIN;
			List<RecordedTwice.Order> all = new ArrayList<>();
			for (int i = 0; i < 9; i++)
			{
				at += r.nextInt(5) == 0 ? 1 : (long) (step * r.nextDouble() * 2);
				Seen o = seen("o" + (9 - i), at);
				long t = at;
				int[] units = {300, 400, 1000};
				int how = r.nextInt(8);
				for (int k = how == 0 ? 2 : r.nextInt(3); k < 3; k++)
				{
					// (one PC can see it long after the other one did)
					t += r.nextInt(4) == 0 ? (long) (step * 2 * r.nextDouble()) : r.nextInt(3 * MIN);
					boolean live = how != 0 && r.nextBoolean();
					o.to(units[k], units[k] * 100 + (r.nextInt(12) == 0 ? 1 : 0), t, live ? Quality.LIVE : Quality.OFFLINE);
					if (r.nextInt(4) == 0)
					{
						break;
					}
				}
				if (o.units < 1000 && r.nextInt(6) > 0)
				{
					t += r.nextInt(20 * MIN);
					o = r.nextInt(3) == 0 ? o.gone(t) : o.cancelled(t);
				}
				if (o.state != TradeState.ACTIVE && r.nextInt(4) == 0)
				{
					o.collected(t + r.nextInt(HOUR));
				}
				all.add(o.order());
			}
			if (r.nextInt(3) == 0)
			{
				int first = r.nextInt(8);
				all.get(first).isAlso(all.remove(first + 1));
			}
			all = RecordedTwice.alike(all).get(0);
			List<int[]> near = RecordedTwice.near(all);
			for (int i = 0; i < all.size(); i++)
			{
				for (int k = i + 1; k < all.size(); k++)
				{
					int[] later = near.get(i);
					boolean compared = Arrays.binarySearch(later, k) >= 0;
					Verdict v = RecordedTwice.verdict(all.get(i), all.get(k), all, (t, from, to) -> false);
					pairs[compared ? v == Verdict.TWO ? 1 : 0 : 2]++;
					assertTrue("seed " + seed + ": " + i + ", " + k + " are " + v, compared || v == Verdict.TWO);
				}
			}
		}
		assertTrue(Arrays.toString(pairs), pairs[0] > 1_000 && pairs[2] > 20_000);
	}

	/** Who buys the same all year: also with an order that nobody saw end, and one that a login found whole each time. */
	@Test
	public void manyAlikeAreNotEachComparedWithAll()
	{
		int n = 20_000;
		for (int how = 0; how < 4; how++)
		{
			List<RecordedTwice.Order> all = new ArrayList<>();
			for (int i = 0; i < n; i++)
			{
				long at = i * 40L * MIN;
				Seen o = seen("o" + i, at);
				all.add((how == 1 && i % 100 == 50 ? o.filled(300, at + MIN) : how == 2 && i % 3 == 0 || how == 3 && i % 20 < 5 ? o.found(1000, at + MIN) : o.filled(1000, at + MIN)).order());
			}
			long pairs = RecordedTwice.near(all).stream().mapToLong(l -> l.length).sum();
			assertTrue(how + ": " + pairs, pairs < 6L * n);
		}
	}
}
