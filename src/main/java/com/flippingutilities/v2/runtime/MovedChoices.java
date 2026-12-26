package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.unresolved.Det;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The choices made on units of a copy ({@link SameOrders}), on the same units of the trade that has them now. A choice keeps its id, and
 * is dated right after the version it replaces: a later edit, made by a PC that doesn't know yet, still wins, and moves again. One whose
 * units are in several fills now is a choice for each: the first part keeps the id, another is {@code <id>.s<n>}, from the {@code n}-th unit
 * of the choice on.
 */
final class MovedChoices
{
	private static final String PART = ".s";

	/** Units {@code [from, to)} of a fill or a lot. */
	private static final class Units
	{
		/** Null: they aren't in this lot any more. */
		final String ref;
		final long from;
		final long to;

		Units(String ref, long from, long to)
		{
			this.ref = ref;
			this.from = from;
			this.to = to;
		}

		long size()
		{
			return to - from;
		}
	}

	/** The last version of a choice, and the journal that has it. */
	private static final class Choice
	{
		final String journal;
		DecisionRecord d;
		StoredRecord line;
		/** It is where its units are, also when that changed. */
		boolean moved;

		Choice(String journal)
		{
			this.journal = journal;
		}
	}

	private final Map<String, SameOrders.Order> orders;
	private final Map<String, Choice> choices = new LinkedHashMap<>();
	/** The lots of transfers and recipes that are several now, and where their units are. */
	private final Map<String, List<Units>> lots = new HashMap<>();

	/** The units that recipes of 1.x took of a copy, by where they are ({@link #notClosed}). */
	private final Map<String, List<Units>> made = new HashMap<>();

	/** Those that changed, the last change last. */
	private final Set<Choice> changed = new LinkedHashSet<>();

	MovedChoices(Map<String, SameOrders.Order> orders)
	{
		this.orders = orders;
	}

	void line(String journal, StoredRecord s)
	{
		if (!(s.getRecord() instanceof DecisionRecord))
		{
			return;
		}
		DecisionRecord d = (DecisionRecord) s.getRecord();
		Choice c = choices.computeIfAbsent(d.getId(), k -> new Choice(journal));
		if (c.d == null || Edits.compare(c.d, c.line.getArrivedAt(), d.getId(), d, s.getArrivedAt(), d.getId()) <= 0)
		{
			c.d = d;
			c.line = s;
		}
	}

	/** The last "delete" or "bring back" of a trade that is in force, or null. */
	DecisionRecord lastToggle(String trade)
	{
		Choice last = null;
		for (Choice c : choices.values())
		{
			if (c.d.isActive() && trade.equals(c.d.getTradeId()) && (c.d.getOp() == DecisionOp.DELETE_TRADE || c.d.getOp() == DecisionOp.INCLUDE_TRADE)
				&& (last == null || compare(last, c) < 0))
			{
				last = c;
			}
		}
		return last == null ? null : last.d;
	}

	/** Records the player said are of one order: the deleted one, and the one that counts. While that answer is in force. */
	Map<String, String> oneOrder()
	{
		Map<String, String> out = new TreeMap<>();
		for (Choice c : choices.values())
		{
			List<String> two = c.d.isActive() && c.d.getOp() == DecisionOp.DELETE_TRADE && c.d == lastToggle(c.d.getTradeId()) ? twoOrders(c.d.getKey())
				: Collections.emptyList();
			if (two.size() == 2 && two.contains(c.d.getTradeId()))
			{
				out.put(c.d.getTradeId(), two.get(two.get(0).equals(c.d.getTradeId()) ? 1 : 0));
			}
		}
		return out;
	}

	/** The player said that these are two orders. */
	boolean saidTwo(TradeRecord a, TradeRecord b)
	{
		return choices.values().stream().anyMatch(c -> c.d.isActive() && c.d.getType() == DecisionType.DISMISS && isAbout(c.d.getKey(), a.getId(), b.getId()));
	}

	private boolean isAbout(String key, String a, String b)
	{
		List<String> two = twoOrders(key);
		return two.size() == 2 && (of(two.get(0)).equals(a) && of(two.get(1)).equals(b) || of(two.get(0)).equals(b) && of(two.get(1)).equals(a));
	}

