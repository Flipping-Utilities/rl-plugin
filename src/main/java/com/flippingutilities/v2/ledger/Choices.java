package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.Rule;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Choices: decisions and policies. A decision is validated and stored ({@link #prepare}), then the books it concerns
 * are recalculated from the earliest key it changes ({@link #scope}); a refused one puts everything back
 * ({@link #restore}). A rematch decision drops the unpinned decisions it overrides, and its undo brings them back.
 * A policy recalculates the books of its account and items.
 */
final class Choices
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final LedgerState state;
	private final Sources sources;
	private final DecisionIndex decisionIndex;
	private final Policies policies;
	private final Transactions txs;
	private final Rematcher rematcher;

	Choices(LedgerState state, Sources sources, DecisionIndex decisionIndex, Policies policies, Transactions txs,
		Rematcher rematcher)
	{
		this.state = state;
		this.sources = sources;
		this.decisionIndex = decisionIndex;
		this.policies = policies;
		this.txs = txs;
		this.rematcher = rematcher;
	}

	void onPolicy(PolicyRecord p)
	{
		PolicyRecord old = state.putPolicy(p, arrival(p.getId()));
		state.cmdWhy = "decision";
		state.cmdBy = p.getId();
		OKey from = OKey.MIN;
		boolean past = p.getApplyTo() == ApplyTo.FUTURE_AND_PAST || (old != null && old.getApplyTo() == ApplyTo.FUTURE_AND_PAST);
		if (!past)
		{
			long sn = p.getSince();
			if (old != null)
			{
				sn = Math.min(sn, old.getSince());
			}
			from = timeKey(sn);
		}
		Set<Book> bs = booksFor(p.getAccount(), p.getItemId() == null ? null : Collections.singletonList(p.getItemId()));
		if (old != null && old.getItemId() != null && !Objects.equals(old.getItemId(), p.getItemId()))
		{
			bs.addAll(booksFor(old.getAccount(), Collections.singletonList(old.getItemId())));
		}
		if (!bs.isEmpty())
		{
			rematcher.rematch(bs, from);
		}
	}

	private static OKey timeKey(long t)
	{
		return new OKey(t, OKey.INFLOW, Long.MIN_VALUE, "", 0);
	}

	/** Books of an account (null = every account) and items (null = every item). */
	private Set<Book> booksFor(String account, List<Integer> items)
	{
		Set<Book> out = new LinkedHashSet<>();
		String scope = account == null ? null : state.scopeOf(account);
		for (Book b : state.books.values())
		{
			if ((scope == null || b.scope.equals(scope)) && (items == null || items.isEmpty() || items.contains(b.item)))
			{
				out.add(b);
			}
		}
		return out;
	}

	void onDecision(DecisionRecord d)
	{
		Change c = prepare(d);
		if (c == null)
		{
			return;
		}
		strict(c);
		try
		{
			rematcher.rematch(c.bs, c.from);
			state.unfunded.remove(d.getId());
		}
		catch (LedgerException e)
		{
			state.strictRecipes.clear();
			restore(c, d);
			if (d.getOp() == DecisionOp.RECIPE)
			{
				state.unfunded.put(d.getId(), new LedgerState.Unfunded(rematcher.decisionBooks(d), sources.src(d.getRef())));
			}
			throw e;
		}
		finally
		{
			state.strictRecipes.clear();
		}
	}

	/** A recipe chosen now is refused when nothing can fund it. The caller clears this after the recalculation. */
	void strict(Change c)
	{
		if (c.d.isActive() && !c.revert && c.d.getOp() == DecisionOp.RECIPE)
		{
			state.strictRecipes.add(c.d.getId());
		}
	}

	/** A stored decision whose recalculation is still to run: the books and the order key it starts at. */
	static final class Change
	{
		final DecisionRecord prev;
		final long prevArrived;
		final DecisionRecord d;
		final boolean revert;
		final Set<Book> bs;
		final OKey from;

		Change(DecisionRecord prev, long prevArrived, DecisionRecord d, boolean revert, Set<Book> bs, OKey from)
		{
			this.prev = prev;
			this.prevArrived = prevArrived;
			this.d = d;
			this.revert = revert;
			this.bs = bs;
			this.from = from;
		}
	}

	/**
	 * Everything {@link #onDecision} does before its recalculation: validates, stores and returns what to recalculate,
	 * or null when nothing is (an unchanged line, a dismissal, a choice without books). Throws {@link LedgerException}
	 * before anything changed.
	 */
	Change prepare(DecisionRecord d)
	{
		DecisionRecord prev = state.decisions.get(d.getId());
		if (Reconciler.same(prev, d))
		{
			return null;
		}
		long prevArrived = state.arrivalOf(d.getId());
		if (d.getType() == DecisionType.DISMISS || d.getOp() == DecisionOp.NONE)
		{
			store(d);
			return null;
		}
		boolean revert = prev != null && prev.isActive() && !d.isActive();
		if (d.isActive() && !revert)
		{
			validate(d);
		}
		state.cmdWhy = revert ? "revert" : d.getOp() == DecisionOp.REMATCH ? "rematch" : "decision";
		state.cmdBy = d.getId();
		Set<Book> bs = new LinkedHashSet<>();
		OKey[] from = {null};
		if (prev != null && decisionIndex.effective(prev))
		{
			scope(prev, bs, from);
		}
		store(d);
		if (d.getOp() == DecisionOp.REMATCH && d.isActive())
		{
			// unpinned decisions in its scope are dropped and their suggestions re-evaluated
			List<Integer> items = d.getItemId() == null ? null : Collections.singletonList(d.getItemId());
			Set<String> mine = new HashSet<>();
			for (DecisionRecord x : state.inOrder())
			{
				if (x != d && !x.isPinned() && x.isActive() && x.getRef() != null && x.getOp() != DecisionOp.REMATCH)
				{
					Src s = sources.src(x.getRef());
					if (s != null && (d.getAccount() == null || s.book.scope.equals(state.scopeOf(d.getAccount())))
						&& (items == null || items.contains(s.item)) && (d.getSince() == null || s.orderTime >= d.getSince()))
					{
						mine.add(x.getId());
					}
				}
			}
			state.droppedBy.put(d.getId(), mine);
			recomputeDropped();
		}
		else if (d.getOp() == DecisionOp.REMATCH && state.droppedBy.remove(d.getId()) != null)
		{
			// the rematch is undone: what it dropped applies again
			recomputeDropped();
		}
		if (d.isActive() || revert)
		{
			scope(d, bs, from);
		}
		if (d.getOp() == DecisionOp.DELETE_TRADE || d.getOp() == DecisionOp.INCLUDE_TRADE)
		{
			for (Src s : sources.fillsOf(d.getTradeId()))
			{
				s.usable = policies.tradeUsable(d.getTradeId()) && !state.frozen(s);
			}
		}
		return bs.isEmpty() || from[0] == null ? null : new Change(prev, prevArrived, d, revert, bs, from[0]);
	}

	/**
	 * Undoes a decision refused in the middle of its recalculation: the previous version comes back and the same
	 * books are recalculated again, so "refused, then nothing changed" holds (review B3). Released transactions
	 * re-made identically keep their ids.
	 */
	private void restore(Change c, DecisionRecord d)
	{
		rematcher.clearReservations();
		state.replaying = false;
		state.lateLots.clear();
		putBack(c.prev, c.prevArrived, d);
		rematcher.rematch(c.bs, c.from);
		List<LedgerRecord> diverged = txs.commit();
		if (!diverged.isEmpty())
		{
			// the books were not a time-ordered replay before (stub or late-locked data): what the restore re-derived
			// is kept, the caller's journal doesn't list it
			state.stats.restoreDivergences += diverged.size();
		}
	}

	private void recomputeDropped()
	{
		state.dropped.clear();
		for (Set<String> ids : state.droppedBy.values())
		{
			state.dropped.addAll(ids);
		}
		decisionIndex.decisionsChanged();
	}

	void store(DecisionRecord d)
	{
		store(d, arrival(d.getId()));
	}

	void store(DecisionRecord d, long arrivedAt)
	{
		decisionIndex.decisionChanged(state.putDecision(d, arrivedAt), d);
	}

	/** The arrival the line of a choice being applied carries: when it is applied, unless a replay said otherwise. */
	private long arrival(String id)
	{
		Long at = state.arrivalOf.remove(id);
		return at != null ? at : state.now;
	}

	/** The version of a decision before this one (null: none) is in force again. */
	void putBack(DecisionRecord prev, long prevArrived, DecisionRecord d)
	{
		decisionIndex.decisionChanged(prev == null ? state.removeDecision(d.getId()) : state.putDecision(prev, prevArrived), prev);
	}

	/** The books a decision touches and the order key its effect starts at. */
	void scope(DecisionRecord d, Set<Book> bs, OKey[] from)
	{
		switch (d.getOp())
		{
			case REMATCH:
			{
				List<Integer> items = d.getItemId() == null ? null : Collections.singletonList(d.getItemId());
				bs.addAll(booksFor(d.getAccount(), items));
				lower(from, d.getSince() == null ? OKey.MIN : timeKey(d.getSince()));
				return;
			}
			case POLICY:
			{
				Rule r = d.getRule();
				List<Integer> items = r == null || r.getWhen() == null ? null : r.getWhen().getItems();
				bs.addAll(booksFor(d.getAccount(), items));
				boolean past = d.getApplyTo() == ApplyTo.FUTURE_AND_PAST;
				lower(from, past ? OKey.MIN : timeKey(d.getSince() != null ? d.getSince() : d.getMadeAt()));
				return;
			}
			case POOL_TRADE:
			case DELETE_TRADE:
			case INCLUDE_TRADE:
			{
				for (Src s : sources.fillsOf(d.getTradeId()))
				{
					bs.add(s.book);
					lower(from, s.key);
				}
				return;
			}
			default:
				break;
		}
		Src s = d.getRef() == null ? null : sources.src(d.getRef());
		if (s == null)
		{
			return;
		}
		bs.addAll(rematcher.decisionBooks(d));
		lower(from, DecisionIndex.isEventOp(d.getOp()) ? DecisionIndex.decisionKey(d) : s.key);
		if (!DecisionIndex.isEventOp(d.getOp()))
		{
			for (String r : d.getRefs())
			{
				Src x = sources.src(r);
				if (x != null)
				{
					lower(from, x.key);
				}
			}
		}
	}

	private static void lower(OKey[] from, OKey k)
	{
		from[0] = from[0] == null ? k : OKey.min(from[0], k);
	}

	/** A decision must apply cleanly before it is journaled (docs/v2/records.md §10.1). */
	private void validate(DecisionRecord d)
	{
		DecisionOp op = d.getOp();
		if (op == DecisionOp.REMATCH || op == DecisionOp.POLICY)
		{
			return;
		}
		if (op == DecisionOp.POOL_TRADE || op == DecisionOp.DELETE_TRADE || op == DecisionOp.INCLUDE_TRADE)
		{
			if (!state.trades.containsKey(d.getTradeId()) && sources.fillsOf(d.getTradeId()).isEmpty())
			{
				throw new LedgerException("unknown trade " + d.getTradeId());
			}
			return;
		}
		Src s = sources.src(d.getRef());
		if (s == null)
		{
			throw new LedgerException("unknown source " + d.getRef());
		}
		if (d.getFrom() < 0 || d.getTo() > s.qty || d.getFrom() >= d.getTo())
		{
			throw new LedgerException("units [" + d.getFrom() + "," + d.getTo() + ") out of range for " + d.getRef());
		}
		if (!s.usable)
		{
			throw new LedgerException(d.getRef() + " belongs to an excluded or deleted trade");
		}
		switch (op)
		{
			case MOVE:
			case WRITEOFF:
			case TRANSFER:
				if (!s.inflow)
				{
					throw new LedgerException(op.wire() + " needs inflow units: " + d.getRef());
				}
				for (Seg g : s.segs)
				{
					if (g.to > d.getFrom() && g.from < d.getTo() && !g.free())
					{
						throw new LedgerException("units of " + d.getRef() + " are not open");
					}
				}
				if (op == DecisionOp.TRANSFER && (d.getToAccount() == null || d.getToAccount().equals(s.account)))
				{
					throw new LedgerException("transfer needs another account");
				}
				break;
			case SWAP_REVERSE:
			case SWAP_REGULAR:
			case RECIPE:
			case PRODUCED:
				if (s.inflow)
				{
					throw new LedgerException(op.wire() + " needs outflow units: " + d.getRef());
				}
				for (String r : d.getRefs())
				{
					Src x = sources.src(r);
					if (x == null || !x.inflow || !x.usable)
					{
						throw new LedgerException("ref " + r + " is not a usable inflow");
					}
					if (op == DecisionOp.SWAP_REVERSE && x.key.compareTo(s.key) <= 0)
					{
						throw new LedgerException("a re-buy must come after the sale: " + r);
					}
				}
				if (op == DecisionOp.SWAP_REVERSE && !d.isCascade() && !d.getRefs().isEmpty())
				{
					long free = 0;
					for (String r : d.getRefs())
					{
						for (Seg g : sources.src(r).segs)
						{
							if (g.owner == null || coversTarget(g.owner, d))
							{
								free += g.qty();
							}
						}
					}
					if (free < d.getTo() - d.getFrom())
					{
						throw new LedgerException("the re-buys are already used by other sales (needs cascade)");
					}
				}
				break;
			default:
				break;
		}
	}

	private static boolean coversTarget(Tx t, DecisionRecord d)
	{
		for (Tx.L l : t.out)
		{
			if (l.src.ref.equals(d.getRef()) && l.from < d.getTo() && l.to > d.getFrom())
			{
				return true;
			}
		}
		return false;
	}
}
