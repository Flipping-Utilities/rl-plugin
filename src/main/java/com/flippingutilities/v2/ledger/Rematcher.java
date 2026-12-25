package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.MovementKind;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.TxKind;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;

/**
 * Recalculation ({@link #rematch}): every non-legacy transaction of the affected books from an order key on is
 * released, lots are restored to their state at that key, decisions' explicit units are reserved first and the events
 * are replayed in time order through the {@link Matcher} (reservations, then causal FIFO). Decisions, reverts,
 * policies, rules and late data within the auto window all go through this one path, so undo restores exactly and a
 * rematch equals the time-ordered replay. A group change rebuilds the books of the accounts it moves
 * ({@link #regroup}).
 */
final class Rematcher
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final LedgerState state;
	private final LotIndex lots;
	private final Sources sources;
	private final DecisionIndex decisionIndex;
	private final Policies policies;
	private final Transactions txs;
	private final Matcher matcher;
	final RecipeMatcher recipes;
	private final LegacyFreeze legacy;
	/** Tests: restores every source of a recalculated book, also those already as they should be, to compare. */
	boolean restoreAll;

	Rematcher(LedgerState state, LotIndex lots, Sources sources, DecisionIndex decisionIndex, Policies policies,
		Transactions txs, Matcher matcher, RecipeMatcher recipes, LegacyFreeze legacy)
	{
		this.state = state;
		this.lots = lots;
		this.sources = sources;
		this.decisionIndex = decisionIndex;
		this.policies = policies;
		this.txs = txs;
		this.matcher = matcher;
		this.recipes = recipes;
		this.legacy = legacy;
	}

	/**
	 * Recalculates the books from an order key on (time-ordered replay with reservations), then journals only the
	 * difference. The books touched by released transactions are pulled in, and the start moves back until every
	 * released transaction is re-made by the replay.
	 */
	void rematch(Collection<Book> seed, OKey from)
	{
		for (Book b : seed)
		{
			if (!b.hydrated)
			{
				throw new IllegalStateException("recalculation on a book seeded from derived state: " + b);
			}
		}
		state.stats.rematches++;
		Set<Book> bs = new LinkedHashSet<>(seed);
		OKey t0 = from;
		Reservations reservations = new Reservations(state, sources, decisionIndex, recipes);
		Set<Tx> touched;
		while (true)
		{
			touched = new LinkedHashSet<>();
			for (Book b : bs)
			{
				for (Tx t : b.txs)
				{
					if (!t.isLegacy() && t.latest().compareTo(t0) >= 0)
					{
						touched.add(t);
					}
				}
			}
			// decisions replayed from t0 need their reserved units back
			for (DecisionRecord d : reservations.replayed(bs, t0).values())
			{
				for (Seg g : reservations.of(d))
				{
					for (Seg cur : g.src.segs)
					{
						if (cur.owner != null && cur.to > g.from && cur.from < g.to && !cur.owner.isLegacy())
						{
							touched.add(cur.owner);
						}
					}
				}
			}
			// cascade: consumers of crafted lots whose producer is released
			boolean grew = true;
			while (grew)
			{
				grew = false;
				for (Tx t : new ArrayList<>(touched))
				{
					for (Src p : t.produces)
					{
						for (Seg g : p.segs)
						{
							if (g.owner != null && g.owner != t && !g.owner.isLegacy() && touched.add(g.owner))
							{
								grew = true;
							}
						}
					}
				}
			}
			boolean changed = false;
			for (Map.Entry<Src, Set<Book>> w : state.wanting.entrySet())
			{
				Src sale = w.getKey();
				if (!sale.usable || state.srcs.get(sale.ref) != sale || (bs.contains(sale.book) && sale.key.compareTo(t0) >= 0)
					|| !comesFree(w.getValue(), sale.key, bs, t0, touched))
				{
					continue;
				}
				changed = true;
				t0 = OKey.min(t0, sale.key);
				bs.add(sale.book);
				for (DecisionRecord d : decisionIndex.targeting(sale.ref))
				{
					bs.addAll(decisionBooks(d));
				}
			}
			for (Tx t : touched)
			{
				if (t.eventKey.compareTo(t0) < 0)
				{
					t0 = t.eventKey;
					changed = true;
				}
				for (Tx.L l : Transactions.legs(t))
				{
					if (bs.add(l.src.book))
					{
						changed = true;
					}
				}
			}
			// in journal order; a book a decision brings in adds its own later decisions to the pass
			NavigableMap<Integer, DecisionRecord> pending = reservations.replayed(bs, t0);
			for (Map.Entry<Integer, DecisionRecord> e = pending.firstEntry(); e != null; e = pending.higherEntry(e.getKey()))
			{
				if (reservations.of(e.getValue()).isEmpty())
				{
					continue;
				}
				for (Book b : decisionBooks(e.getValue()))
				{
					if (bs.add(b))
					{
						changed = true;
						pending.putAll(reservations.replayed(Collections.singleton(b), t0));
					}
				}
			}
			if (!changed)
			{
				break;
			}
		}
		final OKey start = t0;
		state.changed(bs, start);
		if (state.undo != null)
		{
			state.undo.save(bs);
		}
		for (Tx t : touched)
		{
			release(t, start);
		}
		rebuildLots(bs, start);
		reserve(reservations.made(), bs, start);
		replay(bs, start);
		clearReservations();
		for (Book b : bs)
		{
			recomputeLastOutflow(b);
			if (b.lateFrom != null && b.lateFrom.compareTo(start) >= 0)
			{
				b.lateFrom = null;
				b.lateAnchors.clear();
			}
		}
	}

	/** Whether a recalculation can leave units of one of these books to a sale: it replays the book from before it, or releases a lot it could use. */
	private static boolean comesFree(Set<Book> books, OKey sale, Set<Book> bs, OKey from, Set<Tx> released)
	{
		if (Collections.disjoint(books, bs))
		{
			return false;
		}
		if (from.compareTo(sale) <= 0)
		{
			return true;
		}
		for (Tx t : released)
		{
			for (Tx.L l : t.in)
			{
				if (books.contains(l.src.book) && l.src.key.compareTo(sale) < 0)
				{
					return true;
				}
			}
		}
		return false;
	}

	private void release(Tx t, OKey start)
	{
		if (!t.active)
		{
			return;
		}
		Tx.L sale = Ledger.PV_SHORT.equals(t.provenance) && !t.out.isEmpty() ? t.out.get(0) : null;
		String shortOf = t.shortOf;
		String pv = t.provenance;
		txs.deactivate(t);
		if (sale != null && sale.src.key.compareTo(start) < 0 && state.srcs.get(sale.src.ref) == sale.src)
		{
			// the closure of an older short is undone: the short is open again until the replay closes it
			DecisionRecord d = shortOf == null ? null : state.decisions.get(shortOf);
			matcher.awaiting(sale.src, sale.from, sale.to, shortOf, d == null ? pv : "decision:" + shortOf);
		}
	}

	/** Whether a decision's effect is re-made by a replay of {@code bs} from {@code from}. */
	private boolean replayedFrom(DecisionRecord d, OKey from, Set<Book> bs)
	{
		if (d == null || !decisionIndex.effective(d))
		{
			return false;
		}
		Src s = sources.src(d.getRef());
		if (s == null || !bs.contains(s.book))
		{
			return false;
		}
		OKey at = DecisionIndex.isEventOp(d.getOp()) ? DecisionIndex.decisionKey(d) : s.key;
		return at.compareTo(from) >= 0;
	}

	List<Book> decisionBooks(DecisionRecord d)
	{
		List<Book> out = new ArrayList<>();
		Src s = d.getRef() == null ? null : sources.src(d.getRef());
		if (s != null)
		{
			out.add(s.book);
			if (d.getOp() == DecisionOp.TRANSFER && d.getToAccount() != null)
			{
				out.add(sources.book(state.scopeOf(d.getToAccount()), s.item));
			}
			if (d.getOp() == DecisionOp.RECIPE && d.getTree() != null)
			{
				collectItems(d.getTree(), out, s.book.scope);
			}
		}
		for (String r : d.getRefs())
		{
			Src x = sources.src(r);
			if (x != null)
			{
				out.add(x.book);
			}
		}
		return out;
	}

	private void collectItems(RecipeNode n, List<Book> out, String scope)
	{
		out.add(sources.book(scope, n.getItemId()));
		for (RecipeNode.CoProduct co : n.getCoProducts())
		{
			out.add(sources.book(scope, co.getItemId()));
		}
		for (RecipeNode c : n.getChildren())
		{
			collectItems(c, out, scope);
		}
	}

	/** Restores free units' pools to their state at {@code start}: base pool, then pool events before it. */
	private void rebuildLots(Set<Book> bs, OKey start)
	{
		for (Book b : bs)
		{
			b.poolEvents.removeIf(e -> e.at.compareTo(start) >= 0);
			Map<Src, List<Book.PoolEvent>> bySrc = new IdentityHashMap<>();
			for (Book.PoolEvent e : b.poolEvents)
			{
				bySrc.computeIfAbsent(e.src, k -> new ArrayList<>()).add(e);
			}
			for (Src s : b.srcs)
			{
				if (s.inflow && (restoreAll || !used(s)))
				{
					Pool pool = policies.resolvePool(s);
					if (pool != s.basePool)
					{
						state.touch(s);
						s.basePool = pool;
					}
					List<Book.PoolEvent> events = bySrc.getOrDefault(s, Collections.emptyList());
					// a recalculation reaches few of a book's sources: most are already as the start needs them
					if (restoreAll || !events.isEmpty() || !settled(s))
					{
						restoreFree(s, events);
					}
				}
				lots.merge(s);
				legacy.applyClaims(s);
			}
		}
	}

	/** Makes the free runs of a source again: its base pool, then the pool changes given. */
	private void restoreFree(Src s, List<Book.PoolEvent> events)
	{
		state.touch(s);
		List<Seg> rebuilt = new ArrayList<>();
		for (Seg g : s.segs)
		{
			lots.unindex(g);
			if (g.owner != null)
			{
				rebuilt.add(g);
				continue;
			}
			// attribute runs over [g.from, g.to)
			List<Seg> runs = new ArrayList<>();
			runs.add(new Seg(s, g.from, g.to, s.basePool, s.orderTime));
			for (Book.PoolEvent e : events)
			{
				List<Seg> next = new ArrayList<>();
				for (Seg r : runs)
				{
					if (e.to <= r.from || e.from >= r.to)
					{
						next.add(r);
						continue;
					}
					if (r.from < e.from)
					{
						next.add(new Seg(s, r.from, e.from, r.pool, r.avail));
					}
					long lo = Math.max(r.from, e.from);
					long hi = Math.min(r.to, e.to);
					next.add(new Seg(s, lo, hi, e.pool, e.avail != null ? e.avail : r.avail));
					if (r.to > e.to)
					{
						next.add(new Seg(s, e.to, r.to, r.pool, r.avail));
					}
				}
				runs = next;
			}
			rebuilt.addAll(runs);
		}
		s.segs.clear();
		s.segs.addAll(rebuilt);
		for (Seg g : s.segs)
		{
			lots.index(g);
		}
	}

	/** Whether every unit is used: no free run to restore (and its base pool isn't read before one is). */
	private static boolean used(Src s)
	{
		for (Seg g : s.segs)
		{
			if (g.owner == null || g.indexed)
			{
				return false;
			}
		}
		return true;
	}

	/** Whether the free runs of a source without pool changes are already as {@link #restoreFree} would make them. */
	private boolean settled(Src s)
	{
		boolean usable = s.usable && state.srcs.get(s.ref) == s;
		for (Seg g : s.segs)
		{
			if (g.owner != null ? g.indexed
				: g.reservedBy != null || g.pool != s.basePool || g.avail != s.orderTime || g.indexed != usable)
			{
				return false;
			}
		}
		return true;
	}

	private void recomputeLastOutflow(Book b)
	{
		OKey last = OKey.max(b.floor, b.consumedTo);
		for (Iterator<Src> it = b.srcs.descendingIterator(); it.hasNext(); )
		{
			Src s = it.next();
			if (!s.inflow && s.usable && !s.engineMade())
			{
				last = OKey.max(last, s.key);
				break;
			}
		}
		b.lastOutflow = last;
	}

	private void reserve(Map<String, List<Seg>> candidates, Set<Book> bs, OKey start)
	{
		state.reservations.clear();
		for (Map.Entry<String, List<Seg>> e : candidates.entrySet())
		{
			DecisionRecord d = state.decisions.get(e.getKey());
			if (!replayedFrom(d, start, bs))
			{
				continue;
			}
			List<Seg> held = new ArrayList<>();
			for (Seg c : e.getValue())
			{
				if (state.srcs.get(c.src.ref) != c.src)
				{
					continue;
				}
				held.addAll(hold(c, d));
			}
			state.reservations.put(d.getId(), held);
		}
	}

	/** Sets the free ones of these units aside for a choice. */
	private List<Seg> hold(Seg c, DecisionRecord d)
	{
		List<Seg> held = new ArrayList<>();
		for (Seg g : lots.cut(c.src, c.from, c.to))
		{
			if (g.free())
			{
				lots.unindex(g);
				g.reservedBy = d.getId();
				held.add(g);
			}
			else
			{
				lots.index(g);
			}
		}
		return held;
	}

	void clearReservations()
	{
		// by source, not by the reserved segments: a segment cut or merged during the replay is another object whose
		// reservation would be left behind (and block the units in every later command)
		Set<Src> touched = Collections.newSetFromMap(new IdentityHashMap<>());
		for (List<Seg> l : state.reservations.values())
		{
			for (Seg g : l)
			{
				touched.add(g.src);
			}
		}
		for (Src s : touched)
		{
			boolean changed = false;
			for (Seg g : s.segs)
			{
				if (g.reservedBy != null && state.reservations.containsKey(g.reservedBy))
				{
					state.touch(s);
					g.reservedBy = null;
					lots.index(g);
					changed = true;
				}
			}
			if (changed)
			{
				lots.merge(s);
			}
		}
		state.reservations.clear();
	}

	private void replay(Set<Book> bs, OKey start)
	{
		state.replaying = true;
		state.lateLots.clear();
		List<Object> events = new ArrayList<>();
		Map<Object, OKey> keys = new IdentityHashMap<>();
		for (Book b : bs)
		{
			for (Src s : b.srcs.tailSet(Matcher.probe(start), true))
			{
				if (s.usable && !s.engineMade())
				{
					events.add(s);
					keys.put(s, s.key);
				}
			}
		}
		for (DecisionRecord d : decisionIndex.entries().events)
		{
			// (without its lot: it may be made again on the way)
			Src s = sources.src(d.getRef());
			OKey k = DecisionIndex.decisionKey(d);
			if ((s == null || bs.contains(s.book)) && k.compareTo(start) >= 0)
			{
				events.add(d);
				keys.put(d, k);
			}
		}
		events.sort(Comparator.comparing(keys::get));
		for (Object e : events)
		{
			state.stats.replayedEvents++;
			if (e instanceof Src)
			{
				Src s = (Src) e;
				if (s.inflow)
				{
					matcher.onInflow(s);
				}
				else
				{
					matcher.onOutflow(s);
				}
			}
			else
			{
				onDecisionEvent((DecisionRecord) e, false);
			}
			for (Src lot : new ArrayList<>(state.lateLots))
			{
				keepForChoices(lot, keys.get(e));
			}
			// a lot made now is there since its ingredients were: a sale before this moment that found none goes first, as when
			// the recipe was made live. Left to the end, a later sale would have it, and the order of undone choices would show
			fundEarlier(keys.get(e));
		}
		fundEarlier(null);
		state.replaying = false;
	}

	/** Lots made since the last call go to the sales without a purchase before {@code now} (null: to all). */
	private void fundEarlier(OKey now)
	{
		for (int i = 0; i < state.lateLots.size(); i++)
		{
			Src lot = state.lateLots.get(i);
			if (state.srcs.get(lot.ref) == lot)
			{
				matcher.fillGaps(lot.book, lot.key, now);
			}
		}
		state.lateLots.clear();
	}

	/**
	 * A lot that a recipe or a transfer just made (again) wasn't there when the units of the choices were set aside. What the player
	 * wrote off or transferred of it is set aside now, before a sale can take it; one from before this moment applies here.
	 */
	private void keepForChoices(Src lot, OKey now)
	{
		if (state.srcs.get(lot.ref) != lot)
		{
			return;
		}
		for (DecisionRecord d : new ArrayList<>(decisionIndex.targeting(lot.ref)))
		{
			if (!DecisionIndex.isEventOp(d.getOp()))
			{
				continue;
			}
			if (DecisionIndex.decisionKey(d).compareTo(now) <= 0)
			{
				onDecisionEvent(d, true);
			}
			else if (d.getOp() != DecisionOp.MOVE)
			{
				state.reservations.put(d.getId(), hold(new Seg(lot, d.getFrom(), Math.min(d.getTo(), lot.qty), null, 0), d));
			}
		}
	}

	/** What a write-off or transfer takes: its units that are set aside for it, and those nothing else has. */
	private List<Tx.L> ownUnits(DecisionRecord d, Src s)
	{
		matcher.takeReserved(d.getId(), Long.MAX_VALUE);
		List<Tx.L> out = new ArrayList<>();
		for (Seg g : lots.cut(s, d.getFrom(), d.getTo()))
		{
			lots.index(g);
			if (g.free())
			{
				out.add(new Tx.L(s, g.from, g.to));
			}
		}
		return out;
	}

	/** @param past whether later events were replayed already: the lot it is about was made after them */
	private void onDecisionEvent(DecisionRecord d, boolean past)
	{
		Src s = sources.src(d.getRef());
		if (s == null || !s.usable)
		{
			return;
		}
		String pv = "decision:" + d.getId();
		OKey at = DecisionIndex.decisionKey(d);
		switch (d.getOp())
		{
			case MOVE:
			{
				for (Seg g : lots.cut(s, d.getFrom(), d.getTo()))
				{
					if (g.free())
					{
						lots.unindex(g);
						g.pool = d.getPool();
						g.avail = d.getMadeAt();
						lots.index(g);
						s.book.poolEvents.add(new Book.PoolEvent(at, s, g.from, g.to, d.getPool(), d.getMadeAt(), d.getId()));
					}
				}
				lots.merge(s);
				break;
			}
			case WRITEOFF:
			{
				List<Tx.L> legs = ownUnits(d, s);
				if (legs.isEmpty())
				{
					return;
				}
				Tx t = txs.newTx(TxKind.WRITEOFF, s.account, s.book, at);
				t.in.addAll(legs);
				t.method = Method.USER;
				t.provenance = pv;
				t.writeoffMode = d.getWriteoffMode();
				t.reason = d.getReason();
				t.otherCost = d.getOtherCost() == null ? 0 : d.getOtherCost();
				t.pool = matcher.segPool(legs.get(0));
				t.closedAt = d.getMadeAt();
				txs.finish(t);
				break;
			}
			case TRANSFER:
			{
				List<Tx.L> legs = ownUnits(d, s);
				if (legs.isEmpty())
				{
					return;
				}
				long q = 0;
				Long cost = 0L;
				for (Tx.L l : legs)
				{
					q += l.qty();
					Long v = l.src.value(l.from, l.to);
					cost = cost == null || v == null ? null : cost + v;
				}
				MovementRecord outM = MovementRecord.builder().id(d.getId() + ".out").account(s.account).itemId(s.item)
					.qty(-q).value(cost).type(MovementKind.TRANSFER).at(d.getMadeAt()).origin(Origin.ENGINE).build();
				MovementRecord inM = MovementRecord.builder().id(d.getId() + ".in").account(d.getToAccount()).itemId(s.item)
					.qty(q).value(cost).type(MovementKind.TRANSFER).at(d.getMadeAt()).origin(Origin.ENGINE).build();
				Src outS = sources.movementSrc(outM, state.now);
				Src inS = sources.movementSrc(inM, state.now);
				Tx t = txs.newTx(TxKind.TRANSFER, s.account, s.book, at);
				t.in.addAll(legs);
				t.method = Method.USER;
				t.provenance = pv;
				t.pool = matcher.segPool(legs.get(0));
				t.closedAt = d.getMadeAt();
				t.produces.add(outS);
				t.produces.add(inS);
				outS.producer = t;
				inS.producer = t;
				recipes.registerCraft(outS);
				recipes.registerCraft(inS);
				if (!past)
				{
					state.lateLots.remove(inS); // available from the transfer on: later events see it in order
				}
				keepForChoices(inS, at);
				t.out.add(new Tx.L(outS, 0, q));
				txs.finish(t);
				break;
			}
			default:
				break;
		}
	}

	void regroup()
	{
		Map<String, String> next = new HashMap<>();
		for (GroupRecord g : state.groups.values())
		{
			for (String m : g.getMembers())
			{
				next.putIfAbsent(m, "g:" + g.getId());
			}
		}
		Set<String> changedAccounts = new HashSet<>();
		Set<String> all = new HashSet<>(next.keySet());
		all.addAll(state.scopeOfAccount.keySet());
		for (String a : all)
		{
			if (!Objects.equals(next.get(a), state.scopeOfAccount.get(a)))
			{
				changedAccounts.add(a);
			}
		}
		if (changedAccounts.isEmpty())
		{
			return;
		}
		// membership applies to the whole history: release everything of the old books, re-key, replay from the start
		sources.hydrateAll();
		Set<Book> old = new LinkedHashSet<>();
		for (Src s : state.srcs.values())
		{
			if (changedAccounts.contains(s.account))
			{
				old.add(s.book);
			}
		}
		for (Book b : old)
		{
			for (Tx t : new ArrayList<>(b.txs))
			{
				if (!t.isLegacy())
				{
					txs.deactivate(t);
				}
			}
		}
		state.scopeOfAccount.clear();
		state.scopeOfAccount.putAll(next);
		Set<Book> bs = new LinkedHashSet<>(old);
		for (Src s : new ArrayList<>(state.srcs.values()))
		{
			if (!changedAccounts.contains(s.account) || s.engineMade())
			{
				continue;
			}
			Book nb = sources.book(state.scopeOf(s.account), s.item);
			if (nb != s.book)
			{
				for (Seg g : s.segs)
				{
					lots.unindex(g);
				}
				s.book.srcs.remove(s);
				s.book = nb;
				nb.srcs.add(s);
				for (Seg g : s.segs)
				{
					lots.index(g);
				}
			}
			bs.add(nb);
		}
		for (Book b : bs)
		{
			b.poolEvents.clear();
			b.lastOutflow = OKey.MIN;
		}
		state.cmdWhy = "rematch";
		rebuildLots(bs, OKey.MIN);
		reserve(new Reservations(state, sources, decisionIndex, recipes).all(), bs, OKey.MIN);
		replay(bs, OKey.MIN);
		clearReservations();
		for (Book b : bs)
		{
			recomputeLastOutflow(b);
		}
	}
}
