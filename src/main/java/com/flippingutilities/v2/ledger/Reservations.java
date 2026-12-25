package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

/**
 * The units each effective decision reserves in one recalculation (in the order of their last edit, so an
 * earlier decision wins a shared re-buy): the lowest units of its refs not used by a legacy transaction and not reserved by an earlier decision;
 * write-off / transfer reserve their exact target units.
 *
 * <p>Worked out only for the decisions the recalculation reaches, and for the earlier ones that share a source with them
 * (directly or through others): those are all that decide which units are left. A history with thousands of imported
 * recipes recalculates once per recipe, and working out every decision each time made that quadratic.</p>
 *
 * <p>For one recalculation, before it changes anything.</p>
 */
final class Reservations
{
	private final LedgerState state;
	private final Sources sources;
	private final DecisionIndex decisionIndex;
	private final RecipeMatcher recipes;

	/** What the decisions worked out so far reserve (without those that reserve nothing), by place. */
	private final TreeMap<Integer, List<Seg>> made = new TreeMap<>();
	private final Map<Integer, DecisionRecord> done = new HashMap<>();
	/** Units reserved so far by source: {from, to, place of the decision}. */
	private final Map<Src, List<long[]>> taken = new IdentityHashMap<>();

	Reservations(LedgerState state, Sources sources, DecisionIndex decisionIndex, RecipeMatcher recipes)
	{
		this.state = state;
		this.sources = sources;
		this.decisionIndex = decisionIndex;
		this.recipes = recipes;
		if (sources.stubRows > 0)
		{
			// a book seeded in compact form lists its sources only once something asks for one of them
			for (DecisionRecord d : state.inOrder())
			{
				if (reserves(d) && decisionIndex.effective(d))
				{
					sources.src(d.getRef());
					d.getRefs().forEach(sources::src);
				}
			}
		}
	}

	private static boolean reserves(DecisionRecord d)
	{
		return exact(d) || d.getOp() == DecisionOp.SWAP_REVERSE || d.getOp() == DecisionOp.RECIPE;
	}

	private static boolean exact(DecisionRecord d)
	{
		return d.getOp() == DecisionOp.WRITEOFF || d.getOp() == DecisionOp.TRANSFER;
	}

	private int order(DecisionRecord d)
	{
		return state.placeOf(d);
	}

	/** The decisions reserving units that a replay of the books from a key on makes again, by place. */
	NavigableMap<Integer, DecisionRecord> replayed(Set<Book> bs, OKey from)
	{
		NavigableMap<Integer, DecisionRecord> out = new TreeMap<>();
		for (Book b : bs)
		{
			// outflow decisions apply at their sale
			for (Src s : b.srcs.tailSet(Matcher.probe(from), true))
			{
				if (state.srcs.get(s.ref) != s)
				{
					continue;
				}
				for (DecisionRecord d : decisionIndex.targeting(s.ref))
				{
					if (reserves(d) && !DecisionIndex.isEventOp(d.getOp()))
					{
						out.put(order(d), d);
					}
				}
			}
		}
		// write-offs and transfers at their own time
		for (DecisionRecord d : decisionIndex.entries().eventKeys.tailMap(from, true).values())
		{
			Src s = exact(d) ? sources.src(d.getRef()) : null;
			if (s != null && bs.contains(s.book))
			{
				out.put(order(d), d);
			}
		}
		return out;
	}

	/** What a decision of {@link #replayed} reserves; empty when nothing. */
	List<Seg> of(DecisionRecord d)
	{
		if (!done.containsKey(order(d)))
		{
			make(d);
		}
		return made.getOrDefault(order(d), Collections.emptyList());
	}

	/** Every decision in force. */
	Map<String, List<Seg>> all()
	{
		for (DecisionRecord d : state.inOrder())
		{
			if (reserves(d) && decisionIndex.effective(d))
			{
				of(d);
			}
		}
		return made();
	}

	/** Everything worked out so far, by decision id in order. */
	Map<String, List<Seg>> made()
	{
		Map<String, List<Seg>> out = new LinkedHashMap<>();
		made.forEach((order, res) -> out.put(done.get(order).getId(), res));
		return out;
	}