	/** The trades that the question about an order counted twice is about ({@code SuggestionRecord.key}). */
	static List<String> twoOrders(String key)
	{
		return key == null || !key.startsWith(Det.BROKEN + ":") ? Collections.emptyList()
			: java.util.Arrays.asList(key.substring(key.indexOf(':', key.indexOf(':') + 1) + 1).split("\\+"));
	}

	/** The answers that deleted this trade don't fit any more: more is known of it. Two PCs can each have given one. */
	void takeBack(String trade)
	{
		for (Choice c : new ArrayList<>(choices.values()))
		{
			if (c.d.isActive() && c.d.getOp() == DecisionOp.DELETE_TRADE && trade.equals(c.d.getTradeId()) && twoOrders(c.d.getKey()).contains(trade))
			{
				long at = Edits.changedAt(c.d) + 1;
				choose(c, c.d.toBuilder().revertedAt(at).modifiedAt(at).build(), c.line);
			}
		}
	}

	/**
	 * The player said that two records are one order, and the one that this deleted is the one that counts after all ({@link SameOrders}). A
	 * "delete" from before that, made where nobody had heard of it, was about the few units that record had: it mustn't take the whole order
	 * with it. It can come later than the answer.
	 */
	void withoutOlderDeletes()
	{
		for (Choice answer : new ArrayList<>(choices.values()))
		{
			String trade = answer.d.getTradeId();
			List<String> two = answer.d.isActive() || answer.d.getOp() != DecisionOp.DELETE_TRADE ? Collections.emptyList() : twoOrders(answer.d.getKey());
			if (two.size() != 2 || !two.contains(trade) || !trade.equals(countsAs(two.get(two.get(0).equals(trade) ? 1 : 0))))
			{
				continue;
			}
			for (Choice c : new ArrayList<>(choices.values()))
			{
				if (c.d.isActive() && c.d.getOp() == DecisionOp.DELETE_TRADE && trade.equals(c.d.getTradeId())
					&& Edits.changedAt(c.d) <= Edits.changedAt(answer.d))
				{
					long at = Edits.changedAt(c.d) + 1;
					choose(c, c.d.toBuilder().revertedAt(at).modifiedAt(at).build(), c.line);
				}
			}
		}
	}

	private String countsAs(String trade)
	{
		SameOrders.Order o = orders.get(trade);
		return o == null ? null : o.countsAs;
	}

	boolean deleted(TradeRecord t)
	{
		DecisionRecord last = lastToggle(t.getId());
		return last == null ? t.isDeleted() : last.getOp() == DecisionOp.DELETE_TRADE;
	}

	/** Whether the player made such a choice about some of these units, and it is in force. Named by where they were, or by where they are. */
	boolean said(DecisionOp op, Leg l)
	{
		return choices.values().stream().anyMatch(c -> c.d.getOrigin() != Origin.MIGRATION
			&& (isOn(c.d, op, l) || now(l).stream().anyMatch(n -> isOn(c.d, op, n))));
	}

	/**
	 * Adds the units that a choice of the player's writes off or moves, those of which one says already that they are 1.x's old stock, or
	 * said so until it was taken back, and those the player still has.
	 */
	void addTaken(Map<String, List<long[]>> units)
	{
		choices.values().stream().filter(c -> c.d.getOrigin() != Origin.MIGRATION && takesUnits(c.d)
			|| Edits.standsForOne(c.d) && c.d.getOp() == DecisionOp.WRITEOFF || isHeld(c.d))
			.flatMap(c -> now(Leg.of(at(c.d), c.d.getFrom(), c.d.getTo())).stream())
			.forEach(l -> units.computeIfAbsent(l.getRef(), k -> new ArrayList<>()).add(new long[]{l.getFrom(), l.getTo()}));
	}

	/** What the player still has of old stock ({@link Edits#isStillHeld}). */
	private static boolean isHeld(DecisionRecord d)
	{
		return d.isActive() && Edits.isStillHeld(d);
	}

	/** What the units of a choice are of. That the player still has some says so in its refs. */
	private static String at(DecisionRecord d)
	{
		return Edits.isStillHeld(d) ? d.getRefs().get(0) : d.getRef();
	}

	private static DecisionRecord at(DecisionRecord d, Units u)
	{
		DecisionRecord.DecisionRecordBuilder b = d.toBuilder().from(u.from).to(u.to);
		return (Edits.isStillHeld(d) ? b.clearRefs().addRef(u.ref) : b.ref(u.ref)).build();
	}

