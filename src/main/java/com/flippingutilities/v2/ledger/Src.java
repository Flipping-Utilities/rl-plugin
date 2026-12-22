package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.MovementKind;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.Shares;
import java.util.ArrayList;
import java.util.List;

/** A fact source in the engine: one fill record or one movement, with its units' segments. */
final class Src
{
	final String ref;
	/** Trade id for fills, movement id for movements. */
	final String id;
	final boolean fill;
	final String account;
	final int item;
	final boolean inflow;
	final long qty;
	/** Before tax; null = unknown. */
	final Long total;
	final long tax;
	final OKey key;
	final long orderTime;
	/** Late-data reference time: atMax for fills, a for movements. */
	final long lateTime;
	final long arrivedAt;
	final Quality quality;
	final MovementKind movementKind;
	final MovementRecord movement;
	/** Engine-made sources (craft lots, transfer legs): the transaction that made them. */
	Tx producer;
	Book book;
	boolean usable = true;
	/** Pool the units land in, from the precedence rules (inflows). */
	Pool basePool = Pool.FLIP;
	/** The units' segments, in unit order (cut at every boundary a transaction or lot uses). */
	final List<Seg> segs = new ArrayList<>(1);

	Src(String ref, String id, boolean fill, String account, int item, boolean inflow, long qty, Long total, long tax,
		OKey key, long lateTime, long arrivedAt, Quality quality, MovementKind movementKind, MovementRecord movement)
	{
		this.ref = ref;
		this.id = id;
		this.fill = fill;
		this.account = account;
		this.item = item;
		this.inflow = inflow;
		this.qty = qty;
		this.total = total;
		this.tax = tax;
		this.key = key;
		this.orderTime = key.time;
		this.lateTime = lateTime;
		this.arrivedAt = arrivedAt;
		this.quality = quality;
		this.movementKind = movementKind;
		this.movement = movement;
	}

	Long value(long from, long to)
	{
		return total == null ? null : Shares.share(total, from, to, qty);
	}

	long taxShare(long from, long to)
	{
		return Shares.share(tax, from, to, qty);
	}

	boolean engineMade()
	{
		return producer != null;
	}

	/** Splits segments so that {@code a} and {@code b} are boundaries; returns the segments inside [a, b). */
	List<Seg> cut(long a, long b)
	{
		List<Seg> out = new ArrayList<>(2);
		for (int i = 0; i < segs.size(); i++)
		{
			Seg s = segs.get(i);
			if (s.to <= a || s.from >= b)
			{
				continue;
			}
			if (s.from < a)
			{
				Seg left = copy(s, s.from, a);
				s.from = a;
				segs.add(i, left);
				i++;
			}
			if (s.to > b)
			{
				Seg right = copy(s, b, s.to);
				s.to = b;
				segs.add(i + 1, right);
			}
			out.add(s);
		}
		return out;
	}

	static Seg copy(Seg s, long from, long to)
	{
		Seg c = new Seg(s.src, from, to, s.pool, s.avail);
		c.owner = s.owner;
		c.reservedBy = s.reservedBy;
		return c;
	}

	long uncovered()
	{
		long n = 0;
		for (Seg s : segs)
		{
			if (s.owner == null)
			{
				n += s.qty();
			}
		}
		return n;
	}

	@Override
	public String toString()
	{
		return ref;
	}
}
