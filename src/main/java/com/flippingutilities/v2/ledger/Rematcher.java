package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.MovementKind;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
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
	private final RecipeMatcher recipes;
	private final LegacyFreeze legacy;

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
		Map<String, List<Seg>> candidates = reservationCandidates();
		Set<Tx> touched;
		while (true)
		{
			touched = new LinkedHashSet<>();
			for (Book b : bs)
			{
				for (Tx t : b.txs)
				{
					if (!t.isLegacy() && isTouched(t, t0))
					{
						touched.add(t);
					}
				}
			}
			// decisions replayed from t0 need their reserved units back
			for (Map.Entry<String, List<Seg>> e : candidates.entrySet())
			{
				DecisionRecord d = state.decisions.get(e.getKey());
				if (!replayedFrom(d, t0, bs))
				{
					continue;
				}
				for (Seg g : e.getValue())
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
			for (Map.Entry<String, List<Seg>> e : candidates.entrySet())
			{
				DecisionRecord d = state.decisions.get(e.getKey());
				if (replayedFrom(d, t0, bs))
				{
					for (Book b : decisionBooks(d))
					{
						if (bs.add(b))
						{
							changed = true;
						}
					}
				}
			}
			if (!changed)
			{
				break;
			}
		}
		final OKey start = t0;
		if (state.undo != null)
		{
			state.undo.save(bs);
		}
		for (Tx t : touched)
		{
			release(t, start);
		}
		rebuildLots(bs, start);
		reserve(candidates, bs, start);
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

	private static boolean isTouched(Tx t, OKey from)
	{
		if (t.eventKey.compareTo(from) >= 0)
		{
			return true;
		}
		for (Tx.L l : t.in)
		{
			if (l.src.key.compareTo(from) >= 0)
			{
				return true;
			}
		}
		for (Tx.L l : t.out)
		{
			if (l.src.key.compareTo(from) >= 0)
			{
				return true;
			}
		}
		for (Tx.L l : t.mk)
		{
			if (l.src.key.compareTo(from) >= 0)
			{
				return true;
			}
		}
		return false;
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
				if (!s.inflow)
				{
					continue;
				}
				s.basePool = policies.resolvePool(s);
				List<Book.PoolEvent> events = bySrc.getOrDefault(s, Collections.emptyList());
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
				lots.merge(s);
				legacy.applyClaims(s);
			}
			for (Src s : b.srcs)
			{
				if (!s.inflow)
				{
					lots.merge(s);
				}
			}
		}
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

	/**
	 * Units each effective decision reserves (in journal order, so an earlier decision wins a shared re-buy): the
	 * lowest units of its refs not used by a legacy transaction and not reserved by an earlier decision; write-off /
	 * transfer reserve their exact target units.
	 */
	private Map<String, List<Seg>> reservationCandidates()
	{
		Map<String, List<Seg>> out = new LinkedHashMap<>();
		Map<Src, List<long[]>> taken = new IdentityHashMap<>();
		for (DecisionRecord d : state.decisions.values())
		{
			if (!decisionIndex.effective(d))
			{
				continue;
			}
			List<Seg> res = new ArrayList<>();
			switch (d.getOp())
			{
				case WRITEOFF:
				case TRANSFER:
				{
					Src s = sources.src(d.getRef());
					if (s != null)
					{
						res.add(new Seg(s, d.getFrom(), d.getTo(), null, 0));
						taken.computeIfAbsent(s, k -> new ArrayList<>()).add(new long[]{d.getFrom(), d.getTo()});
					}
					break;
				}
				case SWAP_REVERSE:
				case RECIPE:
				{
					Src target = sources.src(d.getRef());
					if (target == null || d.getRefs().isEmpty())
					{
						break;
					}
					long need = d.getOp() == DecisionOp.SWAP_REVERSE ? effectiveUnits(d, target) : Long.MAX_VALUE;
					// recipe nodes picking lots of their own item take only the units they use (explicit lots)
					Map<Integer, long[]> caps = d.getOp() == DecisionOp.RECIPE ? recipes.explicitLotCaps(d) : Collections.emptyMap();
					for (int ri = 0; ri < d.getRefs().size(); ri++)
					{
						String r = d.getRefs().get(ri);
						Src s = sources.src(r);
						long[] cap = caps.get(ri);
						if (d.getOp() == DecisionOp.RECIPE)
						{
							need = cap != null ? cap[0] : Long.MAX_VALUE;
						}
						if (s == null || !s.inflow || need <= 0)
						{
							continue;
						}
						List<long[]> busy = new ArrayList<>(taken.getOrDefault(s, Collections.emptyList()));
						for (Seg g : s.segs)
						{
							if (g.owner != null && g.owner.isLegacy())
							{
								busy.add(new long[]{g.from, g.to});
							}
						}
						for (long[] free : complement(busy, s.qty))
						{
							if (need <= 0)
							{
								break;
							}
							long take = Math.min(need, free[1] - free[0]);
							res.add(new Seg(s, free[0], free[0] + take, null, 0));
							taken.computeIfAbsent(s, k -> new ArrayList<>()).add(new long[]{free[0], free[0] + take});
							if (need != Long.MAX_VALUE)
							{
								need -= take;
							}
							if (cap != null)
							{
								cap[0] -= take;
							}
						}
					}
					break;
				}
				default:
					break;
			}
			if (!res.isEmpty())
			{
				out.put(d.getId(), res);
			}
		}
		return out;
	}

	private long effectiveUnits(DecisionRecord d, Src target)
	{
		long n = 0;
		for (long u = d.getFrom(); u < d.getTo(); u++)
		{
			if (decisionIndex.decisionAt(target, u) == d)
			{
				n++;
			}
			if (n > 1_000_000)
			{
				return d.getTo() - d.getFrom();
			}
		}
		return n;
	}

	private static List<long[]> complement(List<long[]> busy, long q)
	{
		busy.sort(Comparator.comparingLong(x -> x[0]));
		List<long[]> out = new ArrayList<>();
		long u = 0;
		for (long[] b : busy)
		{
			if (b[0] > u)
			{
				out.add(new long[]{u, b[0]});
			}
			u = Math.max(u, b[1]);
		}
		if (u < q)
		{
			out.add(new long[]{u, q});
		}
		return out;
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
				for (Seg g : lots.cut(c.src, c.from, c.to))
				{
					if (g.owner == null && g.reservedBy == null)
					{
						lots.unindex(g);
						g.reservedBy = d.getId();
						held.add(g);
					}
				}
			}
			state.reservations.put(d.getId(), held);
		}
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
			{
				Src s = sources.src(d.getRef());
				OKey k = DecisionIndex.decisionKey(d);
				if (s != null && bs.contains(s.book) && k.compareTo(start) >= 0)
				{
					events.add(d);
					keys.put(d, k);
				}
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
				onDecisionEvent((DecisionRecord) e);
			}
		}
		for (int i = 0; i < state.lateLots.size(); i++)
		{
			Src lot = state.lateLots.get(i);
			if (state.srcs.get(lot.ref) == lot)
			{
				matcher.fillGaps(lot.book, lot.key);
			}
		}
		state.lateLots.clear();
		state.replaying = false;
	}

	private void onDecisionEvent(DecisionRecord d)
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
				List<Tx.L> legs = matcher.takeReserved(d.getId(), Long.MAX_VALUE);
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
				List<Tx.L> legs = matcher.takeReserved(d.getId(), Long.MAX_VALUE);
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
				state.lateLots.remove(inS); // available from the transfer on: later events see it in order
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
		reserve(reservationCandidates(), bs, OKey.MIN);
		replay(bs, OKey.MIN);
		clearReservations();
		for (Book b : bs)
		{
			recomputeLastOutflow(b);
		}
	}
}
