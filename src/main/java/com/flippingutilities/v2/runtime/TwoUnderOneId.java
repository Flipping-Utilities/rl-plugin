package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.RecordedTwice;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.SameOrder;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Two orders under one id: both PCs knew an open one, one of them was offline when it ended and the same was placed again, and the other one
 * took the new one for it. The site has the fills of the PC that came first; the other PC's are an order of their own then, or its units would
 * be gone (docs/v2/sync.md, "One order, two PCs"). When one order explains what both saw, it stays one.
 */
final class TwoUnderOneId
{
	private static final String TRADE = "t", FILLS = "f", ARRIVED = "ar";

	/** The order's lines as this PC had them, before the site's fills came. */
	private TradeRecord own;
	private boolean local;
	private final TreeMap<Integer, JournalEntry> fills = new TreeMap<>();

	void line(JournalEntry s)
	{
		if (s.getRecord() instanceof TradeRecord)
		{
			if (own == null || !s.isRemote() || !local)
			{
				own = (TradeRecord) s.getRecord();
				local |= !s.isRemote();
			}
		}
		else if (s.getRecord() instanceof FillRecord)
		{
			fills.putIfAbsent(((FillRecord) s.getRecord()).getSeq(), s);
		}
	}

	/** Kept until every line of the site is here. */
	void save(JsonObject in)
	{
		if (own == null || !SameOrder.alike(own, own))
		{
			return;
		}
		in.addProperty(TRADE, RecordCodec.encode(own));
		JsonArray lines = new JsonArray(), arrived = new JsonArray();
		fills.values().forEach(s ->
		{
			lines.add(RecordCodec.encode(s.getRecord()));
			arrived.add(s.getArrivedAt());
		});
		in.add(FILLS, lines);
		in.add(ARRIVED, arrived);
	}

	private static boolean exact(Iterable<FillRecord> fills)
	{
		for (FillRecord f : fills)
		{
			if (f.getQuality() == Quality.LEGACY || f.getExtra() != null)
			{
				return false; // (made up of what 1.x or an estimate knew)
			}
		}
		return true;
	}

	/** This PC's order under an id of its own, or null: it is the same order as the site's. */
	static String otherId(JsonObject saved, List<JournalEntry> lines)
	{
		if (!saved.has(TRADE))
		{
			return null;
		}
		TradeRecord own = (TradeRecord) RecordCodec.decode(saved.get(TRADE).getAsString());
		TreeMap<Integer, FillRecord> mine = fills(saved), site = new TreeMap<>();
		TradeRecord theirs = own; // (this PC's line can be the site's by now: the order's fills are the other one's)
		for (JournalEntry s : lines)
		{
			if (s.getRecord() instanceof FillRecord)
			{
				site.putIfAbsent(((FillRecord) s.getRecord()).getSeq(), (FillRecord) s.getRecord());
			}
			else if (s.isRemote())
			{
				theirs = (TradeRecord) s.getRecord();
			}
		}
		withoutMine(site, mine);
		if (mine.isEmpty())
		{
			return null;
		}
		long last = mine.lastEntry().getValue().getAtMax();
		TradeRecord seen = withWhatWaits(own, mine, LateUnits.waiting(saved));
		if (site.isEmpty() || !SameOrder.alike(own, theirs) || !exact(mine.values()) || !exact(site.values())
			|| RecordedTwice.stillOne(seen, new ArrayList<>(mine.values()), upTo(theirs, site, theirs != own), new ArrayList<>(site.values())))
		{
			return null;
		}
		// (what the site has isn't the same any more when this is looked at again after a kill: the id is, and it is written once)
		return FillCoalescer.anotherId(own.getId(), last);
	}

	/** Adds what another client recorded since: it can tell the two orders apart. The order as it was seen last. */
	private static TradeRecord withWhatWaits(TradeRecord own, TreeMap<Integer, FillRecord> mine, List<AccountStore.Append> waiting)
	{
		TradeRecord out = own;
		for (AccountStore.Append x : waiting)
		{
			long units = mine.values().stream().mapToLong(FillRecord::getQty).sum(), spent = mine.values().stream().mapToLong(FillRecord::getSpent).sum();
			if (x.getRecord() instanceof TradeRecord)
			{
				TradeRecord t = (TradeRecord) x.getRecord();
				out = t.getFilledQty() < units ? out : t;
			}
			else if (x.getRecord() instanceof FillRecord && out.getFilledQty() > units)
			{
				int seq = mine.lastKey() + 1;
				mine.put(seq, ((FillRecord) x.getRecord()).toBuilder().seq(seq).qty(out.getFilledQty() - units).spent(Math.max(0, out.getSpent() - spent)).build());
			}
		}
		return out;
	}

