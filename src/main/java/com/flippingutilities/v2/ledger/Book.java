package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Pool;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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
	private final Set<Tx> txSet = new LinkedHashSet<>();
	/** Active transactions with at least one leg in this book (read-only: change it with addTx/removeTx/setTxs). */
	final Set<Tx> txs = Collections.unmodifiableSet(txSet);
	/**
	 * Event keys of {@link #txs}, counted: {@link #anyTxIn} without a pass over every transaction (a batch of decisions
	 * asks it per book per decision). A transaction's event key never changes once it is in a book.
	 */
	private final TreeMap<OKey, Integer> txKeys = new TreeMap<>();
	/** Transactions of {@link #txs} without an event key (none expected; {@link #anyTxIn} counts them as in range). */
	private int keyless;
	/**
	 * False only when no transaction of {@link #txs} awaits a re-buy, so the next buy needn't look for open shorts.
	 * Set when one that does joins (a transaction's state never changes once it is in a book); cleared by the scan.
	 */
	boolean mayHaveShorts;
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
	/**
	 * Open lots of trades that another account here has too, under the same ids: a player's 1.x file was copied to another name. A source
	 * has one owner, the account that was opened first. These only say what this one has in stock, and never become sources: every command
	 * of the account is a recalculation while there are some ({@code Ledger.needsRecalculation}). Null: none.
	 */
	Stubs twins;

	Book(String scope, int item)
	{
		this.scope = scope;
		this.item = item;
		for (Pool p : Pool.values())
		{
			open.put(p, new TreeSet<>(Seg.LOT_ORDER));
		}
	}

	void addTx(Tx t)
	{
		if (!txSet.add(t))
		{
			return;
		}
		if (t.eventKey == null)
		{
			keyless++;
		}
		else
		{
			txKeys.merge(t.eventKey, 1, Integer::sum);
		}
		if (t.isOpen())
		{
			mayHaveShorts = true;
		}
	}

	void removeTx(Tx t)
	{
		if (!txSet.remove(t))
		{
			return;
		}
		if (t.eventKey == null)
		{
			keyless--;
		}
		else
		{
			txKeys.computeIfPresent(t.eventKey, (k, n) -> n == 1 ? null : n - 1);
		}
	}

	/** Replaces the transactions (an undo puts a saved list back). */
	void setTxs(Collection<Tx> ts)
	{
		txSet.clear();
		txKeys.clear();
		keyless = 0;
		for (Tx t : ts)
		{
			addTx(t);
		}
	}

	/** Whether a transaction of this book has its event key in {@code [from, to)}. */
	boolean anyTxIn(OKey from, OKey to)
	{
		if (keyless > 0)
		{
			return true;
		}
		OKey k = txKeys.ceilingKey(from);
		return k != null && k.compareTo(to) < 0;
	}

	/** {@code LedgerInvariants}: null when the key index and the shorts flag agree with {@link #txs}, else what doesn't. */
	String txIndexProblem()
	{
		TreeMap<OKey, Integer> keys = new TreeMap<>();
		int noKey = 0;
		boolean open = false;
		for (Tx t : txSet)
		{
			if (t.eventKey == null)
			{
				noKey++;
			}
			else
			{
				keys.merge(t.eventKey, 1, Integer::sum);
			}
			open |= t.isOpen();
		}
		if (!keys.equals(txKeys) || noKey != keyless)
		{
			return "event key index out of sync";
		}
		return open && !mayHaveShorts ? "an open short isn't flagged" : null;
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
