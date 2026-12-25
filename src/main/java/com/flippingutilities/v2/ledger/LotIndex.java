package com.flippingutilities.v2.ledger;

import java.util.List;

/**
 * The index of open lots: every free, usable unit range ({@link Seg}) of an inflow source sits in its book's
 * {@link Book#open} set for its pool, which causal FIFO reads. Cutting, merging and removing sources keep it consistent.
 */
final class LotIndex
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final LedgerState state;

	LotIndex(LedgerState state)
	{
		this.state = state;
	}

	void removeSrc(Src s)
	{
		for (Seg g : s.segs)
		{
			unindex(g);
		}
		state.srcs.remove(s.ref);
		s.book.srcs.remove(s);
		if (state.undo != null)
		{
			state.undo.removed(s);
		}
	}

	void index(Seg g)
	{
		if (!g.indexed && g.free() && g.src.inflow && g.src.usable && g.pool != null && state.srcs.get(g.src.ref) == g.src)
		{
			state.touch(g.src);
			g.src.book.open.get(g.pool).add(g);
			g.indexed = true;
		}
	}

	void unindex(Seg g)
	{
		if (g.indexed)
		{
			state.touch(g.src);
			g.src.book.open.get(g.pool).remove(g);
			g.indexed = false;
		}
	}

	/**
	 * Cuts [a, b) out of a source, keeping the index consistent. The segments inside are returned unindexed: the
	 * caller changes them and must {@link #index} any it leaves free.
	 */
	List<Seg> cut(Src s, long a, long b)
	{
		state.touch(s);
		for (Seg g : s.segs)
		{
			if (g.to > a && g.from < b)
			{
				unindex(g);
			}
		}
		List<Seg> inside = s.cut(a, b);
		for (Seg g : s.segs)
		{
			if (!g.indexed && !containsSame(inside, g))
			{
				index(g);
			}
		}
		return inside;
	}

	private static boolean containsSame(List<Seg> l, Seg g)
	{
		for (Seg x : l)
		{
			if (x == g)
			{
				return true;
			}
		}
		return false;
	}

	void merge(Src s)
	{
		List<Seg> segs = s.segs;
		for (int i = segs.size() - 1; i > 0; i--)
		{
			Seg a = segs.get(i - 1);
			Seg b = segs.get(i);
			if (a.to == b.from && a.sameState(b))
			{
				state.touch(s);
				unindex(a);
				unindex(b);
				a.to = b.to;
				segs.remove(i);
				index(a);
			}
		}
	}
}