	private static TreeMap<Integer, FillRecord> fills(JsonObject saved)
	{
		TreeMap<Integer, FillRecord> out = new TreeMap<>();
		saved.getAsJsonArray(FILLS).forEach(e ->
		{
			FillRecord f = (FillRecord) RecordCodec.decode(e.getAsString());
			out.put(f.getSeq(), f);
		});
		return out;
	}

	/**
	 * The other PC's fill can arrive between this PC's pull and its push: the site refuses that number, and takes this PC's later ones. Those
	 * say nothing of what the other PC saw.
	 */
	private static void withoutMine(TreeMap<Integer, FillRecord> site, TreeMap<Integer, FillRecord> mine)
	{
		boolean apart = false;
		for (Map.Entry<Integer, FillRecord> f : mine.entrySet())
		{
			boolean same = f.getValue().equals(site.get(f.getKey()));
			apart |= !same;
			if (apart && same)
			{
				site.remove(f.getKey());
			}
		}
	}

	/** The order as these fills say, where its line doesn't know of them, or is of the other order. */
	private static TradeRecord upTo(TradeRecord t, TreeMap<Integer, FillRecord> fills, boolean its)
	{
		long qty = fills.values().stream().mapToLong(FillRecord::getQty).sum(), spent = fills.values().stream().mapToLong(FillRecord::getSpent).sum();
		if (its)
		{
			return qty <= t.getFilledQty() ? t : t.toBuilder().filledQty(qty).spent(spent).build();
		}
		// (open: the PC that plays it knows better, and the next login ends it)
		return t.toBuilder().filledQty(qty).spent(spent).state(qty == t.getTotalQty() ? TradeState.COMPLETE : TradeState.ACTIVE)
			.updatedAt(fills.lastEntry().getValue().getAtMax()).extra(null).build();
	}