	/**
	 * Both PCs' upgrades asked what the player still had, and the later one closed units that the earlier answer was about: the later answer is
	 * about the whole order as well. It names the last units of that PC's record, so the same six aren't there twice.
	 *
	 * @param of     a trade that an upgrade closed units of
	 * @param closed these units, by where they are
	 */
	void heldAsSaidLater(String of, List<Leg> closed)
	{
		long said = choices.values().stream().filter(c -> isHeld(c.d) && of.equals(Refs.id(at(c.d)))).mapToLong(c -> c.d.getMadeAt()).max().orElse(-1);
		for (Choice c : said < 0 ? Collections.<Choice>emptyList() : new ArrayList<>(choices.values()))
		{
			if (isHeld(c.d) && !of.equals(Refs.id(at(c.d))) && c.d.getMadeAt() <= said && now(Leg.of(at(c.d), c.d.getFrom(), c.d.getTo())).stream()
				.anyMatch(l -> closed.stream().anyMatch(x -> x.getRef().equals(l.getRef()) && x.getFrom() < l.getTo() && l.getFrom() < x.getTo())))
			{
				long at = Edits.changedAt(c.d) + 1;
				choose(c, c.d.toBuilder().revertedAt(at).modifiedAt(at).build(), c.line);
			}
		}
	}

	/** Whether what the player still has is said of other units now. */
	boolean heldMoved()
	{
		return changed.stream().anyMatch(c -> Edits.isStillHeld(c.d));
	}

	/** Whether a choice stands for a closing of 1.x that had some of these units, or stood for one until it was taken back. */
	boolean closedAgain(Leg l)
	{
		return choices.values().stream().anyMatch(c -> Edits.standsForOne(c.d) && c.d.getOp() == DecisionOp.WRITEOFF && l.getRef().equals(c.d.getRef())
			&& c.d.getFrom() < l.getTo() && l.getFrom() < c.d.getTo());
	}

	/** These units were made into something: no closing of 1.x's, or of an upgrade, has them any more. */
	void notClosed(Map<String, List<long[]>> units)
	{
		units.forEach((ref, l) -> l.forEach(u -> made.computeIfAbsent(ref, k -> new ArrayList<>()).add(new Units(ref, u[0], u[1]))));
	}

	private static boolean isOn(DecisionRecord d, DecisionOp op, Leg l)
	{
		return d.isActive() && d.getOp() == op && l.getRef().equals(d.getRef()) && d.getFrom() != null && d.getTo() != null
			&& d.getFrom() < l.getTo() && l.getFrom() < d.getTo();
	}

	/**
	 * A choice nobody made yet: one that is there stays as it is, also when it was taken back. What an upgrade chose about the same units goes:
	 * they have one choice.
	 */
	void add(DecisionRecord d, StoredRecord like)
	{
		if (choices.containsKey(d.getId()))
		{
			return;
		}
		for (Choice c : new ArrayList<>(choices.values()))
		{
			if (c.d.getOrigin() == Origin.MIGRATION && isOn(c.d, d.getOp(), Leg.of(d.getRef(), d.getFrom(), d.getTo())))
			{
				long at = Edits.changedAt(c.d) + 1;
				choose(c, c.d.toBuilder().revertedAt(at).modifiedAt(at).build(), c.line);
			}
		}
		Choice c = new Choice(d.getAccount());
		choices.put(d.getId(), c);
		choose(c, d, like);
	}

	/** Where these units are now. */
	List<Leg> now(Leg l)
	{
		return legs(l, now(l.getRef(), l.getFrom(), l.getTo(), false));
	}

	/** The same for units of a copy. @param copy, first the fills of each, by number */
	static List<Leg> now(Leg l, List<FillRecord> copy, List<FillRecord> first)
	{
		return legs(l, now(Refs.seq(l.getRef()), l.getFrom(), l.getTo(), copy, first));
	}

	private static List<Leg> legs(Leg l, List<Units> now)
	{
		return now == null ? Collections.singletonList(l)
			: now.stream().map(u -> Leg.of(u.ref, u.from, u.to)).collect(java.util.stream.Collectors.toList());
	}

	boolean anyChanged()
	{
		return !changed.isEmpty();
	}

