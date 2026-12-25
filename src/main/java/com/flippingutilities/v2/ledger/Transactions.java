package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.ProducedMode;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The life of a transaction within a command: made ({@link #newTx}, {@link #finish}), activated (its units taken
 * from the open lots), released by a recalculation ({@link #deactivate}), and at the end of the command turned into
 * journal records ({@link #commit}): what was released and re-made identically keeps its id and writes nothing.
 */
final class Transactions
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final LedgerState state;
	private final LotIndex lots;
	private final Sources sources;

	Transactions(LedgerState state, LotIndex lots, Sources sources)
	{
		this.state = state;
		this.lots = lots;
		this.sources = sources;
	}

	Tx newTx(TxKind kind, String account, Book book, OKey eventKey)
	{
		Tx t = new Tx();
		t.kind = kind;
		t.account = account;
		t.group = state.groupOfScope(book.scope);
		t.eventKey = eventKey;
		return t;
	}

	/** Computes totals and activates the transaction (owns its units). */
	void finish(Tx t)
	{
		Long cost = 0L;
		for (Tx.L l : t.in)
		{
			Long v = l.src.value(l.from, l.to);
			cost = cost == null || v == null ? null : Math.addExact(cost, v);
		}
		if (t.costOverrideSet)
		{
			cost = t.costOverride;
		}
		Long proceeds = 0L;
		long tax = 0;
		for (Tx.L l : t.out)
		{
			Long v = l.src.value(l.from, l.to);
			proceeds = proceeds == null || v == null ? null : Math.addExact(proceeds, v);
			tax += l.src.taxShare(l.from, l.to);
		}
		Long opened = null;
		for (Tx.L l : t.in)
		{
			opened = opened == null ? l.src.orderTime : Math.min(opened, l.src.orderTime);
		}
		if (t.openedAt == null)
		{
			t.openedAt = opened;
		}
		if ((t.kind == TxKind.WRITEOFF || t.kind == TxKind.TRANSFER) && opened != null && t.closedAt < opened)
		{
			t.closedAt = opened; // chosen while the clock was behind: a result that ends before it begins can't be stored
		}
		t.tax = tax;
		switch (t.kind)
		{
			case WRITEOFF:
				t.cost = cost;
				t.proceeds = 0L;
				t.tax = 0;
				t.profit = t.writeoffMode == WriteoffMode.CLOSE ? Long.valueOf(0) : cost == null ? null : -(cost + t.otherCost);
				break;
			case TRANSFER:
				t.cost = cost;
				t.proceeds = cost;
				t.tax = 0;
				t.profit = cost == null ? null : 0L;
				break;
			case PRODUCED:
				t.proceeds = proceeds;
				if (proceeds == null)
				{
					t.cost = null;
				}
				else if (t.producedMode == ProducedMode.NONE)
				{
					t.cost = proceeds - tax;
				}
				else if (t.producedMode == ProducedMode.ZERO)
				{
					t.cost = 0L;
				}
				else
				{
					t.cost = t.unitValue == null ? null : Math.multiplyExact(t.unitValue, t.outQty());
				}
				t.profit = t.cost == null || proceeds == null ? null : proceeds - tax - t.cost;
				break;
			case REVERSE:
				t.proceeds = proceeds;
				if (t.isOpen())
				{
					t.cost = null;
					t.profit = null;
				}
				else
				{
					t.cost = cost;
					t.profit = cost == null || proceeds == null ? null : proceeds - tax - cost;
				}
				break;
			default:
				t.cost = cost;
				t.proceeds = proceeds;
				t.profit = cost == null || proceeds == null ? null : proceeds - tax - cost - t.otherCost + t.retained;
		}
		activate(t);
		state.cmdCreated.add(t);
	}

	private void activate(Tx t)
	{
		t.active = true;
		for (Tx.L l : t.in)
		{
			for (Seg g : lots.cut(l.src, l.from, l.to))
			{
				lots.unindex(g);
				g.owner = t;
				g.reservedBy = null;
			}
			l.src.book.addTx(t);
		}
		for (Tx.L l : t.out)
		{
			for (Seg g : lots.cut(l.src, l.from, l.to))
			{
				g.owner = t;
			}
			l.src.book.addTx(t);
		}
		if (t.id != null)
		{
			state.active.put(t.id, t);
		}
		countPolicy(t, +1);
	}

	private void countPolicy(Tx t, int sign)
	{
		if (t.provenance != null && t.provenance.startsWith("policy:") && t.pool == Pool.MERCH)
		{
			state.merchProgress.merge(t.provenance.substring(7), sign * t.inQty(), Long::sum);
		}
	}

	/** Releases a transaction's units (inputs back to lots in the pool they were taken from) and its crafted sources. */
	void deactivate(Tx t)
	{
		if (!t.active)
		{
			return;
		}
		t.active = false;
		countPolicy(t, -1);
		if (t.id != null)
		{
			state.active.remove(t.id);
			state.cmdDeactivated.add(t);
		}
		for (Tx.L l : t.in)
		{
			state.touch(l.src);
			for (Seg g : l.src.cut(l.from, l.to))
			{
				if (g.owner == t)
				{
					g.owner = null;
					lots.index(g);
				}
			}
			lots.merge(l.src);
			l.src.book.removeTx(t);
		}
		for (Tx.L l : t.out)
		{
			state.touch(l.src);
			for (Seg g : l.src.cut(l.from, l.to))
			{
				if (g.owner == t)
				{
					g.owner = null;
				}
			}
			lots.merge(l.src);
			l.src.book.removeTx(t);
		}
		for (Src p : t.produces)
		{
			if (state.srcs.get(p.ref) == p)
			{
				lots.removeSrc(p);
			}
		}
	}

	static List<Tx.L> legs(Tx t)
	{
		List<Tx.L> all = new ArrayList<>(t.in.size() + t.out.size() + t.mk.size());
		all.addAll(t.in);
		all.addAll(t.out);
		all.addAll(t.mk);
		return all;
	}

	/**
	 * Turns this command's changes into journal records: a transaction released and re-made identically keeps its id
	 * and writes nothing; the rest are voids and new transactions. Engine movements are written when they change.
	 */
	List<LedgerRecord> commit()
	{
		List<LedgerRecord> out = new ArrayList<>();
		Map<TransactionRecord, List<Tx>> removedBySig = new HashMap<>();
		List<Tx> removed = new ArrayList<>();
		for (Tx t : state.cmdDeactivated)
		{
			if (t.id != null && !t.active)
			{
				removed.add(t);
				removedBySig.computeIfAbsent(Reconciler.signature(t), k -> new ArrayList<>()).add(t);
			}
		}
		List<Tx> added = new ArrayList<>();
		for (Tx t : state.cmdCreated)
		{
			if (t.active && t.id == null)
			{
				added.add(t);
			}
		}
		Set<Tx> kept = Collections.newSetFromMap(new IdentityHashMap<>());
		List<Tx> fresh = new ArrayList<>();
		for (Tx t : added)
		{
			// nothing released (the usual in-order fill): no signature to build
			List<Tx> same = removedBySig.isEmpty() ? null : removedBySig.get(Reconciler.signature(t));
			if (same != null && !same.isEmpty())
			{
				Tx old = same.remove(0);
				kept.add(old);
				t.id = old.id;
				t.createdAt = old.createdAt;
				t.provenance = old.provenance;
				t.note = old.note;
				t.supersedes = old.supersedes;
				t.extra = old.extra;
			}
			else
			{
				t.id = state.ids.next();
				t.createdAt = state.now;
				fresh.add(t);
			}
			state.active.put(t.id, t);
		}
		for (Tx t : removed)
		{
			if (!kept.contains(t))
			{
				out.add(VoidRecord.builder().transactionId(t.id).at(state.now).reason(state.cmdWhy).by(state.cmdBy).build());
			}
		}
		supersede(fresh, removed, kept);
		// engine movements: write new / changed, tombstone retracted
		Map<String, MovementRecord> nowEngine = new HashMap<>();
		for (Tx t : added)
		{
			for (Src p : t.produces)
			{
				nowEngine.put(p.id, p.movement);
			}
		}
		Set<String> retracted = new TreeSet<>();
		for (Tx t : removed)
		{
			if (!kept.contains(t))
			{
				for (Src p : t.produces)
				{
					if (!nowEngine.containsKey(p.id) && !sources.hasSrc(p.ref))
					{
						retracted.add(p.id);
					}
				}
			}
		}
		for (String id : retracted)
		{
			MovementRecord last = state.engineMovements.remove(id);
			if (last != null)
			{
				state.retractedLots.add(id);
				out.add(last.toBuilder().deleted(true).modifiedAt(state.now).build());
			}
		}
		for (Map.Entry<String, MovementRecord> e : nowEngine.entrySet())
		{
			MovementRecord last = state.engineMovements.get(e.getKey());
			if (last == null || !Reconciler.sameEncoding(last, e.getValue()))
			{
				state.engineMovements.put(e.getKey(), e.getValue());
				// (one written before, or taken back: the site keeps the version it has unless this one says it is newer)
				out.add(last == null && !state.retractedLots.contains(e.getKey()) ? e.getValue()
					: e.getValue().toBuilder().modifiedAt(state.now).build());
			}
		}
		for (Tx t : fresh)
		{
			out.add(t.toRecord());
		}
		state.lastAdded.clear();
		state.lastAdded.addAll(fresh);
		state.lastRemoved.clear();
		for (Tx t : removed)
		{
			if (!kept.contains(t))
			{
				state.lastRemoved.add(t);
			}
		}
		state.cmdCreated.clear();
		state.cmdDeactivated.clear();
		return out;
	}

	/**
	 * Each fresh transaction supersedes the first released one (in release order) whose output units it shares. The
	 * released ones are indexed by output source, so a rematch releasing and making many transactions doesn't compare
	 * every pair.
	 */
	private static void supersede(List<Tx> fresh, List<Tx> removed, Set<Tx> kept)
	{
		if (fresh.isEmpty() || removed.isEmpty())
		{
			return;
		}
		Map<Src, List<Integer>> byOutput = new IdentityHashMap<>();
		for (int i = 0; i < removed.size(); i++)
		{
			Tx r = removed.get(i);
			if (kept.contains(r))
			{
				continue;
			}
			for (Tx.L x : r.out)
			{
				List<Integer> l = byOutput.computeIfAbsent(x.src, k -> new ArrayList<>());
				if (l.isEmpty() || l.get(l.size() - 1) != i)
				{
					l.add(i);
				}
			}
		}
		for (Tx t : fresh)
		{
			int first = Integer.MAX_VALUE;
			for (Tx.L y : t.out)
			{
				List<Integer> candidates = byOutput.get(y.src);
				if (candidates == null)
				{
					continue;
				}
				for (int i : candidates)
				{
					if (i >= first)
					{
						break;
					}
					if (sharesOutput(removed.get(i), t))
					{
						first = i;
						break;
					}
				}
			}
			if (first != Integer.MAX_VALUE)
			{
				t.supersedes = removed.get(first).id;
			}
		}
	}

	private static boolean sharesOutput(Tx a, Tx b)
	{
		for (Tx.L x : a.out)
		{
			for (Tx.L y : b.out)
			{
				if (x.src == y.src && x.from < y.to && y.from < x.to)
				{
					return true;
				}
			}
		}
		return false;
	}
}