	/** Works out a decision after the earlier ones it competes with, each after its own. */
	private void make(DecisionRecord wanted)
	{
		TreeMap<Integer, DecisionRecord> missing = new TreeMap<>();
		Deque<DecisionRecord> queue = new ArrayDeque<>();
		queue.add(wanted);
		while (!queue.isEmpty())
		{
			DecisionRecord d = queue.poll();
			int order = order(d);
			if (done.containsKey(order) || missing.put(order, d) != null || exact(d))
			{
				continue; // exact units depend on no other decision
			}
			for (String r : d.getRefs())
			{
				earlier(decisionIndex.entries().byRef.get(r), order, false, queue);
				earlier(decisionIndex.targeting(r), order, true, queue);
			}
		}
		missing.forEach(this::reserve);
	}

	/** Queues the decisions before {@code order} that reserve units of a source they name, or target ({@code exact}). */
	private void earlier(List<DecisionRecord> ds, int order, boolean exact, Deque<DecisionRecord> queue)
	{
		if (ds == null)
		{
			return;
		}
		for (DecisionRecord x : ds)
		{
			if (order(x) < order && (exact ? exact(x) : reserves(x) && !exact(x)))
			{
				queue.add(x);
			}
		}
	}

	private void reserve(int order, DecisionRecord d)
	{
		done.put(order, d);
		List<Seg> res = new ArrayList<>();
		Src target = sources.src(d.getRef());
		if (exact(d))
		{
			if (target != null)
			{
				take(target, d.getFrom(), d.getTo(), order, res);
			}
		}
		else if (target != null && !d.getRefs().isEmpty() && decides(d, target))
		{
			reserveRefs(order, d, target, res);
		}
		if (!res.isEmpty())
		{
			made.put(order, res);
		}
	}

	/** Whether any unit of the sale is this choice's: not when the trade is hidden, or when later choices have all of them. */
	private boolean decides(DecisionRecord d, Src sale)
	{
		if (!sale.usable)
		{
			return false;
		}
		for (long u = d.getFrom(); u < d.getTo(); u = decisionIndex.nextBoundary(sale, u, d.getTo()))
		{
			if (decisionIndex.decisionAt(sale, u) == d)
			{
				return true;
			}
		}
		return false;
	}

	/** The units of the sale that are this choice's, as {@link Matcher#onOutflow} goes through them. */
	private List<long[]> decided(DecisionRecord d, Src sale)
	{
		List<long[]> out = new ArrayList<>(1);
		for (long u = d.getFrom(), next; u < d.getTo(); u = next)
		{
			next = decisionIndex.nextBoundary(sale, u, d.getTo());
			if (decisionIndex.decisionAt(sale, u) != d)
			{
				continue;
			}
			if (!out.isEmpty() && out.get(out.size() - 1)[1] == u)
			{
				out.get(out.size() - 1)[1] = next;
			}
			else
			{
				out.add(new long[]{u, next});
			}
		}
		return out;
	}

	private void reserveRefs(int order, DecisionRecord d, Src target, List<Seg> res)
	{
		boolean recipe = d.getOp() == DecisionOp.RECIPE;
		long need = recipe ? Long.MAX_VALUE : effectiveUnits(d, target);
		// recipe nodes picking lots of their own item take only the units they use (explicit lots)
		Map<Integer, long[]> caps = recipe ? recipes.explicitLotCaps(d, decided(d, target)) : Collections.emptyMap();
		for (int ri = 0; ri < d.getRefs().size(); ri++)
		{
			Src s = sources.src(d.getRefs().get(ri));
			long[] cap = caps.get(ri);
			if (recipe)
			{
				need = cap != null ? cap[0] : Long.MAX_VALUE;
			}
			if (s == null || !s.inflow || !s.usable || need <= 0) // (a purchase the player deleted funds nothing)
			{
				continue;
			}
			List<long[]> busy = new ArrayList<>();
			for (long[] t : taken.getOrDefault(s, Collections.emptyList()))
			{
				if (t[2] <= order)
				{
					busy.add(t);
				}
			}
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
				long n = Math.min(need, free[1] - free[0]);
				take(s, free[0], free[0] + n, order, res);
				if (need != Long.MAX_VALUE)
				{
					need -= n;
				}
				if (cap != null)
				{
					cap[0] -= n;
				}
			}
		}
	}

	private void take(Src s, long from, long to, int order, List<Seg> res)
	{
		res.add(new Seg(s, from, to, null, 0));
		taken.computeIfAbsent(s, k -> new ArrayList<>()).add(new long[]{from, to, order});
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
}