	private static int compare(Choice a, Choice b)
	{
		return Edits.compare(a.d, a.line.getArrivedAt(), a.d.getId(), b.d, b.line.getArrivedAt(), b.d.getId());
	}

	/**
	 * Moves them.
	 *
	 * @param own the account's journal
	 * @return the new versions, by journal. What follows from the place of another choice comes before that one, and the parts of a choice
	 * before the choice itself: when only the first lines get written, the next look finds the rest.
	 */
	Map<String, List<StoredRecord>> move(String own)
	{
		List<Place> places = new ArrayList<>();
		for (Choice c : new ArrayList<>(choices.values()))
		{
			Place p = place(c, false);
			if (p != null)
			{
				if (p.units != null)
				{
					olderParts(c);
				}
				places.add(p);
			}
		}
		lastWord(places);
		places.forEach(this::write);
		// (a lot of a transfer can be transferred on)
		for (int before = 0; lots.size() > before; )
		{
			before = lots.size();
			for (Choice c : new ArrayList<>(choices.values()))
			{
				Place p = c.moved ? null : place(c, true);
				if (p != null)
				{
					c.moved = true;
					write(p);
				}
			}
		}
		Map<String, List<StoredRecord>> out = new LinkedHashMap<>();
		List<StoredRecord> last = new ArrayList<>();
		for (Choice c : changed)
		{
			(c.journal.equals(own) ? last : out.computeIfAbsent(c.journal, k -> new ArrayList<>())).add(c.line);
		}
		out.put(own, last);
		out.values().forEach(Collections::reverse);
		return out;
	}

	// ------------------------------------------------------------------ where the units are

	/** The trade that has the units of this one: itself, unless it is a copy. */
	String of(String trade)
	{
		String id = trade;
		for (int i = 0; i < 16; i++)
		{
			SameOrders.Order o = orders.get(id);
			if (o == null || o.countsAs == null)
			{
				return id;
			}
			id = o.countsAs;
		}
		return trade;
	}

	/** Where units of a copy's fill are, or of a lot that is several. Null: where they were, or not known yet. */
	private List<Units> now(String ref, long from, long to, boolean ofLots)
	{
		if (ofLots || !Refs.isFill(ref))
		{
			return ofLots && lots.containsKey(ref) ? cut(lots.get(ref), from, to) : null;
		}
		SameOrders.Order copy = orders.get(Refs.id(ref)), first = orders.get(of(Refs.id(ref)));
		if (copy == null || first == null || first == copy || !copy.fills.containsKey(Refs.seq(ref)))
		{
			return null;
		}
		return now(Refs.seq(ref), from, to, copy.fills(), first.fills());
	}

	/** Units of a copy's fill by their place in the order: where the first one has them. */
	private static List<Units> now(int seq, long from, long to, List<FillRecord> copy, List<FillRecord> first)
	{
		long at = copy.stream().filter(f -> f.getSeq() < seq).mapToLong(FillRecord::getQty).sum();
		List<Units> all = new ArrayList<>();
		first.forEach(f -> all.add(new Units(f.ref(), 0, f.getQty())));
		return cut(all, at + from, at + to);
	}

	/** The units from the {@code from}-th to the {@code to}-th of these; null when there aren't as many. */
	private static List<Units> cut(List<Units> all, long from, long to)
	{
		List<Units> out = new ArrayList<>();
		long at = 0, got = 0;
		for (Units u : all)
		{
			long a = Math.max(from, at), b = Math.min(to, at + u.size());
			if (a < b)
			{
				out.add(new Units(u.ref, u.from + a - at, u.from + b - at));
				got += b - a;
			}
			at += u.size();
		}
		return got > 0 && got == to - from ? out : null;
	}

	/** {@link #now} for every unit of a source. */
	private List<Units> now(String ref, boolean ofLots)
	{
		if (ofLots)
		{
			return lots.get(ref);
		}
		SameOrders.Order o = Refs.isFill(ref) ? orders.get(Refs.id(ref)) : null;
		StoredRecord f = o == null ? null : o.fills.get(Refs.seq(ref));
		return f == null ? null : now(ref, 0, ((FillRecord) f.getRecord()).getQty(), false);
	}

	// ------------------------------------------------------------------ one choice