	/**
	 * What to write: the order under its own id with the units it had here, the choices this PC made about them, and what the site knows of
	 * the other one.
	 *
	 * @param lines what the journal has of the trade under its first id
	 * @param decisions of the item, every line
	 */
	static List<StoredRecord> split(JsonObject saved, String id, List<JournalEntry> lines, List<JournalEntry> decisions, long now)
	{
		TradeRecord own = (TradeRecord) RecordCodec.decode(saved.get(TRADE).getAsString());
		TreeMap<Integer, FillRecord> mine = fills(saved);
		JournalEntry theirs = null, last = null;
		TreeMap<Integer, FillRecord> site = new TreeMap<>();
		for (JournalEntry s : lines)
		{
			if (s.getRecord() instanceof FillRecord)
			{
				site.putIfAbsent(((FillRecord) s.getRecord()).getSeq(), (FillRecord) s.getRecord());
				continue;
			}
			theirs = s.isRemote() ? s : theirs;
			last = last == null || s.getArrivedAt() >= last.getArrivedAt() ? s : last;
		}
		List<StoredRecord> out = new ArrayList<>();
		int[] items = {own.getItemId()};
		// what both had is from before one of them ended: the later order is the one whose own units came later
		Set<Long> both = new HashSet<>();
		site.values().forEach(f -> both.add(f.getAtMax()));
		long since = mine.values().stream().filter(f -> !both.contains(f.getAtMax())).mapToLong(FillRecord::getAtMax).min().orElse(own.getCreatedAt());
		Set<Long> had = new HashSet<>();
		mine.values().forEach(f -> had.add(f.getAtMax()));
		boolean later = site.values().stream().filter(f -> !had.contains(f.getAtMax())).anyMatch(f -> f.getAtMax() < since);
		TradeRecord t = upTo(own, mine, true).toBuilder().id(id).createdAt(later ? since : own.getCreatedAt())
			.ticksToFirstFill(later ? null : own.getTicksToFirstFill()).build();
		JsonArray arrived = saved.getAsJsonArray(ARRIVED);
		out.add(StoredRecord.of(arrived.get(arrived.size() - 1).getAsLong(), items, t));
		int n = 0;
		Map<Integer, FillRecord> under = under(id, mine, site, later);
		for (int seq : mine.keySet())
		{
			long at = arrived.get(n++).getAsLong();
			if (under.containsKey(seq))
			{
				out.add(StoredRecord.of(at, items, under.get(seq)));
			}
		}
		if (last != theirs)
		{
			out.add(StoredRecord.of(Math.max(now, last.getArrivedAt()), items, Edits.withMarksOf(
				theirs == null ? upTo(own, site, false) : upTo((TradeRecord) theirs.getRecord(), site, true), (TradeRecord) last.getRecord())));
		}
		Map<String, JournalEntry> choices = new HashMap<>();
		decisions.forEach(s -> choices.merge(((DecisionRecord) s.getRecord()).getId(), s, (a, b) -> Edits.changedAt((DecisionRecord) b.getRecord())
			>= Edits.changedAt((DecisionRecord) a.getRecord()) ? b : a));
		choices.values().stream().filter(s -> !s.isRemote()).sorted(java.util.Comparator.comparingLong(JournalEntry::getPosition)).forEach(s ->
		{
			DecisionRecord d = (DecisionRecord) s.getRecord();
			DecisionRecord.DecisionRecordBuilder b = d.toBuilder().ref(moved(d.getRef(), own.getId(), mine, site, under)).clearRefs();
			d.getRefs().forEach(ref -> b.addRef(moved(ref, own.getId(), mine, site, under)));
			DecisionRecord to = b.build();
			if (!java.util.Objects.equals(d.getRef(), to.getRef()) && d.getFrom() != null && d.getTo() != null)
			{
				int seq = Refs.seq(d.getRef());
				long more = under.get(seq).getQty() - mine.get(seq).getQty(); // (they come first)
				to = to.toBuilder().from(d.getFrom() + more).to(d.getTo() + more).build();
			}
			if (!to.equals(d))
			{
				out.add(StoredRecord.of(Math.max(now, s.getArrivedAt()), s.getItems(), to.toBuilder().modifiedAt(Edits.changedAt(d) + 1).build()));
			}
		});
		return out;
	}

	/**
	 * This PC's fills under the order's own id, by the number they had. Of the later order: what both PCs had seen was of the one before it,
	 * and the units it had by then were there when a login found it.
	 */
	private static Map<Integer, FillRecord> under(String id, TreeMap<Integer, FillRecord> mine, TreeMap<Integer, FillRecord> site, boolean later)
	{
		Map<Integer, FillRecord> out = new HashMap<>();
		long qty = 0, spent = 0;
		int seq = 0;
		FillRecord before = null;
		for (FillRecord f : mine.values())
		{
			FillRecord g = f;
			if (later && f.equals(site.get(f.getSeq())))
			{
				qty += f.getQty();
				spent += f.getSpent();
				before = f;
				continue;
			}
			if (qty > 0)
			{
				// (it was placed after the other one's end)
				long since = site.lastEntry().getValue().getAtMax();
				if (f.getQuality() == Quality.LIVE)
				{
					out.put(before.getSeq(), before.toBuilder().tradeId(id).seq(seq++).qty(qty).spent(spent).quality(Quality.OFFLINE)
						.atMin(Math.min(Math.max(since, before.getAtMax()), f.getAtMin())).atMax(f.getAtMin()).build());
				}
				else
				{
					g = f.toBuilder().qty(qty + f.getQty()).spent(spent + f.getSpent()).atMin(Math.min(Math.max(since, f.getAtMin()), f.getAtMax()))
						.build();
				}
				qty = 0;
			}
			out.put(f.getSeq(), g.toBuilder().tradeId(id).seq(seq++).build());
		}
		return out;
	}

	/** Units this PC saw, and the site doesn't have. */
	private static String moved(String ref, String from, TreeMap<Integer, FillRecord> mine, TreeMap<Integer, FillRecord> site,
		Map<Integer, FillRecord> under)
	{
		if (ref == null || !Refs.isFill(ref) || !Refs.id(ref).equals(from))
		{
			return ref;
		}
		int seq = Refs.seq(ref);
		FillRecord f = mine.get(seq);
		return f == null || f.equals(site.get(seq)) ? ref : under.get(seq).ref();
	}
}
