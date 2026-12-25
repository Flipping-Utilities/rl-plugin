package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.TradeRecord;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Facts: trades, fills and movements. A new fact is registered as a source in its book; in order (later than every
 * outflow already matched in the book) it is matched at the frontier, late within the auto window it recalculates its
 * book, later than that it is matched where it lands and its book is marked late. A trade whose flags change, or an
 * account whose freeze cutover moves, recalculates the books of the sources it touches.
 */
final class Facts
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final LedgerState state;
	private final LotIndex lots;
	private final Sources sources;
	private final Policies policies;
	private final LegacyFreeze legacy;
	private final DecisionIndex decisionIndex;
	private final Matcher matcher;
	private final Rematcher rematcher;

	Facts(LedgerState state, LotIndex lots, Sources sources, DecisionIndex decisionIndex, Policies policies, LegacyFreeze legacy,
		Matcher matcher, Rematcher rematcher)
	{
		this.decisionIndex = decisionIndex;
		this.state = state;
		this.lots = lots;
		this.sources = sources;
		this.policies = policies;
		this.legacy = legacy;
		this.matcher = matcher;
		this.rematcher = rematcher;
	}

	void onFill(FillRecord f, long arrivedAt)
	{
		String ref = f.ref();
		if (sources.hasSrc(ref))
		{
			return; // immutable: a duplicate line changes nothing
		}
		state.stats.facts++;
		TradeRecord t = state.trades.get(f.getTradeId());
		long created = t != null ? t.getCreatedAt() : f.getAtMin();
		boolean inflow = f.isBuy();
		OKey key = new OKey(f.orderTime(), inflow ? OKey.INFLOW : OKey.OUTFLOW, created, f.getTradeId(), f.getSeq());
		Src s = new Src(ref, f.getTradeId(), true, state.accountId(f.getAccount()), f.getItemId(), inflow, f.getQty(), f.getSpent(),
			f.tax(), key, f.getAtMax(), arrivedAt, f.getQuality(), null, null);
		s.usable = policies.tradeUsable(f.getTradeId()) && !state.frozen(s);
		addFact(s);
	}

	void onTrade(TradeRecord t)
	{
		if (state.isAnothers(t))
		{
			return;
		}
		TradeRecord old = state.trades.put(t.getId(), t);
		if (old == null)
		{
			// usually the trade line comes first; if its fills came first, apply its flags now
			List<Src> fills = sources.fillsOf(t.getId());
			if (!fills.isEmpty() && (fills.get(0).usable != policies.tradeUsable(t.getId()) || t.getPool() != null))
			{
				retradeAndRematch(t.getId(), "delete", null);
			}
			return;
		}
		boolean usableBefore = !old.isExcluded() && !old.isDeleted();
		boolean usableNow = !t.isExcluded() && !t.isDeleted();
		if (usableBefore != usableNow || old.getPool() != t.getPool())
		{
			retradeAndRematch(t.getId(), "delete", null);
		}
	}

	private void retradeAndRematch(String tradeId, String why, String by)
	{
		List<Src> fills = sources.fillsOf(tradeId);
		if (fills.isEmpty())
		{
			return;
		}
		OKey from = null;
		Set<Book> bs = new LinkedHashSet<>();
		for (Src s : fills)
		{
			from = from == null ? s.key : OKey.min(from, s.key);
			bs.add(s.book);
		}
		state.cmdWhy = why;
		state.cmdBy = by;
		for (Src s : fills)
		{
			s.usable = policies.tradeUsable(tradeId) && !state.frozen(s);
		}
		rematcher.rematch(bs, from);
	}

	void onMovement(MovementRecord m, long arrivedAt)
	{
		if (m.getOrigin() == Origin.ENGINE)
		{
			return; // derived: the engine re-creates it from its producer
		}
		MovementRecord old = state.movements.get(m.getId());
		if (old != null && Reconciler.sameEncoding(old, m))
		{
			return;
		}
		state.movements.put(m.getId(), m);
		if (old != null)
		{
			// an edit or delete: replace the source and recalculate from the earlier of both times
			Src prev = sources.src(m.ref());
			Set<Book> bs = new LinkedHashSet<>();
			OKey from = OKey.MIN;
			if (prev != null)
			{
				bs.add(prev.book);
				from = prev.key;
				prev.usable = false;
				lots.removeSrc(prev);
			}
			Src next = m.isDeleted() ? null : sources.movementSrc(m, arrivedAt);
			if (next != null)
			{
				registerSrc(next);
				bs.add(next.book);
				from = prev == null ? next.key : OKey.min(from, next.key);
			}
			state.cmdWhy = "delete";
			if (!bs.isEmpty())
			{
				rematcher.rematch(bs, from);
			}
			return;
		}
		if (m.isDeleted())
		{
			return;
		}
		state.stats.facts++;
		addFact(sources.movementSrc(m, arrivedAt));
	}

	/** A new fact: in order → frontier processing; late → auto-recalculate within the window, else lock + suggest. */
	private void addFact(Src s)
	{
		registerSrc(s);
		if (!s.usable)
		{
			return;
		}
		Book b = s.book;
		DecisionRecord made = decisionIndex.followed(s);
		if (made != null && (s.key.compareTo(b.lastOutflow) > 0 || s.arrivedAt - s.lateTime <= state.autoRematchWindowMs))
		{
			// one more part of an order the player said how it was made: as if the recipe was chosen for it now
			state.cmdWhy = "decision";
			state.cmdBy = made.getId();
			Set<Book> bs = new LinkedHashSet<>(rematcher.decisionBooks(made));
			bs.add(b);
			rematcher.rematch(bs, s.key);
			return;
		}
		if (s.key.compareTo(b.lastOutflow) > 0)
		{
			state.stats.fastPath++;
			process(s);
			return;
		}
		long lateness = s.arrivedAt - s.lateTime;
		if (lateness <= state.autoRematchWindowMs)
		{
			state.stats.lateAuto++;
			state.cmdWhy = "late";
			rematcher.rematch(Collections.singleton(b), s.key);
			return;
		}
		state.stats.lateLocked++;
		// a cost the player enters for an old sale is backdated on purpose: it isn't a late trade to recalculate for
		if (s.movement == null || s.movement.getOrigin() != Origin.USER)
		{
			b.lateFrom = b.lateFrom == null ? s.key : OKey.min(b.lateFrom, s.key);
			b.lateAnchors.add(s.id);
		}
		if (s.inflow)
		{
			matcher.onInflow(s);
			matcher.fillGaps(b, s.key);
		}
		else
		{
			matcher.onOutflow(s);
		}
	}

	private void process(Src s)
	{
		if (s.inflow)
		{
			matcher.onInflow(s);
		}
		else
		{
			matcher.onOutflow(s);
			if (s.key.compareTo(s.book.lastOutflow) > 0)
			{
				s.book.lastOutflow = s.key;
			}
		}
	}

	private void registerSrc(Src s)
	{
		if (!s.inflow)
		{
			state.lastNewOutflows.add(s);
		}
		state.srcs.put(s.ref, s);
		Book b = sources.book(state.scopeOf(s.account), s.item);
		s.book = b;
		b.srcs.add(s);
		state.newLot(s);
		if (s.inflow)
		{
			s.basePool = policies.resolvePool(s);
		}
		Seg seg = new Seg(s, 0, s.qty, s.inflow ? s.basePool : null, s.orderTime);
		s.segs.add(seg);
		lots.index(seg);
		legacy.applyClaims(s);
	}

	/** A changed cutover re-evaluates the account's outflows and recalculates its books from the earlier cutover. */
	void refreeze(AccountRecord old, AccountRecord now)
	{
		Long a = old == null ? null : old.getFrozenBefore();
		Long b = now.getFrozenBefore();
		if (Objects.equals(a, b))
		{
			return;
		}
		OKey from = null;
		Set<Book> bs = new LinkedHashSet<>();
		for (Src s : state.srcs.values())
		{
			if (!s.inflow && now.getId().equals(s.account) && !s.engineMade())
			{
				boolean usable = (s.fill ? policies.tradeUsable(s.id) : !(s.movement != null && s.movement.isDeleted())) && !state.frozen(s);
				if (usable != s.usable)
				{
					s.usable = usable;
					bs.add(s.book);
					from = from == null ? s.key : OKey.min(from, s.key);
				}
			}
		}
		if (!bs.isEmpty())
		{
			state.cmdWhy = "rematch";
			rematcher.rematch(bs, from);
		}
	}
}
