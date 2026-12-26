package com.flippingutilities.v2.model;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Whether records of alike orders are of one order: two PCs went on with it without the other one's lines, and each recorded it under an
 * id of its own (docs/v2/sync.md, "One order, two PCs"). An order's units and gp only grow, it ends once, a slot holds one order at a time,
 * and one PC at a time is logged in: what anybody saw that one order can't have done makes it two. That nothing speaks against it isn't
 * enough to join them ({@link Verdict#UNSURE}): units joined by mistake are gone, and nobody would notice.
 */
public final class RecordedTwice
{
	public enum Verdict
	{
		/** One order: a login found exactly what the other PC had last seen, and nothing speaks against it. */
		ONE,
		/** One order explains it, and so do two: it was further along when the other PC found it, or placed again where nobody recorded it. */
		UNSURE,
		TWO
	}

	/** The clocks of two PCs can be this far apart: what is closer together doesn't say which came first. */
	static final long CLOCKS_MS = 60_000;
	/** No clock is that wrong for long. */
	static final long ANY_CLOCK_MS = 3_600_000;
	/** Another order was in the slot in between, by more than this. */
	private static final long BETWEEN_MS = 10_000;

	private RecordedTwice()
	{
	}

	/** How much of an order was filled, and for how much, at some time. */
	private static final class Sight
	{
		final long at;
		final long units;
		final long gp;
		/** As much as that can have been: 1.x keeps an average that is rounded down. */
		final long gpMax;
		/** A login found it like this. */
		final boolean found;
		/** The units before the fill that ends here; -1: it isn't the end of one. */
		final long first;

		Sight(long at, long units, long gp, long gpMax, boolean found, long first)
		{
			this.gpMax = gpMax;
			this.first = first;
			this.at = at;
			this.units = units;
			this.gp = gp;
			this.found = found;
		}
	}

	/** What one record says about its order: how it was seen, and what filled while its PC watched. */
	private static final class Story
	{
		final TradeRecord trade;
		final List<FillRecord> fills;
		final List<Sight> sights = new ArrayList<>();
		/** Units {from, to} that filled in one session of its PC. */
		final List<long[]> watched = new ArrayList<>();
		/** When its end was seen, or null. */
		final Long end;
		/** When its slot was without it after that, or null: not known. */
		final Long collected;
		/** Nobody has it open any more: its end was seen, or its slot without it. */
		final boolean over;
		/** From when on its slot had been found without it. */
		final long goneAt;
		final long units;
		/** When it had its first units. */
		final long since;
		final long until;
		/** When it was seen last. */
		final long last;

		/** @param not times of fills that another record tells about */
		Story(TradeRecord t, List<FillRecord> fills, Set<Long> not)
		{
			trade = t;
			this.fills = fills;
			long q = 0, sp = 0, spMax = 0;
			for (FillRecord f : fills)
			{
				boolean live = f.getQuality() == Quality.LIVE, own = !not.contains(f.getAtMax());
				if (own && (live || f.getAtMin() < f.getAtMax()))
				{
					sights.add(new Sight(f.getAtMin(), q, sp, spMax, false, -1)); // (when it was last seen without these units)
				}
				if (own && live)
				{
					watched.add(new long[]{q, q + f.getQty()});
				}
				q += f.getQty();
				sp += f.getSpent();
				spMax = f.getQuality() == Quality.LEGACY ? sp + q - 1 : sp; // (what filled since is counted from what the GE said)
				if (own)
				{
					sights.add(new Sight(f.getAtMax(), q, sp, spMax, !live, q - f.getQty()));
				}
			}
			units = Math.max(q, t.getFilledQty()); // (not all of its fills are written yet)
			// (the site keeps the mark of an end that was guessed)
			boolean seen = SameOrder.ended(t) || t.getState() != TradeState.ACTIVE && fills.get(fills.size() - 1).getAtMax() >= t.getUpdatedAt();
			end = seen ? (Long) t.getUpdatedAt() : null;
			collected = end == null ? null : SameOrder.collectedAt(t);
			over = t.getState() != TradeState.ACTIVE;
			goneAt = seen ? Long.MAX_VALUE : SameOrder.overAt(t);
			FillRecord first = fills.get(0);
			since = first.getQuality() == Quality.LIVE ? first.getAtMin() : first.getAtMax();
			// (a login that found it whole can have found the end of another one just like it, placed since on another PC)
			FillRecord f = fills.get(fills.size() - 1);
			last = Math.max(t.getUpdatedAt(), f.getAtMax());
			// (and when its slot was found without it, nobody saw it any more)
			until = end != null && fills.size() > 1 && f.getQuality() != Quality.LIVE ? f.getAtMin() < f.getAtMax() ? f.getAtMin()
				: fills.get(fills.size() - 2).getAtMax() : over && end == null ? f.getAtMax() : last;
		}

		/** It was running in its PC's 1.x file: who saw it there, and when it was placed, isn't known. */
		private boolean of1x()
		{
			return fills.get(0).getQuality() == Quality.LEGACY;
		}

		private boolean madeAfter(Story o)
		{
			long a = trade.getCreatedAt(), b = o.trade.getCreatedAt();
			return a == b ? trade.getId().compareTo(o.trade.getId()) > 0 : a > b;
		}

		/** The times of the fills it has from the other one's record, since they were joined. */
		private Set<Long> gotFrom(Story o)
		{
			Set<Long> out = new HashSet<>();
			for (Sight s : sights)
			{
				if (s.first >= 0 && o.sights.stream().anyMatch(v -> v.at == s.at && v.units == s.units && v.gp == s.gp && v.first >= 0 && v.first <= s.first))
				{
					out.add(s.at);
				}
			}
			return out;
		}

		/** What {@code o} saw can't be of this order, whatever the clocks say. */
		private boolean rulesOut(Story o)
		{
			for (long[] w : watched)
			{
				// while this PC watched it fill, nobody else was logged in
				if (o.watched.stream().anyMatch(v -> v[0] < w[1] && w[0] < v[1]) || o.sights.stream().anyMatch(s -> s.units > w[0] && s.units < w[1]))
				{
					return true;
				}
			}
			return end != null && o.units > units || sights.stream().anyMatch(s -> o.sights.stream().anyMatch(v -> v.units == s.units
				&& (v.gpMax < s.gp || s.gpMax < v.gp) || v.units > s.units && v.gpMax < s.gp));
		}

		/** How long after this PC saw it further along, or its end, the other one saw it before that: 0 when it didn't. */
		private long goesBack(Story o)
		{
			long most = 0;
			for (Sight v : o.sights)
			{
				if (end != null && (o.end == null || v.units != units))
				{
					most = Math.max(most, v.at - end);
				}
				else if (collected != null)
				{
					most = Math.max(most, v.at - collected);
				}
				for (Sight s : sights)
				{
					if (s.units > v.units)
					{
						most = Math.max(most, v.at - s.at);
					}
				}
			}
			return most;
		}

		/**
		 * A login found exactly the units and gp that the other PC had last seen. That both know its end tells nothing: whole orders are
		 * alike, and it could have been placed again.
		 */
		private boolean foundAsLeft(Story o)
		{
			return sights.stream().anyMatch(s -> s.found && s.units > 0 && !(end != null && o.end != null && s.units == units)
				&& o.sights.stream().anyMatch(v -> v.units == s.units && v.gp == s.gp));
		}
	}

	private static Verdict compare(Story x, Story y)
	{
		// (somebody marked a copy afterwards on a PC that didn't know that it is one, or the player took his answer back)
		Set<Long> ofY = x.gotFrom(y), ofX = y.gotFrom(x);
		if (ofY.isEmpty() && ofX.isEmpty())
		{
			return compared(x, y);
		}
		// fills just alike were in the record that they begin; or else in the one that was made later
		boolean xBegins = ofX.contains(x.fills.get(0).getAtMax()), yBegins = ofY.contains(y.fills.get(0).getAtMax());
		if (xBegins != yBegins ? xBegins : x.madeAfter(y))
		{
			ofY.removeAll(ofX);
		}
		else
		{
			ofX.removeAll(ofY);
		}
		return compared(ofY.isEmpty() ? x : new Story(x.trade, x.fills, ofY), ofX.isEmpty() ? y : new Story(y.trade, y.fills, ofX));
	}

	private static Verdict compared(Story x, Story y)
	{
		if (x.rulesOut(y) || y.rulesOut(x) || y.since >= x.goneAt || x.since >= y.goneAt)
		{
			return Verdict.TWO;
		}
		long yBack = x.goesBack(y), xBack = y.goesBack(x), back = Math.max(xBack, yBack);
		if (back > ANY_CLOCK_MS)
		{
			return Verdict.TWO;
		}
		boolean inOrder = back <= CLOCKS_MS && !(x.over && yBack > 0) && !(y.over && xBack > 0);
		if (x.foundAsLeft(y) || y.foundAsLeft(x))
		{
			// (a 1.x file can be weeks old, and without the listed price more orders look like this one)
			return inOrder && SameOrder.hasPrice(x.trade) && SameOrder.hasPrice(y.trade) && !(x.of1x() && y.of1x()) ? Verdict.ONE : Verdict.UNSURE;
		}
		return inOrder ? Verdict.UNSURE : Verdict.TWO;
	}

	/**
	 * Whether it is too early to ask about two that can be one order: one has no listed price, or both were running in a 1.x file, and nobody
	 * saw one of them end yet. An answer given while the order runs says what is in the slot, on PCs that go on with it under either id.
	 */
	public static boolean asksLater(Order a, Order b)
	{
		return (!SameOrder.hasPrice(a.trade) || !SameOrder.hasPrice(b.trade) || a.of1x() && b.of1x()) && !SameOrder.ended(a.trade) && !SameOrder.ended(b.trade);
	}

	/** An order as far as it is known: a record, with those that are copies of it. */
	public static final class Order
	{
		public final TradeRecord trade;
		private List<FillRecord> fills;
		/** So many of its first fills are of the order before it. */
		private int later;
		/** Built when they are asked for: most orders are never compared. */
		private List<Story> stories;

		/** @param fills by number, not empty */
		public Order(TradeRecord trade, List<FillRecord> fills)
		{
			this.trade = trade;
			this.fills = fills;
		}

		private List<Story> stories()
		{
			if (stories == null)
			{
				stories = new ArrayList<>();
				stories.add(new Story(trade, fills, Collections.emptySet()));
			}
			return stories;
		}

		private boolean of1x()
		{
			return fills.get(0).getQuality() == Quality.LEGACY;
		}

		/** What was seen of it: by number. */
		public List<FillRecord> fills()
		{
			return fills;
		}

		/** The first {@code n} fills are of the order before it, which its PC took it for: a login found it with as many units, or more. */
		private void beganAsAnother(int n)
		{
			long qty = 0, spent = 0;
			for (FillRecord f : fills.subList(0, n))
			{
				qty += f.getQty();
				spent += f.getSpent();
			}
			List<FillRecord> own = new ArrayList<>(fills.subList(n, fills.size()));
			FillRecord f = own.get(0);
			if (f.getQuality() == Quality.LIVE)
			{
				own.add(0, f.toBuilder().qty(qty).spent(spent).atMax(f.getAtMin()).quality(Quality.OFFLINE).build());
			}
			else
			{
				own.set(0, f.toBuilder().qty(qty + f.getQty()).spent(spent + f.getSpent()).atMin(f.getAtMax()).build());
			}
			fills = own;
		}

		private int beginsLike(Order o)
		{
			int n = 0;
			while (n < fills.size() && n < o.fills.size() && fills.get(n).getAtMax() == o.fills.get(n).getAtMax()
				&& fills.get(n).getQty() == o.fills.get(n).getQty() && fills.get(n).getSpent() == o.fills.get(n).getSpent())
			{
				n++;
			}
			return n;
		}

		/** The other record is a copy of this one. */
		public void isAlso(Order copy)
		{
			stories().addAll(copy.stories());
		}

		private long since()
		{
			return stories().stream().mapToLong(s -> s.since).min().getAsLong();
		}

		private long until()
		{
			return stories().stream().mapToLong(s -> s.until).max().getAsLong();
		}

		private long last()
		{
			return stories().stream().mapToLong(s -> s.last).max().getAsLong();
		}

		/** At its first sight: it can have been there for long. */
		private boolean foundWhole()
		{
			return stories().stream().anyMatch(s -> s.end != null && s.fills.size() == 1 && s.fills.get(0).getQuality() != Quality.LIVE);
		}

		private boolean seenBetween(long from, long to)
		{
			return stories().stream().anyMatch(s -> s.sights.stream().anyMatch(v -> v.units > 0 && v.at > from && v.at < to));
		}

		private Verdict with(Order o)
		{
			Verdict out = Verdict.UNSURE;
			for (Story x : stories())
			{
				for (Story y : o.stories())
				{
					Verdict v = compare(x, y);
					if (v == Verdict.TWO)
					{
						return v;
					}
					out = v == Verdict.ONE ? v : out;
				}
			}
			return out;
		}
	}

	/**
	 * Two orders that came under one id have the first units both ({@code TwoUnderOneId}): what both PCs knew of the first order, until it
	 * ended on one of them and the other one took the next for it. The site keeps the fills it has, so they stay in the record of the later
	 * order too, and it would seem to have been there before it was placed. From here on they are of the earlier one.
	 *
	 * @param orders of an item, before anything is asked about them
	 */
	public static void withoutTheOneBefore(Collection<Order> orders)
	{
		Map<Long, List<Order>> begins = new LinkedHashMap<>();
		orders.forEach(o -> begins.computeIfAbsent(o.fills.get(0).getAtMax(), k -> new ArrayList<>()).add(o));
		for (List<Order> l : begins.values())
		{
			for (Order o : l)
			{
				int most = 0;
				for (Order z : l)
				{
					int n = SameOrder.alike(o.trade, z.trade) && (isMadeFrom(o, z) || isMadeFrom(z, o)) ? o.beginsLike(z) : 0;
					if (n > most && n < o.fills.size() && (n == z.fills.size() || z.fills.get(n).getAtMax() < o.fills.get(n).getAtMax()))
					{
						most = n;
					}
				}
				o.later = most;
			}
			l.stream().filter(o -> o.later > 0).forEach(o -> o.beganAsAnother(o.later));
		}
	}

	private static boolean isMadeFrom(Order o, Order z)
	{
		return o.trade.getId().startsWith(z.trade.getId() + "."); // (FillCoalescer.anotherId)
	}

	/**
	 * The pairs that needn't be two orders by what is known of when each was there: who buys the same all year has thousands of them, and
	 * most are over long before the next one begins. The rest is {@link Verdict#TWO}.
	 *
	 * @param alike by when they were created
	 * @return of each order, the places of the later ones it has to be compared with, in order
	 */
	public static List<int[]> near(List<Order> alike)
	{
		int n = alike.size();
		long[] since = new long[n], start = new long[n], last = new long[n], units = new long[n];
		List<Integer> order = new ArrayList<>(n);
		for (int i = 0; i < n; i++)
		{
			Order o = alike.get(i);
			since[i] = o.since();
			start[i] = o.foundWhole() ? o.stories().stream().mapToLong(s -> s.sights.get(0).at).min().getAsLong() : since[i];
			last[i] = o.stories().stream().anyMatch(s -> !s.over) ? Long.MAX_VALUE : o.last() + ANY_CLOCK_MS;
			units[i] = o.stories().stream().mapToLong(s -> s.fills.get(0).getAtMax()).min().getAsLong();
			order.add(i);
		}
		// one that was found whole can have been there for ever, and one that nobody saw end can be there still: until another one like it
		// was seen in the slot
		order.sort(Comparator.comparingLong(i -> units[i]));
		long[] byUnits = new long[n], begun = new long[n + 1], ends = new long[n + 1];
		begun[0] = Long.MIN_VALUE;
		ends[n] = Long.MAX_VALUE;
		for (int i = 0; i < n; i++)
		{
			byUnits[i] = units[order.get(i)];
			begun[i + 1] = Math.max(begun[i], start[order.get(i)]);
		}
		for (int i = n - 1; i >= 0; i--)
		{
			ends[i] = Math.min(ends[i + 1], last[order.get(i)]);
		}
		long[] from = new long[n], to = new long[n];
		for (int i = 0; i < n; i++)
		{
			from[i] = Math.max(start[i], begun[before(byUnits, since[i] - BETWEEN_MS)]);
			to[i] = Math.min(last[i], ends[before(byUnits, since[i] + BETWEEN_MS + 1)]);
		}
		order.sort(Comparator.comparingLong(i -> from[i]));
		List<List<Integer>> later = new ArrayList<>(n);
		for (int i = 0; i < n; i++)
		{
			later.add(new ArrayList<>());
		}
		for (int i = 0; i < n; i++)
		{
			int a = order.get(i);
			for (int k = i + 1; k < n && from[order.get(k)] <= last[a]; k++)
			{
				int b = order.get(k);
				if (start[b] <= to[a] && from[a] <= last[b] && start[a] <= to[b])
				{
					later.get(Math.min(a, b)).add(Math.max(a, b));
				}
			}
		}
		List<int[]> out = new ArrayList<>(n);
		later.forEach(l -> out.add(l.stream().mapToInt(i -> i).sorted().toArray()));
		return out;
	}

	/** How many of the times, in order, are before {@code at}. */
	private static int before(long[] times, long at)
	{
		int from = 0, to = times.length;
		while (from < to)
		{
			int mid = (from + to) >>> 1;
			if (times[mid] < at)
			{
				from = mid + 1;
			}
			else
			{
				to = mid;
			}
		}
		return from;
	}

	/** Whether a copy can still be one, now that more is known of both. {@code firstFills} can have the copy's among them. */
	public static boolean stillOne(TradeRecord first, List<FillRecord> firstFills, TradeRecord copy, List<FillRecord> copyFills)
	{
		if (firstFills.isEmpty() || copyFills.isEmpty())
		{
			return true;
		}
		Set<Long> times = new HashSet<>();
		copyFills.forEach(f -> times.add(f.getAtMax()));
		return compared(new Story(first, firstFills, times), new Story(copy, copyFills, Collections.emptySet())) != Verdict.TWO;
	}

	/** The orders of the slots that look different, by what their trades say. */
	public interface Others
	{
		/** Whether one was seen in the slot of {@code t} after {@code from} and before {@code to}. */
		boolean between(TradeRecord t, long from, long to);
	}

	/**
	 * What {@code a} and {@code b} are.
	 *
	 * @param alike every order that looks the same, with these two: another one of them can have been in the slot in between
	 */
	public static Verdict verdict(Order a, Order b, Collection<Order> alike, Others others)
	{
		if (longBefore(a, b) || longBefore(b, a))
		{
			return Verdict.TWO;
		}
		Verdict v = a.with(b);
		if (v == Verdict.TWO)
		{
			return v;
		}
		long from = Math.min(a.since(), b.since()) + BETWEEN_MS, to = Math.max(a.until(), b.until()) - BETWEEN_MS;
		if (from < to && others.between(a.trade, from, to))
		{
			return Verdict.TWO;
		}
		for (Order z : alike)
		{
			if (z != a && z != b && z.seenBetween(from, to) && (z.with(a) == Verdict.TWO || z.with(b) == Verdict.TWO))
			{
				return Verdict.TWO;
			}
		}
		return v;
	}

	/** (Who buys the same all year has hundreds of them: most needn't be compared.) */
	private static boolean longBefore(Order a, Order b)
	{
		return a.trade.getState() != TradeState.ACTIVE && b.since() - a.last() > ANY_CLOCK_MS && !b.foundWhole();
	}

	/**
	 * The orders that look alike, two or more of each: same slot, item, side, size and listed price, by when they were created. One without
	 * a slot looks like none. One that was running in a 1.x file, without a price, is with all that it can be ({@link SameOrder#alike}).
	 */
	public static List<List<Order>> alike(Collection<Order> orders)
	{
		Map<List<Object>, List<Order>> out = new LinkedHashMap<>();
		List<Order> noPrice = new ArrayList<>();
		for (Order o : orders)
		{
			TradeRecord t = o.trade;
			if (SameOrder.alike(t, t))
			{
				boolean known = SameOrder.hasPrice(t);
				out.computeIfAbsent(Arrays.asList(t.getSlot(), t.getItemId(), t.isBuy(), t.getTotalQty(), known ? t.getOfferPrice() : null),
					k -> new ArrayList<>()).add(o);
				if (!known)
				{
					noPrice.add(o);
				}
			}
		}
		List<List<Order>> lists = new ArrayList<>(out.values());
		for (List<Order> l : lists)
		{
			TradeRecord t = l.get(0).trade;
			if (SameOrder.hasPrice(t))
			{
				noPrice.stream().filter(o -> SameOrder.alike(o.trade, t)).forEach(l::add);
			}
		}
		lists.removeIf(l -> l.size() < 2);
		lists.forEach(l -> l.sort(Comparator.comparingLong((Order o) -> o.trade.getCreatedAt()).thenComparing(o -> o.trade.getId())));
		return lists;
	}
}
