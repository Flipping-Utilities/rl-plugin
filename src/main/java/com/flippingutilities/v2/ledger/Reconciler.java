package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxState;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * When two transactions are the same result, and giving a rebuilt ledger's transactions the ids they were journaled
 * with. The content key ({@link #signature}) ignores ids and bookkeeping fields; a component rebuild maps what it
 * derives onto the stored transactions by content ({@link #adoptStoredIds}) and reports the rest as divergences.
 */
final class Reconciler
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final LedgerState state;

	Reconciler(LedgerState state)
	{
		this.state = state;
	}

	/** Result of mapping a rebuilt ledger onto the transactions the journal holds. */
	static final class Reconcile
	{
		int adopted;
		/** Stored active transactions the rebuild didn't produce: to void. */
		final List<String> orphanIds = new ArrayList<>();
		/** Rebuilt transactions the journal doesn't have: to write. */
		final List<TransactionRecord> missing = new ArrayList<>();
	}

	/**
	 * Renames the rebuilt active transactions to the ids of identical stored ones (by content). Differences are
	 * divergences (an engine change or a lost line); the caller journals the repair.
	 */
	Reconcile adoptStoredIds(Collection<TransactionRecord> stored)
	{
		Reconcile r = new Reconcile();
		// equal records first (no encoding: a replay of a long history holds thousands); what is left is matched by
		// signature (the encoded content), as before
		Map<TransactionRecord, List<TransactionRecord>> byContent = new HashMap<>();
		for (TransactionRecord x : stored)
		{
			byContent.computeIfAbsent(content(x), k -> new ArrayList<>()).add(x);
		}
		List<Tx> mine = new ArrayList<>(state.active.values());
		state.active.clear();
		List<Tx> rest = new ArrayList<>();
		for (Tx t : mine)
		{
			List<TransactionRecord> same = byContent.get(content(t.toRecord()));
			if (same != null && !same.isEmpty())
			{
				adopt(t, same.remove(0));
				r.adopted++;
			}
			else
			{
				rest.add(t);
			}
		}
		Map<TransactionRecord, List<TransactionRecord>> bySig = new HashMap<>();
		for (List<TransactionRecord> left : byContent.values())
		{
			for (TransactionRecord x : left)
			{
				bySig.computeIfAbsent(signature(x), k -> new ArrayList<>()).add(x);
			}
		}
		for (Tx t : rest)
		{
			List<TransactionRecord> same = bySig.get(signature(t));
			if (same != null && !same.isEmpty())
			{
				adopt(t, same.remove(0));
				r.adopted++;
			}
			else
			{
				r.missing.add(t.toRecord());
			}
		}
		for (Tx t : mine)
		{
			state.active.put(t.id, t);
		}
		for (List<TransactionRecord> left : bySig.values())
		{
			for (TransactionRecord x : left)
			{
				r.orphanIds.add(x.getId());
			}
		}
		return r;
	}

	private static void adopt(Tx t, TransactionRecord x)
	{
		t.id = x.getId();
		t.createdAt = x.getCreatedAt();
		t.provenance = x.getProvenance();
		t.note = x.getNote();
		t.supersedes = x.getSupersedes();
		t.extra = x.getExtra();
	}

	/** What {@link #signature} encodes, as a record: equal records have equal signatures. */
	private static TransactionRecord content(TransactionRecord x)
	{
		return x.toBuilder().id("x").createdAt(null).supersedes(null).provenance(null).note(null).extra(null).build();
	}

	/**
	 * The content key two transactions share exactly when their encoded lines are equal once the identity and
	 * bookkeeping fields are cleared (what used to be compared as JSON strings, without encoding). With {@code extra}
	 * cleared, the codec writes every other field injectively (RecordCodecCompletenessTest checks it drops none), except
	 * a null state or pool, which it writes like closed or flip: those are normalized here.
	 */
	static TransactionRecord signature(TransactionRecord x)
	{
		return x.toBuilder().id("x").createdAt(null).supersedes(null).provenance(null).note(null).extra(null)
			.state(x.getState() == null ? TxState.CLOSED : x.getState())
			.pool(x.getPool() == null ? Pool.FLIP : x.getPool())
			.build();
	}

	/** Content of a transaction without identity/bookkeeping fields: equal signature = the same locked result. */
	static TransactionRecord signature(Tx t)
	{
		return signature(t.toRecord());
	}

	static boolean same(DecisionRecord a, DecisionRecord b)
	{
		return a != null && sameEncoding(a, b);
	}

	/**
	 * Whether two records journal the same line. Equal records always do (the encoding is a function of the fields), so
	 * that common case skips the encoding; unequal ones still compare encoded, because a few unequal records encode the
	 * same (an {@code extra} key the record also has, a null that decodes to a default).
	 */
	static boolean sameEncoding(LedgerRecord a, LedgerRecord b)
	{
		return a.equals(b) || RecordCodec.encode(a).equals(RecordCodec.encode(b));
	}
}