	/** Where a choice goes. */
	private static final class Place
	{
		final Choice choice;
		/** What it says now, where its units aren't looked at. */
		final DecisionRecord d;
		/** Something else than its units changed. */
		final boolean any;
		/** The units it is about, by their place in its range; null: where they were. */
		TreeMap<Long, Units> units;
		/** None of them are left for it: where the first ones are. */
		Units gone;

		Place(Choice choice, DecisionRecord d, boolean any)
		{
			this.choice = choice;
			this.d = d;
			this.any = any;
		}
	}

	/** Null: it isn't about anything that is elsewhere now. */
	private Place place(Choice c, boolean ofLots)
	{
		DecisionRecord d = c.d;
		DecisionRecord.DecisionRecordBuilder b = d.toBuilder();
		boolean any = false;
		// (the answer that says which of two records counts stays where it is)
		boolean names = !ofLots && !(d.getOp() == DecisionOp.DELETE_TRADE && twoOrders(d.getKey()).contains(d.getTradeId()));
		if (names && d.getTradeId() != null && !of(d.getTradeId()).equals(d.getTradeId()))
		{
			b.tradeId(of(d.getTradeId()));
			any = true;
		}
		String key = names && d.getKey() != null ? key(d.getKey()) : d.getKey();
		if (key != null && !key.equals(d.getKey()))
		{
			b.key(key);
			any = true;
		}
		List<List<String>> refs = new ArrayList<>();
		boolean picked = false;
		for (String ref : Edits.isStillHeld(d) ? Collections.<String>emptyList() : d.getRefs())
		{
			List<Units> units = now(ref, ofLots);
			List<String> to = new ArrayList<>();
			if (units != null)
			{
				units.stream().filter(u -> u.ref != null).forEach(u -> to.add(u.ref));
			}
			picked |= !to.isEmpty();
			if (to.isEmpty())
			{
				to.add(ref);
			}
			refs.add(to);
		}
		if (picked)
		{
			b.clearRefs();
			refs.forEach(to -> to.forEach(b::addRef));
			b.tree(d.getTree() == null ? null : legs(d.getTree(), refs));
			any = true;
		}
		List<Units> units = at(d) == null || d.getFrom() == null || d.getTo() == null ? null : now(at(d), d.getFrom(), d.getTo(), ofLots);
		if (units == null && !any)
		{
			return null;
		}
		Place p = new Place(c, b.build(), any);
		if (units != null)
		{
			p.units = new TreeMap<>();
			long at = 0;
			for (Units u : units)
			{
				if (u.ref != null)
				{
					p.units.put(at, u);
				}
				at += u.size();
			}
			if (p.units.isEmpty())
			{
				return null; // the lot has none of them any more
			}
		}
		return p;
	}

	/**
	 * An edit of a choice that is in parts, by a PC that didn't know: the parts were made of the version before it.
	 */
	private void olderParts(Choice c)
	{
		long edited = Edits.changedAt(c.d);
		String prefix = partOf(c.d.getId(), "");
		for (Choice p : new ArrayList<>(choices.values()))
		{
			// (one that is on the copy too goes with it)
			if (p != c && p.d.getId().startsWith(prefix) && p.d.isActive() && Edits.changedAt(p.d) < edited && now(at(p.d), false) == null)
			{
				choose(p, p.d.toBuilder().revertedAt(edited).modifiedAt(edited).build(), p.line);
			}
		}
	}

