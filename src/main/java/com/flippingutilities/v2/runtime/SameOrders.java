package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.RecordedTwice;
import com.flippingutilities.v2.model.SameOrder;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * One GE order that two PCs recorded, each under an id of its own: the second went on with it before the first one's lines reached it
 * ({@link RecordedTwice}). What it would have recorded had it had them is written now (docs/v2/sync.md, "One order, two PCs"):
 * <ul>
 * <li>the first copy stays, and gets the units the second one has beyond it, with their own times, as fills of its own;</li>
 * <li>the second is deleted, and says which trade has its units ({@link TradeRecord#getSameAs});</li>
 * <li>the choices made on the second one's units go to the same units of the first ({@link MovedChoices}).</li>
 * </ul>
 * Everything follows from the last versions of the lines, ids and times too: two PCs that both do it write the same, and doing it again
 * changes nothing. When the second copy grows, is marked or is chosen about later (a PC that didn't know yet), so does the first; and when it
 * turns out to be another order, it counts by itself again.
 *
 * <p>What nobody can tell from what the GE showed stays two records, and the player is asked ("To review"). The answer "one order" deletes the
 * record with fewer units: it is a copy as well, for as long as that answer stands.</p>
 *
 * <p>Holds some items of one account. Ledger thread.</p>
 */
final class SameOrders
{
	/** An order of the account, to know what was in a slot when: few bytes, there can be many. */
	static final class Sight
	{
		final long id;
		final int slot;
		final int itemId;
		final long created;
		final long updated;
		final long over;
		final long total;
		final long lowest;
		final long highest;
		final boolean buy;
		final boolean deleted;
		final boolean copy;
		final boolean filled;

		Sight(TradeRecord t)
		{
			filled = t.getFilledQty() > 0;
			id = idHash(t.getId());
			slot = t.getSlot();
			itemId = t.getItemId();
			created = t.getCreatedAt();
			updated = t.getUpdatedAt();
			over = SameOrder.overAt(t);
			total = t.getTotalQty();
			lowest = SameOrder.lowestPrice(t);
			highest = SameOrder.highestPrice(t);
			buy = t.isBuy();
			copy = t.copyOf() != null;
			deleted = t.isDeleted();
		}

		/** ({@link SameOrder#alike}, in one slot) */
		private boolean alike(int item, boolean buying, long size, long from, long to)
		{
			return itemId == item && buy == buying && total == size && Math.max(lowest, from) <= Math.min(highest, to);
		}

		/** (What {@link RecordedTwice} asks of the trades.) */
		private boolean canBe(Sight next)
		{
			return !deleted && !next.deleted && alike(next.itemId, next.buy, next.total, next.lowest, next.highest);
		}
	}

	private static final Comparator<Sight> IN_ORDER = Comparator.<Sight>comparingLong(s -> s.created).thenComparingLong(s -> s.id);

	/** Every order 2.0 recorded has a slot; none of a 1.x file or of the site does. */
	static boolean hasSlot(TradeRecord t)
	{
		return t.getSlot() != null && t.getSlot() >= 0;
	}

	/** The items with orders that can be one, by what the trades say: which ones are is in their fills. */
	static Set<Integer> suspects(Collection<Sight> sights)
	{
		Set<Integer> out = new HashSet<>();
		for (List<Sight> slot : bySlot(sights).values())
		{
			for (int i = 0; i < slot.size(); i++)
			{
				Sight first = slot.get(i);
				for (int k = i + 1; k < slot.size() && first.over > slot.get(k).created; k++)
				{
					if (first.canBe(slot.get(k)))
					{
						out.add(first.itemId);
					}
				}
			}
		}
		return out;
	}

	/** What was in each slot, in order: also what the player deleted since. */
	private static Map<Integer, List<Sight>> bySlot(Collection<Sight> sights)
	{
		Map<Integer, List<Sight>> slots = new TreeMap<>();
		for (Sight s : sights)
		{
			if (!s.copy && s.filled) // (when one with nothing filled ended can be a guess)
			{
				slots.computeIfAbsent(s.slot, k -> new ArrayList<>()).add(s);
			}
		}
		slots.values().forEach(l -> l.sort(IN_ORDER));
		return slots;
	}

	static long idHash(String id)
	{
		long h = 0xcbf29ce484222325L;
		for (int i = 0; i < id.length(); i++)
		{
			h = (h ^ id.charAt(i)) * 0x100000001b3L;
		}
		return h;
	}

	/** A trade with its fills. */
	static final class Order
	{
		TradeRecord trade;
		private long arrivedAt = Long.MIN_VALUE;
		private long position;
		private int[] items;
		private TradeRecord marks;
		/** The line with the most units: the one that arrived last can be from a PC that knew less. */
		private TradeRecord furthest;
		/** What the last line says. */
		private TradeRecord written;
		/** By number. */
		final TreeMap<Integer, StoredRecord> fills = new TreeMap<>();
		/** What its PC saw of this order. */
		private List<FillRecord> seen = Collections.emptyList();
		/** The trade that has its units: it is a copy of that one. Else null. */
		String countsAs;

		private void line(StoredRecord s)
		{
			TradeRecord t = (TradeRecord) s.getRecord();
			if (marks == null || Edits.markedAt(t) >= Edits.markedAt(marks))
			{
				marks = t;
			}
			if (furthest == null || t.getFilledQty() > furthest.getFilledQty())
			{
				furthest = t;
			}
			if (trade == null || s.getArrivedAt() > arrivedAt || s.getArrivedAt() == arrivedAt && s.getPosition() > position)
			{
				trade = t;
				arrivedAt = s.getArrivedAt();
				position = s.getPosition();
				items = s.getItems();
			}
		}

		/** All lines are there. */
		private void known()
		{
			written = trade;
			if (furthest.getFilledQty() > trade.getFilledQty())
			{
				// (units only grow; an end the last line knows of is one all the same)
				trade = trade.getState() != TradeState.ACTIVE && furthest.getState() == TradeState.ACTIVE ? trade.toBuilder()
					.filledQty(furthest.getFilledQty()).spent(furthest.getSpent()).updatedAt(Math.max(trade.getUpdatedAt(), furthest.getUpdatedAt()))
					.build() : furthest;
			}
			if (!Edits.sameMarks(trade, marks))
			{
				trade = Edits.withMarksOf(trade, marks);
			}
		}

		List<FillRecord> fills()
		{
			List<FillRecord> out = new ArrayList<>(fills.size());
			fills.values().forEach(s -> out.add((FillRecord) s.getRecord()));
			return out;
		}
	}

	private final String account;
	private final long now;
	private final Map<String, Order> orders = new LinkedHashMap<>();
	private final MovedChoices choices;
	private final Copied1x of1x;
	/** Trades and fills to write. */
	private final List<StoredRecord> facts = new ArrayList<>();
	/** Copies found now. */
	private int found;

	SameOrders(String account, long now)
	{
		this.account = account;
		this.now = now;
		this.choices = new MovedChoices(orders);
		this.of1x = new Copied1x(orders, choices);
	}

	/** A line of the account's journal about the items: every one has to come. */
	void line(StoredRecord s)
	{
		if (s.getRecord() instanceof TradeRecord)
		{
			orders.computeIfAbsent(((TradeRecord) s.getRecord()).getId(), k -> new Order()).line(s);
		}
		else if (s.getRecord() instanceof FillRecord)
		{
			FillRecord f = (FillRecord) s.getRecord();
			orders.computeIfAbsent(f.getTradeId(), k -> new Order()).fills.putIfAbsent(f.getSeq(), s);
		}
		else
		{
			choice(account, s);
			of1x.line(s);
		}
	}

	/** Whether what the player still has of old stock is said of other units now. */
	boolean heldMoved()
	{
		return choices.heldMoved();
	}

	/** Items whose lines have to come too, for what 1.x made of these. */
	Set<Integer> itemsOf1x()
	{
		return of1x.items();
	}

	/** A line of a journal that can have choices about the account's units: its own, or a linked account's. */
	void choice(String journal, StoredRecord s)
	{
		choices.line(journal, s);
	}

	/**
	 * Finds the copies, and brings the first ones up to date.
	 *
	 * @param sights every order of the account that was in a slot, of other items too
	 * @return what to write, by journal, in this order: when only the first of it gets written, the next look does the rest
	 */
	Map<String, List<StoredRecord>> merge(Collection<Sight> sights)
	{
		orders.values().removeIf(o -> o.trade == null);
		orders.values().forEach(Order::known);
		orders.values().forEach(o -> o.countsAs = o.trade.copyOf());
		Map<Order, RecordedTwice.Order> saw = new LinkedHashMap<>();
		orders.values().stream().filter(o -> !o.fills.isEmpty()).forEach(o -> saw.put(o, new RecordedTwice.Order(o.trade, o.fills())));
		RecordedTwice.withoutTheOneBefore(saw.values());
		saw.forEach((o, s) -> o.seen = s.fills());
		for (Order copy : orders.values())
		{
			Order first = copy.countsAs == null ? null : orders.get(copy.countsAs);
			if (first != null && SameOrder.alike(first.trade, copy.trade)
				&& !RecordedTwice.stillOne(first.trade, first.seen, copy.trade, copy.seen))
			{
				// its PC didn't know yet, and went on with another order under this id
				write(copy, copy.trade.toBuilder().deleted(false).sameAs(null).modifiedAt(Edits.markedAt(copy.trade) + 1).build());
				copy.countsAs = null;
			}
		}
		choices.oneOrder().forEach((id, other) ->
		{
			Order copy = orders.get(id), first = orders.get(choices.of(other));
			if (copy != null && copy == first)
			{
				choices.takeBack(id); // each was deleted for the other one, on two PCs
			}
			else if (copy != null && first != null && copy.countsAs == null && SameOrder.alike(first.trade, copy.trade))
			{
				if (RecordedTwice.stillOne(first.trade, first.seen, copy.trade, copy.seen))
				{
					if (since(first) > since(copy))
					{
						// (its PC had never played the account: what was sold of the order before that would be without a purchase. For good)
						choices.takeBack(id);
						drop(copy, first);
					}
					else
					{
						copy.countsAs = first.trade.getId();
					}
				}
				else
				{
					choices.takeBack(id);
				}
			}
		});
		choices.withoutOlderDeletes();
		join(sights);
		List<Order> copies = new ArrayList<>(orders.values());
		copies.removeIf(o -> o.countsAs == null);
		// (the earliest first: a PC that doesn't know the later ones yet writes the same fills)
		copies.sort(Comparator.<Order>comparingLong(o -> o.trade.getCreatedAt()).thenComparing(o -> o.trade.getId()));
		for (Order copy : copies)
		{
			Order first = orders.get(choices.of(copy.trade.getId()));
			if (first != null && first != copy)
			{
				addTo(first, copy);
			}
		}
		if (!copies.isEmpty())
		{
			of1x.again();
		}
		Map<String, List<StoredRecord>> out = copies.isEmpty() && !choices.anyChanged() ? new LinkedHashMap<>() : choices.move(account);
		facts.addAll(out.getOrDefault(account, Collections.emptyList()));
		out.put(account, facts);
		out.values().removeIf(List::isEmpty);
		return out;
	}

	/** Finds the records that are of one order. */
	private void join(Collection<Sight> sights)
	{
		Map<String, RecordedTwice.Order> known = new LinkedHashMap<>();
		orders.forEach((id, o) ->
		{
			if (!o.seen.isEmpty())
			{
				known.put(id, new RecordedTwice.Order(o.trade, o.seen));
			}
		});
		for (Order o : orders.values())
		{
			String first = o.countsAs == null ? null : choices.of(o.trade.getId());
			RecordedTwice.Order copy = first == null ? null : known.remove(o.trade.getId());
			if (copy != null && known.containsKey(first))
			{
				known.get(first).isAlso(copy);
			}
		}
		Map<Integer, List<Sight>> slots = bySlot(sights);
		RecordedTwice.Others others = (t, from, to) -> slots.getOrDefault(t.getSlot(), Collections.emptyList()).stream().anyMatch(s ->
			(s.created > from && s.created < to || s.updated > from && s.updated < to)
				&& !s.alike(t.getItemId(), t.isBuy(), t.getTotalQty(), SameOrder.lowestPrice(t), SameOrder.highestPrice(t)));
		RecordedTwice.alike(known.values()).forEach(alike -> join(alike, RecordedTwice.near(alike), others));
	}

	/** @param near of each order, the places of the later ones it can be ({@link RecordedTwice#near}) */
	private void join(List<RecordedTwice.Order> alike, List<int[]> near, RecordedTwice.Others others)
	{
		List<RecordedTwice.Order> left = new ArrayList<>(alike);
		Set<Integer> joined = new HashSet<>();
		for (int i = 0; i < alike.size(); i++)
		{
			int[] later = near.get(i);
			for (int j = 0; j < later.length && !joined.contains(i); j++)
			{
				int k = later[j];
				if (k <= 0 || joined.contains(k))
				{
					continue;
				}
				RecordedTwice.Order a = alike.get(i), b = alike.get(k);
				RecordedTwice.Verdict v = choices.deleted(a.trade) || choices.deleted(b.trade) || choices.saidTwo(a.trade, b.trade)
					? RecordedTwice.Verdict.UNSURE : RecordedTwice.verdict(a, b, left, others);
				if (v != RecordedTwice.Verdict.ONE)
				{
					later[j] = v == RecordedTwice.Verdict.TWO ? 0 : ~k; // (two stay two, whatever comes to light)
					continue;
				}
				drop(orders.get(a.trade.getId()), orders.get(b.trade.getId()));
				a.isAlso(b);
				left.remove(b);
				joined.add(k);
				// what is known of the order now can say more about those that it wasn't sure of
				int first = i;
				for (int h = i; h >= 0; h--)
				{
					int[] of = near.get(h);
					for (int m = 0; m < of.length; m++)
					{
						if (of[m] < 0 && (h == i || of[m] == ~i))
						{
							of[m] = ~of[m];
							first = h;
						}
					}
				}
				i = first - 1;
				break;
			}
		}
	}

	/** From when on it can have had its first units. */
	private static long since(Order o)
	{
		return o.fills.isEmpty() ? o.trade.getCreatedAt() : ((FillRecord) o.fills.firstEntry().getValue().getRecord()).getAtMin();
	}

	/** {@code second} is a copy of {@code first} from now on. */
	private void drop(Order first, Order second)
	{
		TradeRecord a = first.trade, b = second.trade;
		if (Edits.markedAt(b) > Edits.markedAt(a) && !Edits.sameMarks(a, b))
		{
			// the last word about the order, whichever copy it was said of
			write(first, Edits.withMarksOf(a, b));
		}
		write(second, b.toBuilder().deleted(true).sameAs(a.getId()).modifiedAt(Math.max(Edits.markedAt(a), Edits.markedAt(b)) + 1).build());
		second.countsAs = a.getId();
		found++;
	}

	/** The first copy says what both do. */
	private void addTo(Order first, Order copy)
	{
		TradeRecord a = first.trade, b = copy.trade;
		long had = 0, paid = 0, since = Long.MIN_VALUE;
		for (FillRecord f : first.fills())
		{
			had += f.getQty();
			paid += f.getSpent();
			since = Math.max(since, f.getAtMax());
		}
		List<StoredRecord> more = new ArrayList<>();
		int seq = first.fills.isEmpty() ? 0 : first.fills.lastKey() + 1;
		long upTo = 0, cost = 0;
		for (StoredRecord s : copy.fills.values())
		{
			FillRecord f = (FillRecord) s.getRecord();
			upTo += f.getQty();
			cost += f.getSpent();
			if (upTo <= had)
			{
				continue;
			}
			// (what the GE said the order had cost by then, without what the first copy has of it)
			long spent = Math.max(0, cost - paid);
			FillRecord g = f.toBuilder().tradeId(a.getId()).seq(seq++).qty(upTo - had).spent(spent)
				.atMin(Math.max(f.getAtMin(), Math.min(since, f.getAtMax()))).build();
			paid += spent;
			had = upTo;
			more.add(StoredRecord.of(s.getArrivedAt(), s.getItems(), g));
		}
		// the end one of them saw; else whoever looked last (the login that recorded the second one can have ended the first)
		TradeRecord end = SameOrder.ended(a) ? a : SameOrder.ended(b) || b.getUpdatedAt() > a.getUpdatedAt()
			|| b.getUpdatedAt() == a.getUpdatedAt() && SameOrder.guessed(a) ? b : a;
		TradeRecord t = a.toBuilder().filledQty(Math.max(a.getFilledQty(), b.getFilledQty())).spent(Math.max(paid, a.getSpent()))
			.offerPrice(SameOrder.hasPrice(a) ? a.getOfferPrice() : b.getOfferPrice()).state(end.getState()).updatedAt(Math.max(a.getUpdatedAt(), b.getUpdatedAt()))
			.extra(end == b ? withGuess(a.getExtra(), SameOrder.guessed(b)) : a.getExtra()).build();
		if (SameOrder.ended(t) && SameOrder.collectedAt(t) == null && SameOrder.collectedAt(b) != null)
		{
			t = SameOrder.collected(t, SameOrder.collectedAt(b));
		}
		if (!t.equals(first.written))
		{
			write(first, t);
		}
		for (StoredRecord s : more)
		{
			first.fills.put(((FillRecord) s.getRecord()).getSeq(), s);
			facts.add(s);
		}
	}

	@SuppressWarnings("deprecation")
	private static String withGuess(String extra, boolean guessed)
	{
		JsonObject o = extra == null ? new JsonObject() : new JsonParser().parse(extra).getAsJsonObject();
		if (o.has(SameOrder.UNOBSERVED) == guessed)
		{
			return extra;
		}
		o.remove(SameOrder.UNOBSERVED);
		if (guessed)
		{
			o.addProperty(SameOrder.UNOBSERVED, 1);
		}
		return o.size() == 0 ? null : o.toString();
	}

	private void write(Order o, TradeRecord t)
	{
		o.trade = t;
		o.written = t;
		// (after the line the order goes by now)
		o.arrivedAt = Math.max(now, o.arrivedAt);
		facts.add(StoredRecord.of(o.arrivedAt, o.items, t));
	}

	int found()
	{
		return found;
	}
}
