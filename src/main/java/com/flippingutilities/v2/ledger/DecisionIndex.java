package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.Refs;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Effective decisions by what the hot paths look up, in the order of their last edit, rebuilt on the first lookup after a change.
 * The per-source lookups (pool, rules, trade flags) used to scan every decision: a recalculation cost lots ×
 * decisions, so a batch of decisions on one item grew quadratically with the decisions of the profile.
 *
 * <p>{@link #entries} is the index itself; the decisions are {@link LedgerState#decisions} (latest version of each)
 * minus those a later rematch dropped.</p>
 */
final class DecisionIndex
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final LedgerState state;

	/** Null until the first lookup after {@link #decisionsChanged}. */
	Entries built;

	DecisionIndex(LedgerState state)
	{
		this.state = state;
	}

	/** The index: effective decisions by lookup, each list in the order of the last edit. */
	static final class Entries
	{
		final Map<String, List<DecisionRecord>> byTarget = new HashMap<>();
		/** Trade id → decisions on units its fills sold. */
		final Map<String, List<DecisionRecord>> sales = new HashMap<>();
		/** Source ref → decisions naming it as a ref (re-buys, recipe lots). */
		final Map<String, List<DecisionRecord>> byRef = new HashMap<>();
		/** Standing rules with a policy template (not dismiss rules). */
		final List<DecisionRecord> rules = new ArrayList<>();
		/** Trade id → the last pool tag decision with a pool. */
		final Map<String, DecisionRecord> poolTags = new HashMap<>();
		/** Trade id → the last delete / include decision. */
		final Map<String, DecisionRecord> tradeToggles = new HashMap<>();
		/** Write-offs, transfers and moves: events of a replay. */
		final List<DecisionRecord> events = new ArrayList<>();
		/** The same by order key. */
		final TreeMap<OKey, DecisionRecord> eventKeys = new TreeMap<>();
	}

	Entries entries()
	{
		if (built == null)
		{
			Entries x = new Entries();
			for (DecisionRecord d : state.inOrder())
			{
				if (effective(d))
				{
					indexDecision(x, d, true);
				}
			}
			built = x;
		}
		return built;
	}

	/** One decision replaced {@code old} (null: new) by {@code now} (null: removed): the index follows. */
	void decisionChanged(DecisionRecord old, DecisionRecord now)
	{
		if (built == null)
		{
			return;
		}
		if (old != null && effective(old))
		{
			indexDecision(built, old, false);
		}
		if (now != null && effective(now))
		{
			indexDecision(built, now, true);
		}
	}

	void decisionsChanged()
	{
		built = null;
	}

	/**
	 * Adds a decision to the index, or removes it: the lists stay in the order of the last edit, so the index after a
	 * change equals one rebuilt from scratch.
	 */
	private void indexDecision(Entries x, DecisionRecord d, boolean add)
	{
		if (d.getRef() != null && d.getFrom() != null && d.getTo() != null)
		{
			place(x.byTarget.computeIfAbsent(d.getRef(), k -> new ArrayList<>()), d, add);
			if (isOutflowOp(d.getOp()) && Refs.isFill(d.getRef()))
			{
				place(x.sales.computeIfAbsent(Refs.id(d.getRef()), k -> new ArrayList<>()), d, add);
			}
		}
		for (String r : new LinkedHashSet<>(d.getRefs()))
		{
			List<DecisionRecord> l = x.byRef.computeIfAbsent(r, k -> new ArrayList<>());
			int n = Collections.frequency(d.getRefs(), r);
			for (int i = 0; i < n; i++)
			{
				place(l, d, add);
			}
			if (l.isEmpty())
			{
				x.byRef.remove(r);
			}
		}
		if (d.getType() == DecisionType.RULE && d.getRule() != null && !d.getRule().isDismiss())
		{
			place(x.rules, d, add);
		}
		if (d.getOp() == DecisionOp.POOL_TRADE && d.getTradeId() != null && d.getPool() != null)
		{
			lastOf(x.poolTags, d, add);
		}
		if ((d.getOp() == DecisionOp.DELETE_TRADE || d.getOp() == DecisionOp.INCLUDE_TRADE) && d.getTradeId() != null)
		{
			lastOf(x.tradeToggles, d, add);
		}
		if (isEventOp(d.getOp()))
		{
			place(x.events, d, add);
			if (add)
			{
				x.eventKeys.put(decisionKey(d), d);
			}
			else
			{
				x.eventKeys.remove(decisionKey(d));
			}
		}
	}

	/** Inserts {@code d} at its place, or removes one copy of it. */
	private void place(List<DecisionRecord> l, DecisionRecord d, boolean add)
	{
		if (!add)
		{
			// (its place may have changed already)
			for (int i = l.size() - 1; i >= 0; i--)
			{
				if (l.get(i).getId().equals(d.getId()))
				{
					l.remove(i);
					return;
				}
			}
			return;
		}
		int lo = 0;
		int hi = l.size();
		while (lo < hi)
		{
			int mid = (lo + hi) >>> 1;
			if (state.compare(l.get(mid), d) < 0)
			{
				lo = mid + 1;
			}
			else
			{
				hi = mid;
			}
		}
		l.add(lo, d);
	}

	/** Trade id → the latest such decision: the map holds it; a removal falls back to the previous one in force. */
	private void lastOf(Map<String, DecisionRecord> m, DecisionRecord d, boolean add)
	{
		DecisionRecord cur = m.get(d.getTradeId());
		if (add)
		{
			if (cur == null || state.compare(cur, d) <= 0)
			{
				m.put(d.getTradeId(), d);
			}
			return;
		}
		if (cur == null || !cur.getId().equals(d.getId()))
		{
			return;
		}
		// the latest goes: find the one before it (rare: an undone pool tag or delete)
		m.remove(d.getTradeId());
		boolean toggle = d.getOp() != DecisionOp.POOL_TRADE;
		DecisionRecord best = null;
		for (DecisionRecord x : state.decisions.values())
		{
			if (!x.getId().equals(d.getId()) && effective(x) && d.getTradeId().equals(x.getTradeId()) && (toggle
				? x.getOp() == DecisionOp.DELETE_TRADE || x.getOp() == DecisionOp.INCLUDE_TRADE
				: x.getOp() == DecisionOp.POOL_TRADE && x.getPool() != null) && (best == null || state.compare(best, x) < 0))
			{
				best = x;
			}
		}
		if (best != null)
		{
			m.put(d.getTradeId(), best);
		}
	}

	boolean effective(DecisionRecord d)
	{
		return d.isActive() && !state.dropped.contains(d.getId());
	}

	List<DecisionRecord> targeting(String ref)
	{
		List<DecisionRecord> l = entries().byTarget.get(ref);
		return l == null ? Collections.emptyList() : l;
	}

	DecisionRecord decisionAt(Src s, long unit)
	{
		DecisionRecord best = null;
		for (DecisionRecord d : targeting(s.ref))
		{
			if (unit >= d.getFrom() && unit < d.getTo() && isOutflowOp(d.getOp()))
			{
				best = d; // targeting() is in the order of the last edit: the latest wins
			}
		}
		return best;
	}

	/** The decisions on units an order sold, in the order of their last edit. */
	List<DecisionRecord> sales(String tradeId)
	{
		return entries().sales.getOrDefault(tradeId, Collections.emptyList());
	}

	/**
	 * The recipe an order's earlier parts were made with, when the player's last word on the latest of them is one: an order that
	 * sells for hours is recorded in parts, and the answer given meanwhile is about the order. Null for a part no answer covers.
	 */
	DecisionRecord followed(String tradeId, int seq)
	{
		DecisionRecord last = null;
		int at = -1;
		for (DecisionRecord d : sales(tradeId))
		{
			int x = Refs.seq(d.getRef());
			if (x >= at)
			{
				at = x;
				last = d; // in the order of the last edit: the latest wins
			}
		}
		return last != null && at < seq && RecipeBatch.of(last) != null ? last : null;
	}

	DecisionRecord followed(Src s)
	{
		return s.fill && !s.inflow && s.key.seq > 0 ? followed(s.id, s.key.seq) : null;
	}

	/** Next unit after {@code u} where the set of decisions targeting the source may change. */
	long nextBoundary(Src s, long u, long limit)
	{
		long next = limit;
		for (DecisionRecord d : targeting(s.ref))
		{
			if (d.getFrom() > u && d.getFrom() < next)
			{
				next = d.getFrom();
			}
			if (d.getTo() > u && d.getTo() < next)
			{
				next = d.getTo();
			}
		}
		return next;
	}

	private static boolean isOutflowOp(DecisionOp op)
	{
		return op == DecisionOp.SWAP_REVERSE || op == DecisionOp.SWAP_REGULAR || op == DecisionOp.RECIPE
			|| op == DecisionOp.PRODUCED;
	}

	static boolean isEventOp(DecisionOp op)
	{
		return op == DecisionOp.WRITEOFF || op == DecisionOp.TRANSFER || op == DecisionOp.MOVE;
	}

	static OKey decisionKey(DecisionRecord d)
	{
		return new OKey(d.getMadeAt(), OKey.DECISION, d.getMadeAt(), d.getId(), 0);
	}
}