	/**
	 * Units were written off, or went to another account, on both copies: of each unit, the edit that came last counts. An older one is
	 * only about what the later ones leave of its units, or taken back. The upgrade's word about old stock yields to 1.x's recipes too, and to
	 * what the player still has. That one yields to the recipes only.
	 */
	private void lastWord(List<Place> places)
	{
		Set<String> together = new HashSet<>();
		for (SameOrders.Order o : orders.values())
		{
			SameOrders.Order first = o.countsAs == null ? null : orders.get(of(o.trade.getId()));
			if (first != null && first != o)
			{
				first.fills().forEach(f -> together.add(f.ref()));
			}
		}
		Map<Choice, Place> of = new HashMap<>();
		places.forEach(p -> of.put(p.choice, p));
		List<Choice> all = new ArrayList<>();
		for (Choice c : choices.values())
		{
			if ((takesUnits(c.d) || isHeld(c.d)) && (of.containsKey(c) && of.get(c).units != null || together.contains(at(c.d))))
			{
				all.add(c);
			}
		}
		all.sort((x, y) -> isHeld(x.d) != isHeld(y.d) ? Boolean.compare(isHeld(y.d), isHeld(x.d)) : compare(y, x));
		Map<String, List<Units>> held = new HashMap<>();
		Map<String, List<Units>> taken = new HashMap<>();
		for (Choice c : all)
		{
			Place p = of.get(c);
			TreeMap<Long, Units> had = new TreeMap<>(), left = new TreeMap<>();
			if (p != null && p.units != null)
			{
				had.putAll(p.units);
			}
			else
			{
				had.put(0L, new Units(at(c.d), c.d.getFrom(), c.d.getTo()));
			}
			had.forEach((at, u) ->
			{
				long from = u.from;
				List<Units> gone = new ArrayList<>(isHeld(c.d) ? Collections.emptyList() : taken.getOrDefault(u.ref, Collections.emptyList()));
				boolean closing = c.d.getOp() == DecisionOp.WRITEOFF && (c.d.getOrigin() == Origin.MIGRATION || Edits.standsForOne(c.d));
				if (closing || isHeld(c.d))
				{
					gone.addAll(made.getOrDefault(u.ref, Collections.emptyList()));
				}
				if (closing)
				{
					gone.addAll(held.getOrDefault(u.ref, Collections.emptyList()));
				}
				gone.sort(java.util.Comparator.comparingLong(g -> g.from));
				for (Units g : gone)
				{
					if (g.from > from && from < u.to)
					{
						left.put(at + from - u.from, new Units(u.ref, from, Math.min(g.from, u.to)));
					}
					from = Math.max(from, g.to);
				}
				if (from < u.to)
				{
					left.put(at + from - u.from, new Units(u.ref, from, u.to));
				}
			});
			had.values().forEach(u -> (isHeld(c.d) ? held : taken).computeIfAbsent(u.ref, k -> new ArrayList<>()).add(u));
			if (left.values().stream().mapToLong(Units::size).sum() == had.values().stream().mapToLong(Units::size).sum())
			{
				continue;
			}
			if (p == null)
			{
				p = new Place(c, c.d, false);
				places.add(p);
			}
			p.units = left;
			p.gone = had.firstEntry().getValue();
		}
	}

	/** The choice as it is in its place, and a choice for each other part of it. */
	private void write(Place p)
	{
		Choice c = p.choice;
		long at = Edits.changedAt(c.d) + 1;
		DecisionRecord d = p.d.toBuilder().modifiedAt(at).build();
		StoredRecord line = c.line;
		if (p.units == null)
		{
			choose(c, d, line);
			return;
		}
		long from = d.getFrom(), size = d.getTo() - from;
		if (p.units.isEmpty())
		{
			gone(d, size, Collections.emptyMap());
			nowhere(c, d, p.gone, at, line);
			return;
		}
		Units first = p.units.firstEntry().getValue();
		if (!p.any && p.units.size() == 1 && first.ref.equals(at(d)) && first.from == from && first.to == d.getTo())
		{
			return; // it is there already
		}
		// (a lot is named after its transfer, and what is said about its units goes by their place in it: when the transfer's first units went
		// elsewhere, its lot is another one. Or a second look would move those choices once more)
		boolean whole = d.getOp() != DecisionOp.TRANSFER || p.units.firstKey() == 0;
		if (!whole)
		{
			nowhere(c, d, p.gone == null ? first : p.gone, at, line);
		}
		Map<Long, String> ids = new TreeMap<>();
		p.units.forEach((a, u) ->
		{
			String id = whole && ids.isEmpty() ? d.getId() : partOf(d.getId(), String.valueOf(a));
			ids.put(a, id);
			DecisionRecord part = at(Edits.part(d, a, a + u.size()).toBuilder().id(id).build(), u);
			choose(id.equals(d.getId()) ? c : choices.computeIfAbsent(id, k -> new Choice(c.journal)), part, line);
			if (d.getTree() != null && p.units.size() > 1)
			{
				made(part.getTree(), a);
			}
		});
		if (d.getOp() == DecisionOp.TRANSFER && (p.units.size() > 1 || first.size() < size))
		{
			gone(d, size, p.units.entrySet().stream().collect(java.util.stream.Collectors.toMap(e -> e.getKey(),
				e -> new Units(ids.get(e.getKey()), 0, e.getValue().size()))));
		}
	}

