package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Pool;
import java.util.Comparator;

/**
 * A run of units {@code [from, to)} of one source with the same state. Inflow units carry a pool and the time they
 * are available from (a move changes both); they are free, reserved by a decision during a replay, or used by a
 * transaction. Outflow units are covered by a transaction or not (a missing buy).
 */
final class Seg
{
	/** Lot order: available time, then the source's tie-breaks, then the unit. */
	static final Comparator<Seg> LOT_ORDER = (a, b) -> {
		int c = Long.compare(a.avail, b.avail);
		if (c != 0)
		{
			return c;
		}
		OKey ka = a.src.key;
		OKey kb = b.src.key;
		c = Long.compare(ka.created, kb.created);
		if (c != 0)
		{
			return c;
		}
		c = ka.id.compareTo(kb.id);
		if (c != 0)
		{
			return c;
		}
		c = Integer.compare(ka.seq, kb.seq);
		if (c != 0)
		{
			return c;
		}
		c = Long.compare(ka.time, kb.time);
		if (c != 0)
		{
			return c;
		}
		c = a.src.ref.compareTo(b.src.ref);
		if (c != 0)
		{
			return c;
		}
		return Long.compare(a.from, b.from);
	};

	final Src src;
	long from;
	long to;
	Pool pool;
	long avail;
	Tx owner;
	String reservedBy;
	boolean indexed;

	Seg(Src src, long from, long to, Pool pool, long avail)
	{
		this.src = src;
		this.from = from;
		this.to = to;
		this.pool = pool;
		this.avail = avail;
	}

	long qty()
	{
		return to - from;
	}

	boolean free()
	{
		return owner == null && reservedBy == null;
	}

	/** Causality: the lot (available from {@link #avail}) may fund an outflow ordered at {@code out}. */
	boolean availableFor(OKey out)
	{
		if (avail != out.time)
		{
			return avail < out.time;
		}
		// same instant: inflows first (an inflow event compares by its full key)
		return out.cls != OKey.INFLOW || src.key.compareTo(out) <= 0;
	}

	boolean sameState(Seg o)
	{
		return owner == o.owner && pool == o.pool && avail == o.avail
			&& (reservedBy == null ? o.reservedBy == null : reservedBy.equals(o.reservedBy));
	}

	@Override
	public String toString()
	{
		return src.ref + "[" + from + "," + to + ")" + (pool == null ? "" : pool.wire()) + (owner == null ? "" : "@" + owner.id);
	}
}
