package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.ProducedMode;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.TxState;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.ArrayList;
import java.util.List;

/** A transaction inside the engine (legs point at sources); {@link #toRecord} gives the journal record. */
final class Tx
{
	String id;
	TxKind kind;
	TxState state = TxState.CLOSED;
	Method method = Method.V2;
	Pool pool = Pool.FLIP;
	String account;
	String group;
	final List<L> in = new ArrayList<>(2);
	final List<L> out = new ArrayList<>(1);
	final List<L> mk = new ArrayList<>(0);
	Long cost;
	Long proceeds;
	long tax;
	long otherCost;
	long retained;
	Long profit;
	Long openedAt;
	long closedAt;
	WriteoffMode writeoffMode;
	String reason;
	ProducedMode producedMode;
	Long unitValue;
	RecipeNode tree;
	String provenance;
	String supersedes;
	String note;
	Long createdAt;
	String extra;
	/** Where the transaction sits in time order (the event that made it). */
	OKey eventKey;
	/** Decision whose short this transaction is (awaiting re-buy, or a closure of it). */
	String shortOf;
	boolean active;
	/** Recipes: the cost computed from the tree (null when a FIFO node found too few units). */
	Long costOverride;
	boolean costOverrideSet;
	/** Legacy (frozen v1) transactions: the journaled record, returned as is (legs on other components included). */
	TransactionRecord legacyRecord;
	/** Engine-made sources (craft lots, transfer legs) this transaction produces. */
	final List<Src> produces = new ArrayList<>(0);

	static final class L
	{
		final Src src;
		final long from;
		final long to;

		L(Src src, long from, long to)
		{
			this.src = src;
			this.from = from;
			this.to = to;
		}

		long qty()
		{
			return to - from;
		}

		Leg leg()
		{
			return Leg.of(src.ref, from, to);
		}
	}

	/** The latest of its event and the sources of its legs: a recalculation from that key or earlier re-makes it. */
	private OKey latest;

	/** {@link #latest}; only once its legs are complete (it is in a book). */
	OKey latest()
	{
		if (latest == null)
		{
			OKey k = eventKey;
			for (List<L> legs : java.util.Arrays.asList(in, out, mk))
			{
				for (L l : legs)
				{
					k = OKey.max(k, l.src.key);
				}
			}
			latest = k;
		}
		return latest;
	}

	boolean isLegacy()
	{
		return method == Method.LEGACY;
	}

	boolean isOpen()
	{
		return state == TxState.AWAITING_REBUY;
	}

	long outQty()
	{
		long n = 0;
		for (L l : out)
		{
			n += l.qty();
		}
		return n;
	}

	long inQty()
	{
		long n = 0;
		for (L l : in)
		{
			n += l.qty();
		}
		return n;
	}

	TransactionRecord toRecord()
	{
		if (legacyRecord != null)
		{
			return legacyRecord;
		}
		TransactionRecord.TransactionRecordBuilder b = TransactionRecord.builder()
			.id(id).account(account).group(group).type(kind).state(state).method(method).pool(pool)
			.cost(cost).proceeds(proceeds).tax(tax).otherCost(otherCost).retained(retained).profit(profit)
			.openedAt(openedAt).closedAt(closedAt).writeoffMode(writeoffMode).reason(reason)
			.producedMode(producedMode).unitValue(unitValue).tree(tree).provenance(provenance)
			.supersedes(supersedes).note(note).createdAt(createdAt).extra(extra);
		for (L l : in)
		{
			b.input(l.leg());
		}
		for (L l : out)
		{
			b.output(l.leg());
		}
		for (L l : mk)
		{
			b.make(l.leg());
		}
		return b.build();
	}

	@Override
	public String toString()
	{
		return id + ":" + kind.wire() + (active ? "" : "(void)");
	}
}