	/** Taken back, where its first units are: a second look leaves it there. */
	private void nowhere(Choice c, DecisionRecord d, Units first, long at, StoredRecord line)
	{
		choose(c, at(Edits.part(d, 0, first.size()), first).toBuilder().revertedAt(at).build(), line);
	}

	/** Where the units of a transfer's lots are: by their place in its range, the choice that moves them. The others are in none. */
	private void gone(DecisionRecord d, long size, Map<Long, Units> parts)
	{
		if (d.getOp() != DecisionOp.TRANSFER)
		{
			return;
		}
		for (String end : new String[]{".in", ".out"})
		{
			List<Units> lot = new ArrayList<>();
			long at = 0;
			for (Map.Entry<Long, Units> e : new TreeMap<>(parts).entrySet())
			{
				if (e.getKey() > at)
				{
					lot.add(new Units(null, 0, e.getKey() - at));
				}
				lot.add(new Units(Refs.movement(e.getValue().ref + end), 0, e.getValue().size()));
				at = e.getKey() + e.getValue().size();
			}
			if (at < size)
			{
				lot.add(new Units(null, 0, size - at));
			}
			lots.put(Refs.movement(d.getId() + end), lot);
		}
	}

	/** The lots a part of a recipe makes: the part that starts at unit {@code a} names them after the whole one's ({@link Edits#part}). */
	private void made(RecipeNode n, long a)
	{
		if (n.getLeftover() != null)
		{
			made(n.getLeftover(), n.getProduced() - n.getQty(), a);
		}
		n.getCoProducts().forEach(co -> made(co.getLot(), co.getQty(), a));
		n.getChildren().forEach(c -> made(c, a));
	}

	private void made(String lot, long qty, long a)
	{
		String end = ".u" + a;
		String whole = a > 0 && lot.endsWith(end) ? lot.substring(0, lot.length() - end.length()) : lot;
		lots.computeIfAbsent(whole, k -> new ArrayList<>()).add(new Units(lot, 0, qty));
	}

	/** The id of a part by where it starts in the choice's range: parts of parts, made later, never get one that is taken. */
	private static String partOf(String id, String at)
	{
		return (id.length() > 56 ? id.substring(0, 40) + Long.toHexString(SameOrders.idHash(id)) : id) + PART + at;
	}

	private void choose(Choice c, DecisionRecord d, StoredRecord like)
	{
		if (c.d != null && Edits.changedAt(c.d) >= Edits.changedAt(d))
		{
			return; // the player changed that part since
		}
		c.d = d;
		c.line = StoredRecord.of(like.getArrivedAt(), like.getItems(), d);
		changed.remove(c);
		changed.add(c);
	}

	private static boolean takesUnits(DecisionRecord d)
	{
		return d.isActive() && (d.getOp() == DecisionOp.WRITEOFF || d.getOp() == DecisionOp.TRANSFER) && d.getRef() != null && d.getFrom() != null
			&& d.getTo() != null;
	}

	private static RecipeNode legs(RecipeNode n, List<List<String>> refs)
	{
		RecipeNode.RecipeNodeBuilder b = n.toBuilder().clearLegs().clearChildren();
		for (int leg : n.getLegs())
		{
			int at = 0;
			for (int i = 0; i < Math.min(leg, refs.size()); i++)
			{
				at += refs.get(i).size();
			}
			for (int i = 0; leg < refs.size() && i < refs.get(leg).size(); i++)
			{
				b.leg(at + i);
			}
		}
		n.getChildren().forEach(c -> b.child(legs(c, refs)));
		return b.build();
	}

	/** {@code SuggestionRecord.key}: a question by the trades it is about. */
	private String key(String key)
	{
		int at = key.indexOf(':', key.indexOf(':') + 1);
		if (at < 0)
		{
			return key;
		}
		List<String> names = new ArrayList<>();
		boolean any = false;
		for (String name : key.substring(at + 1).split("\\+"))
		{
			List<Units> units = Refs.isValid(name) ? now(name, false) : null;
			String to = units == null ? of(name) : units.get(0).ref;
			any |= !to.equals(name);
			if (!names.contains(to))
			{
				names.add(to);
			}
		}
		Collections.sort(names);
		return any ? key.substring(0, at + 1) + String.join("+", names) : key;
	}
}
