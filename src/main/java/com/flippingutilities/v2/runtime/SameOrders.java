package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.SameOrder;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * One GE order that two PCs recorded, each under an id of its own: the second went on with it before the first one's lines reached it
 * ({@link SameOrder#recordedTwice}). What it would have recorded had it had them is written now (docs/v2/sync.md, "One order, two PCs"):
 * <ul>
 * <li>the first copy stays, and gets the units the second one has beyond it, with their own times, as fills of its own;</li>
 * <li>the second is deleted, and says which trade has its units ({@link TradeRecord#getSameAs});</li>
 * <li>the choices made on the second one's units go to the same units of the first ({@link MovedChoices}).</li>
 * </ul>
 * Everything follows from the last versions of the lines, ids and times too: two PCs that both do it write the same, and doing it again
 * changes nothing. When the second copy grows, is marked or is chosen about later (a PC that didn't know yet), so does the first.
 *
 * <p>Holds some items of one account. Ledger thread.</p>
 */
final class SameOrders
{
	/** An order of the account, to know which one followed which in a slot: few bytes, there can be many. */
	static final class Sight
	{
		final long id;
		final int slot;
		final int itemId;
		final long created;
		final long over;
		final long total;
		final long price;
		final boolean buy;
		/** It counts by itself: neither deleted nor a copy. */
		final boolean counts;
		final boolean copy;

		Sight(TradeRecord t)
		{
			id = idHash(t.getId());
			slot = t.getSlot();
			itemId = t.getItemId();
			created = t.getCreatedAt();
			over = SameOrder.overAt(t);
			total = t.getTotalQty();
			price = t.getOfferPrice() == null ? 0 : t.getOfferPrice();
			buy = t.isBuy();
			copy = t.copyOf() != null;
			counts = !t.isDeleted();
		}

		/** (What {@link SameOrder#recordedTwice} asks of the trades.) */
		private boolean canBe(Sight next)
		{
			return itemId == next.itemId && buy == next.buy && total == next.total && price > 0 && price == next.price
				&& over > next.created;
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
		for (List<Sight> slot : bySlot(sights))
		{
			for (int i = 1; i < slot.size(); i++)
			{
				if (slot.get(i - 1).canBe(slot.get(i)))
				{
					out.add(slot.get(i).itemId);
				}
			}
		}
		return out;
	}

	private static Collection<List<Sight>> bySlot(Collection<Sight> sights)
	{
		Map<Integer, List<Sight>> slots = new TreeMap<>();
		for (Sight s : sights)
		{
			if (s.counts)
			{
				slots.computeIfAbsent(s.slot, k -> new ArrayList<>()).add(s);
			}
		}
		slots.values().forEach(l -> l.sort(IN_ORDER));
		return slots.values();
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
		/** By number. */
		final TreeMap<Integer, StoredRecord> fills = new TreeMap<>();

		private void line(StoredRecord s)
		{
			TradeRecord t = (TradeRecord) s.getRecord();
			if (marks == null || Edits.markedAt(t) >= Edits.markedAt(marks))
			{
				marks = t;
			}
			if (trade == null || s.getArrivedAt() > arrivedAt || s.getArrivedAt() == arrivedAt && s.getPosition() > position)
			{
				trade = t;
				arrivedAt = s.getArrivedAt();
				position = s.getPosition();
				items = s.getItems();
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
	/** Trades and fills to write. */
	private final List<StoredRecord> facts = new ArrayList<>();
	/** Copies found now. */
	private int found;

	SameOrders(String account, long now)
	{
		this.account = account;
		this.now = now;
		this.choices = new MovedChoices(orders);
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
		}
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
		for (Order o : orders.values())
		{
			if (!Edits.sameMarks(o.trade, o.marks))
			{
				o.trade = Edits.withMarksOf(o.trade, o.marks);
			}
		}
		Map<Long, Order> byHash = new HashMap<>();
		orders.forEach((id, o) -> byHash.put(idHash(id), o));
		for (List<Sight> slot : bySlot(sights))
		{
			for (int i = 1; i < slot.size(); i++)
			{
				Order first = byHash.get(slot.get(i - 1).id), second = byHash.get(slot.get(i).id);
				if (first != null && second != null && !deleted(first.trade) && !deleted(second.trade)
					&& SameOrder.recordedTwice(first.trade, first.fills(), second.trade, second.fills()))
				{
					drop(first, second);
					slot.remove(i--);
				}
			}
		}
		List<Order> copies = new ArrayList<>(orders.values());
		copies.removeIf(o -> o.trade.copyOf() == null);
		// (the latest first: a copy of a copy adds to that one before that one's units go on)
		copies.sort(Comparator.<Order>comparingLong(o -> -o.trade.getCreatedAt()).thenComparing(o -> o.trade.getId()));
		for (Order copy : copies)
		{
			Order first = orders.get(copy.trade.copyOf());
			if (first != null && first != copy)
			{
				addTo(first, copy);
			}
		}
		Map<String, List<StoredRecord>> out = copies.isEmpty() ? new LinkedHashMap<>() : choices.move(account);
		facts.addAll(out.getOrDefault(account, Collections.emptyList()));
		out.put(account, facts);
		out.values().removeIf(List::isEmpty);
		return out;
	}

	private boolean deleted(TradeRecord t)
	{
		DecisionRecord last = choices.lastToggle(t.getId());
		return last == null ? t.isDeleted() : last.getOp() == DecisionOp.DELETE_TRADE;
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
			.state(end.getState()).updatedAt(Math.max(a.getUpdatedAt(), b.getUpdatedAt()))
			.extra(end == b ? withGuess(a.getExtra(), SameOrder.guessed(b)) : a.getExtra()).build();
		if (!t.equals(a))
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
		// (after the line the order goes by now)
		o.arrivedAt = Math.max(now, o.arrivedAt);
		facts.add(StoredRecord.of(o.arrivedAt, o.items, t));
	}

	int found()
	{
		return found;
	}
}
