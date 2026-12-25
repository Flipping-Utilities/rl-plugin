package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.Refs;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The choices made on units of a copy ({@link SameOrders}), on the same units of the trade that has them now. A choice keeps its id, and
 * is dated right after the version it replaces: a later edit, made by a PC that doesn't know yet, still wins, and moves again. One whose
 * units are in several fills now is a choice for each ({@code <id>.s1}, {@code <id>.s2}...).
 */
final class MovedChoices
{
	private static final String PART = ".s";

	/** Units {@code [from, to)} of a fill or a lot. */
	private static final class Units
	{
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

	private static int compare(Choice a, Choice b)
	{
		return Edits.compare(a.d, a.line.getArrivedAt(), a.d.getId(), b.d, b.line.getArrivedAt(), b.d.getId());
	}

	/**
	 * Moves them.
	 *
	 * @param own the account's journal
	 * @return the new versions, by journal. What follows from the place of another choice comes before that one, down to the parts of one
	 * choice: when only the first lines get written, the next look finds the rest.
	 */
	Map<String, List<StoredRecord>> move(String own)
	{
		Set<String> about = new HashSet<>();
		for (Choice c : new ArrayList<>(choices.values()))
		{
			if (move(c, false) && c.d.getRef() != null)
			{
				about.add(c.d.getId());
			}
		}
		// (a lot of a transfer can be transferred on)
		for (int before = 0; lots.size() > before; )
		{
			before = lots.size();
			for (Choice c : new ArrayList<>(choices.values()))
			{
				c.moved = c.moved || move(c, true);
			}
		}
		for (String id : about)
		{
			lastWord(choices.get(id));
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
	private String of(String trade)
	{
		String id = trade;
		for (int i = 0; i < 16; i++)
		{
			SameOrders.Order o = orders.get(id);
			if (o == null || o.trade.copyOf() == null)
			{
				return id;
			}
			id = o.trade.copyOf();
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
		long at = 0;
		for (StoredRecord s : copy.fills.headMap(Refs.seq(ref)).values())
		{
			at += ((FillRecord) s.getRecord()).getQty();
		}
		List<Units> all = new ArrayList<>();
		first.fills().forEach(f -> all.add(new Units(f.ref(), 0, f.getQty())));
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

	/** Whether the choice was about something that is elsewhere now. */
	private boolean move(Choice c, boolean ofLots)
	{
		DecisionRecord d = c.d;
		DecisionRecord.DecisionRecordBuilder b = d.toBuilder();
		boolean any = false;
		if (!ofLots && d.getTradeId() != null && !of(d.getTradeId()).equals(d.getTradeId()))
		{
			b.tradeId(of(d.getTradeId()));
			any = true;
		}
		String key = ofLots || d.getKey() == null ? d.getKey() : key(d.getKey());
		if (key != null && !key.equals(d.getKey()))
		{
			b.key(key);
			any = true;
		}
		List<List<String>> refs = new ArrayList<>();
		boolean picked = false;
		for (String ref : d.getRefs())
		{
			List<Units> units = now(ref, ofLots);
			List<String> to = new ArrayList<>();
			if (units == null)
			{
				to.add(ref);
			}
			else
			{
				units.forEach(u -> to.add(u.ref));
				picked = true;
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
		List<Units> units = d.getRef() == null || d.getFrom() == null || d.getTo() == null ? null : now(d.getRef(), d.getFrom(), d.getTo(), ofLots);
		if (units == null)
		{
			if (any)
			{
				choose(c, b.modifiedAt(Edits.changedAt(d) + 1).build(), c.line);
			}
			return any;
		}
		List<long[]> parts = new ArrayList<>();
		long at = 0;
		for (Units u : units)
		{
			parts.add(new long[]{at, at + u.size()});
			at += u.size();
		}
		place(c, b.modifiedAt(Edits.changedAt(d) + 1).build(), parts, units);
		return true;
	}

	/** Parts of the choice's range (from its start), and the units each is about: they are {@code d} now. */
	private void place(Choice c, DecisionRecord d, List<long[]> parts, List<Units> units)
	{
		if (units.size() == 1 && units.get(0).ref.equals(c.d.getRef()) && units.get(0).from == c.d.getFrom() && units.get(0).to == c.d.getTo())
		{
			return; // it is there already
		}
		long before = Edits.changedAt(c.d);
		StoredRecord line = c.line;
		List<Units> in = new ArrayList<>(), left = new ArrayList<>();
		for (int i = 0; i < units.size(); i++)
		{
			Units u = units.get(i);
			String id = part(d.getId(), i);
			DecisionRecord part = Edits.part(d, parts.get(i)[0], parts.get(i)[1]).toBuilder().id(id).ref(u.ref).from(u.from).to(u.to).build();
			Choice p = i == 0 ? c : choices.computeIfAbsent(id, k -> new Choice(c.journal));
			choose(p, part, line);
			in.add(new Units(Refs.movement(id + ".in"), 0, u.size()));
			left.add(new Units(Refs.movement(id + ".out"), 0, u.size()));
		}
		if (units.size() > 1 && d.getOp() == DecisionOp.TRANSFER)
		{
			lots.put(Refs.movement(d.getId() + ".in"), in);
			lots.put(Refs.movement(d.getId() + ".out"), left);
		}
		if (units.size() > 1 && d.getTree() != null)
		{
			for (long[] part : parts)
			{
				made(Edits.part(d, part[0], part[1]).getTree(), part[0]);
			}
		}
		for (int i = units.size(); choices.containsKey(part(d.getId(), i)); i++)
		{
			// the version of the choice before this one was in more parts
			Choice old = choices.get(part(d.getId(), i));
			if (old.d.isActive() && Edits.changedAt(old.d) < before)
			{
				choose(old, old.d.toBuilder().revertedAt(before).modifiedAt(Edits.changedAt(d)).build(), old.line);
			}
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

	private static String part(String id, int i)
	{
		return i == 0 ? id : (id.length() > 56 ? id.substring(0, 40) + Long.toHexString(SameOrders.idHash(id)) : id) + PART + i;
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

	/**
	 * Units were written off, or went to another account, on both copies: the edit that came last counts. The other is only about what
	 * that one leaves of its units, or taken back.
	 */
	private void lastWord(Choice c)
	{
		for (Choice x : new ArrayList<>(choices.values()))
		{
			if (x == c || !takesUnits(x.d) || !takesUnits(c.d) || !x.d.getRef().equals(c.d.getRef()) || x.d.getFrom() >= c.d.getTo()
				|| c.d.getFrom() >= x.d.getTo())
			{
				continue;
			}
			Choice last = compare(x, c) > 0 ? x : c, other = last == x ? c : x;
			long from = other.d.getFrom(), to = other.d.getTo(), at = Edits.changedAt(other.d) + 1;
			List<long[]> parts = new ArrayList<>();
			List<Units> units = new ArrayList<>();
			for (long[] r : new long[][]{{from, last.d.getFrom()}, {last.d.getTo(), to}})
			{
				if (r[0] < r[1])
				{
					parts.add(new long[]{r[0] - from, r[1] - from});
					units.add(new Units(other.d.getRef(), r[0], r[1]));
				}
			}
			DecisionRecord d = other.d.toBuilder().modifiedAt(at).build();
			if (units.isEmpty())
			{
				choose(other, d.toBuilder().revertedAt(at).build(), other.line);
			}
			else
			{
				place(other, d, parts, units);
			}
		}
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
