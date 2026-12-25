package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.MovementKind;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.ProducedMode;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.TxState;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Matching at the frontier: an inflow becomes free units (or is used up by a consumed rule, or closes open shorts); an
 * outflow is matched range by range, by the outflow decision in force on its units (swap, recipe, produced) or by
 * regular matching (merch_next, then causal FIFO over its sell pools, then produced). Also the gap fills of late
 * data. Recalculations ({@link Rematcher}) replay events through the same methods.
 */
final class Matcher
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final LedgerState state;
	private final LotIndex lots;
	private final Sources sources;
	private final DecisionIndex decisionIndex;
	private final Policies policies;
	private final Transactions txs;
	private final LegacyFreeze legacy;
	/** Recipe decisions match through this matcher (their nodes take lots by causal FIFO). */
	final RecipeMatcher recipes;

	Matcher(LedgerState state, LotIndex lots, Sources sources, DecisionIndex decisionIndex, Policies policies,
		Transactions txs, LegacyFreeze legacy)
	{
		this.legacy = legacy;
		this.state = state;
		this.lots = lots;
		this.sources = sources;
		this.decisionIndex = decisionIndex;
		this.policies = policies;
		this.txs = txs;
		this.recipes = new RecipeMatcher(state, lots, sources, decisionIndex, policies, txs, this);
	}

	void onInflow(Src s)
	{
		if (s.fill)
		{
			String consumedBy = policies.consumedBy(s);
			if (consumedBy != null)
			{
				List<Tx.L> legs = new ArrayList<>();
				for (Seg g : freeSegs(s))
				{
					legs.add(new Tx.L(s, g.from, g.to));
				}
				if (!legs.isEmpty())
				{
					Tx t = txs.newTx(TxKind.WRITEOFF, s.account, s.book, s.key);
					t.in.addAll(legs);
					t.writeoffMode = WriteoffMode.LOSS;
					t.reason = "consumed";
					t.provenance = consumedBy;
					t.pool = s.basePool;
					t.closedAt = s.orderTime;
					txs.finish(t);
				}
				return;
			}
			closeShorts(s);
		}
	}

	private List<Seg> freeSegs(Src s)
	{
		List<Seg> out = new ArrayList<>();
		for (Seg g : s.segs)
		{
			if (g.free())
			{
				out.add(g);
			}
		}
		return out;
	}

	/** The next buy closes open shorts (awaiting re-buy) of its book, oldest first. */
	private void closeShorts(Src buy)
	{
		Book b = buy.book;
		if (!b.mayHaveShorts)
		{
			return; // no open short in the book: no pass over its transactions for every buy
		}
		List<Tx> shorts = null;
		boolean anyOpen = false;
		for (Tx t : b.txs)
		{
			if (t.isOpen())
			{
				anyOpen = true;
				if (t.eventKey.compareTo(buy.key) < 0 && t.out.get(0).src.book == b)
				{
					if (shorts == null)
					{
						shorts = new ArrayList<>();
					}
					shorts.add(t);
				}
			}
		}
		if (!anyOpen)
		{
			b.mayHaveShorts = false;
		}
		if (shorts == null)
		{
			return;
		}
		shorts.sort(Comparator.comparing((Tx t) -> t.eventKey));
		for (Tx open : shorts)
		{
			List<Seg> free = freeSegs(buy);
			if (free.isEmpty())
			{
				return;
			}
			long need = open.outQty();
			List<Tx.L> legs = new ArrayList<>();
			Pool pool = free.get(0).pool;
			long got = 0;
			for (Seg g : free)
			{
				if (got == need || g.pool != pool)
				{
					break;
				}
				long take = Math.min(need - got, g.qty());
				legs.add(new Tx.L(buy, g.from, g.from + take));
				got += take;
			}
			Tx.L sale = open.out.get(0);
			String decision = open.shortOf;
			String pv = open.provenance;
			txs.deactivate(open);
			Tx closed = txs.newTx(TxKind.REVERSE, sale.src.account, b, buy.key);
			closed.in.addAll(legs);
			closed.out.add(new Tx.L(sale.src, sale.from, sale.from + got));
			closed.pool = pool;
			closed.provenance = Ledger.PV_SHORT;
			closed.shortOf = decision;
			closed.openedAt = sale.src.orderTime;
			closed.closedAt = buy.orderTime;
			txs.finish(closed);
			if (got < need)
			{
				awaiting(sale.src, sale.from + got, sale.to, decision, pv);
			}
		}
	}

	Tx awaiting(Src sale, long from, long to, String decision, String pv)
	{
		Tx t = txs.newTx(TxKind.REVERSE, sale.account, sale.book, sale.key);
		t.state = TxState.AWAITING_REBUY;
		t.method = Method.USER;
		t.out.add(new Tx.L(sale, from, to));
		t.provenance = pv;
		t.shortOf = decision;
		t.openedAt = sale.orderTime;
		t.closedAt = sale.orderTime;
		txs.finish(t);
		return t;
	}

	void onOutflow(Src s)
	{
		state.wanting.remove(s);
		// ranges not yet covered, split by the decisions that target them (latest decision per unit wins)
		for (long[] r : uncoveredRanges(s))
		{
			long a = r[0];
			while (a < r[1])
			{
				DecisionRecord d = decisionIndex.decisionAt(s, a);
				long b = r[1];
				// extend while the same decision (or none) applies
				long e = a + 1;
				while (e < b && decisionIndex.decisionAt(s, e) == d)
				{
					e = decisionIndex.nextBoundary(s, e, b);
				}
				b = Math.min(b, e);
				DecisionRecord order = d == null ? decisionIndex.followed(s) : null;
				if (order != null)
				{
					follow(order, s, a, b);
				}
				else if (d == null)
				{
					regular(s, a, b, Method.V2, null);
				}
				else
				{
					applyOutflowDecision(d, s, a, b);
				}
				a = b;
			}
		}
	}

	/**
	 * Units of a part that was recorded after the player said what the order was made from. One that sold after the answer is made
	 * the same way. One from before it wasn't in the question (it was kept back a while): what it could be paired with stays.
	 */
	private void follow(DecisionRecord d, Src s, long a, long b)
	{
		boolean after = s.orderTime > d.getMadeAt();
		if (after)
		{
			recipes.recipe(d, s, a, b);
		}
		for (long[] r : uncoveredRanges(s, a, b))
		{
			regular(s, r[0], r[1], Method.V2, null);
		}
		if (!after)
		{
			for (long[] r : uncoveredRanges(s, a, b))
			{
				recipes.recipe(d, s, r[0], r[1]);
			}
		}
	}

	private List<long[]> uncoveredRanges(Src s, long a, long b)
	{
		List<long[]> out = new ArrayList<>();
		for (long[] r : uncoveredRanges(s))
		{
			if (r[0] < b && r[1] > a)
			{
				out.add(new long[]{Math.max(a, r[0]), Math.min(b, r[1])});
			}
		}
		return out;
	}

	List<long[]> uncoveredRanges(Src s)
	{
		List<long[]> out = new ArrayList<>();
		for (Seg g : s.segs)
		{
			if (g.owner == null)
			{
				if (!out.isEmpty() && out.get(out.size() - 1)[1] == g.from)
				{
					out.get(out.size() - 1)[1] = g.to;
				}
				else
				{
					out.add(new long[]{g.from, g.to});
				}
			}
		}
		return legacy.unclaimed(s, out);
	}

	/** Regular matching of units [a, b) of an outflow: merch_next, then the sell pools by causal FIFO; then produced. */
	private void regular(Src s, long a, long b, Method method, String decisionPv)
	{
		long u = a;
		TxKind kind = outflowKind(s);
		{
			PolicyRecord next = s.fill ? policies.merchNext(s) : null;
			if (next != null)
			{
				long left = next.getCount() - state.merchProgress.getOrDefault(next.getId(), 0L);
				if (left > 0)
				{
					long took = take(s, u, Math.min(b, u + left), Pool.MERCH, kind, method,
						decisionPv != null ? decisionPv : "policy:" + next.getId());
					u += took;
				}
			}
			for (Pool p : policies.sellPools(s))
			{
				if (u >= b)
				{
					break;
				}
				u += take(s, u, b, p, kind, method, decisionPv != null ? decisionPv : Ledger.PV_FIFO);
			}
		}
		if (u < b && s.fill)
		{
			Object[] produced = policies.producedBy(s);
			if (produced != null)
			{
				produced(s, u, b, (ProducedMode) produced[0], null, Method.V2, (String) produced[1]);
			}
		}
	}

	/** Takes up to b - a units by causal FIFO from one pool; writes one transaction; returns the units funded. */
	private long take(Src s, long a, long b, Pool pool, TxKind kind, Method method, String pv)
	{
		List<Tx.L> legs = fifo(s.book, pool, b - a, s.key, null);
		long got = 0;
		for (Tx.L l : legs)
		{
			got += l.qty();
		}
		if (got == 0)
		{
			return 0;
		}
		Tx t = txs.newTx(kind, s.account, s.book, s.key);
		t.in.addAll(legs);
		t.out.add(new Tx.L(s, a, a + got));
		t.pool = pool;
		t.method = method;
		t.provenance = pv;
		t.closedAt = s.orderTime;
		if (kind == TxKind.WRITEOFF)
		{
			t.writeoffMode = WriteoffMode.LOSS;
			t.reason = s.movementKind == MovementKind.DROP ? "dropped" : s.movementKind == MovementKind.GIFT ? "gift" : "consumed";
		}
		txs.finish(t);
		return got;
	}

	/**
	 * Collects up to {@code need} free units of a pool available before {@code at}, earliest first. The returned legs
	 * are not owned yet: {@link Transactions#finish} assigns them.
	 */
	List<Tx.L> fifo(Book b, Pool pool, long need, OKey at, Set<Seg> skip)
	{
		List<Tx.L> legs = new ArrayList<>(1);
		if (need <= 0)
		{
			return legs;
		}
		long got = 0;
		for (Seg g : b.open.get(pool))
		{
			if (got >= need)
			{
				break;
			}
			if (!g.availableFor(at))
			{
				break;
			}
			if (!g.free())
			{
				continue;
			}
			long take = Math.min(need - got, g.qty());
			legs.add(new Tx.L(g.src, g.from, g.from + take));
			got += take;
		}
		return legs;
	}

	private TxKind outflowKind(Src s)
	{
		if (s.fill)
		{
			return TxKind.FLIP;
		}
		switch (s.movementKind)
		{
			case ALCH:
				return TxKind.ALCH;
			case PLAYER_TRADE:
				return TxKind.TRADE;
			case TRANSFER:
				return TxKind.TRANSFER;
			case CONSUMED:
			case DROP:
			case GIFT:
				return TxKind.WRITEOFF;
			default:
				return TxKind.FLIP;
		}
	}

	private void produced(Src s, long a, long b, ProducedMode mode, Long uv, Method method, String pv)
	{
		Tx t = txs.newTx(TxKind.PRODUCED, s.account, s.book, s.key);
		t.out.add(new Tx.L(s, a, b));
		t.producedMode = mode;
		t.method = method;
		t.provenance = pv;
		t.closedAt = s.orderTime;
		if (mode == ProducedMode.MARKET)
		{
			t.unitValue = uv != null ? uv : state.prices.unitValue(s.item, s.orderTime);
		}
		txs.finish(t);
	}

	private void applyOutflowDecision(DecisionRecord d, Src s, long a, long b)
	{
		String pv = "decision:" + d.getId();
		switch (d.getOp())
		{
			case SWAP_REGULAR:
				regular(s, a, b, Method.USER, pv);
				break;
			case PRODUCED:
				produced(s, a, b, d.getProducedMode() == null ? ProducedMode.NONE : d.getProducedMode(), d.getUnitValue(),
					Method.USER, pv);
				break;
			case SWAP_REVERSE:
				swapReverse(d, s, a, b);
				break;
			case RECIPE:
				recipes.recipe(d, s, a, b);
				break;
			default:
				regular(s, a, b, Method.V2, null);
		}
	}

	private void swapReverse(DecisionRecord d, Src sale, long a, long b)
	{
		String pv = "decision:" + d.getId();
		// the buy a regular flip would have used is displaced to Kept (decision 6)
		long need = b - a;
		for (Pool p : policies.sellPools(sale))
		{
			if (need <= 0)
			{
				break;
			}
			for (Tx.L l : fifo(sale.book, p, need, sale.key, null))
			{
				for (Seg g : lots.cut(l.src, l.from, l.to))
				{
					lots.unindex(g);
					g.pool = Pool.PERSONAL;
					lots.index(g);
				}
				lots.merge(l.src);
				sale.book.poolEvents.add(new Book.PoolEvent(sale.key, l.src, l.from, l.to, Pool.PERSONAL, null, d.getId()));
				need -= l.qty();
			}
		}
		// the re-buys reserved for this decision fund the reverse flip; the rest waits for a re-buy
		List<Tx.L> legs = takeReserved(d.getId(), b - a);
		long got = 0;
		long rebuyAt = Long.MIN_VALUE;
		Pool pool = null;
		for (Tx.L l : legs)
		{
			got += l.qty();
			rebuyAt = Math.max(rebuyAt, l.src.orderTime);
			pool = pool == null ? segPool(l) : pool;
		}
		if (got > 0)
		{
			Tx t = txs.newTx(TxKind.REVERSE, sale.account, sale.book, sale.key);
			t.in.addAll(legs);
			t.out.add(new Tx.L(sale, a, a + got));
			t.method = Method.USER;
			t.provenance = pv;
			t.pool = pool;
			t.openedAt = sale.orderTime;
			t.closedAt = rebuyAt;
			txs.finish(t);
		}
		if (a + got < b)
		{
			awaiting(sale, a + got, b, d.getId(), pv);
		}
	}

	Pool segPool(Tx.L l)
	{
		for (Seg g : l.src.segs)
		{
			if (g.from <= l.from && g.to > l.from)
			{
				return g.pool;
			}
		}
		return Pool.FLIP;
	}

	/** Takes up to {@code n} units reserved by a decision, in reservation order. Unreserves them (owned by finish). */
	List<Tx.L> takeReserved(String decisionId, long n)
	{
		List<Tx.L> legs = new ArrayList<>();
		List<Seg> res = state.reservations.get(decisionId);
		if (res == null)
		{
			return legs;
		}
		// the reserved units as the sources hold them now (a reserved segment may have been cut since), in reservation order
		Set<Src> order = new LinkedHashSet<>();
		for (Seg g : res)
		{
			order.add(g.src);
		}
		long got = 0;
		for (Src s : order)
		{
			for (Seg g : s.segs)
			{
				if (got >= n)
				{
					break;
				}
				if (g.owner != null || !decisionId.equals(g.reservedBy))
				{
					continue;
				}
				long take = Math.min(n - got, g.qty());
				legs.add(new Tx.L(g.src, g.from, g.from + take));
				got += take;
			}
		}
		for (Tx.L l : legs)
		{
			state.touch(l.src);
			for (Seg g : l.src.cut(l.from, l.to))
			{
				g.reservedBy = null;
			}
		}
		return legs;
	}

	void fillGaps(Book b, OKey from)
	{
		fillGaps(b, from, null);
	}

	/** @param before only the sales before this one (null: all) */
	void fillGaps(Book b, OKey from, OKey before)
	{
		for (Src s : new ArrayList<>(b.srcs.tailSet(probe(from), true)))
		{
			if (before != null && s.key.compareTo(before) >= 0)
			{
				return;
			}
			if (s.inflow || !s.usable || s.engineMade())
			{
				continue;
			}
			for (long[] r : uncoveredRanges(s))
			{
				long u = r[0];
				TxKind kind = outflowKind(s);
				for (Pool p : policies.sellPools(s))
				{
					if (u >= r[1])
					{
						break;
					}
					long got = take(s, u, r[1], p, kind, Method.V2, Ledger.PV_FIFO);
					if (got > 0)
					{
						state.stats.gapFills++;
					}
					u += got;
				}
			}
		}
	}

	static Src probe(OKey k)
	{
		return new Src("", "", false, null, 0, true, 0, 0L, 0, k, 0, 0, null, null, null);
	}
}
