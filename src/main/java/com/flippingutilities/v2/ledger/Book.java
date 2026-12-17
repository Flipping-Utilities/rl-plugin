package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Pool;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** One matching book: an account (or an account group) and an item. */
final class Book
{
	final String scope;
	final int item;
	final TreeSet<Src> srcs = new TreeSet<>((a, b) -> {
		int c = a.key.compareTo(b.key);
		return c != 0 ? c : a.ref.compareTo(b.ref);
	});
	final Map<Pool, TreeSet<Seg>> open = new EnumMap<>(Pool.class);
	/** Active transactions with at least one leg in this book. */
	final Set<Tx> txs = new LinkedHashSet<>();
	/** Pool changes at a point in time (moves, displaced buys of reverse flips). */
	final List<PoolEvent> poolEvents = new ArrayList<>();
	/** Highest order key of an outflow matched so far (late-data detection). */
	OKey lastOutflow = OKey.MIN;
	/**
	 * Highest order key of a sale whose recipe took (or tried to take) this book's units by FIFO: recipe ingredient use
	 * is an outflow of the ingredient's book, so a late fact before it must recalculate (review B3). Never lowered
	 * (conservative: at worst an in-order fact takes the recalculation path).
	 */
	OKey consumedTo = OKey.MIN;
	/** Lower bound for {@link #lastOutflow} from outflows not loaded (derived state of a stub book). */
	OKey floor = OKey.MIN;
	/** Late facts beyond the auto window, not yet recalculated: earliest key and their anchors (trade/movement ids). */
	OKey lateFrom;
	final Set<String> lateAnchors = new TreeSet<>();
	/** Whether every fact of the book is loaded (false = seeded from derived state: open lots only). */
	boolean hydrated = true;
	/**
	 * Seeded open lots not turned into sources yet (compact form), or null. While set, the book has no sources and no
	 * indexed lots; {@code Ledger.hydrate} replaces it with them before anything reads the book's lots.
	 */
	Stubs stubs;

	Book(String scope, int item)
	{
		this.scope = scope;
		this.item = item;
		for (Pool p : Pool.values())
		{
			open.put(p, new TreeSet<>(Seg.LOT_ORDER));
		}
	}

	static String key(String scope, int item)
	{
		return scope + "#" + item;
	}

	String key()
	{
		return key(scope, item);
	}

	static final class PoolEvent
	{
		final OKey at;
		final Src src;
		final long from;
		final long to;
		final Pool pool;
		/** New available time, or null to keep it. */
		final Long avail;
		final String decision;

		PoolEvent(OKey at, Src src, long from, long to, Pool pool, Long avail, String decision)
		{
			this.at = at;
			this.src = src;
			this.from = from;
			this.to = to;
			this.pool = pool;
			this.avail = avail;
			this.decision = decision;
		}
	}

	@Override
	public String toString()
	{
		return key();
	}
}
