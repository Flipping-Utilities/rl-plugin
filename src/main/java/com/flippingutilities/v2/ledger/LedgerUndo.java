package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Pool;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * What a recalculation changes, saved so the ledger can be put back exactly when it can't stand: a recipe that nothing can fund, or a
 * run of a batch that isn't what its lines give one by one. (A second recalculation wouldn't always re-derive the state before: it
 * doesn't know which results of other sales the first one released.)
 *
 * <p>A recalculation reaches few of the lots of a large history, so they aren't copied up front. A source is saved right before its units
 * change ({@link #touch}), a book when the recalculation knows it changes it ({@link #save}); sources that come and go are listed
 * ({@link #added}, {@link #removed}); transactions it releases are in {@code cmdDeactivated}, new ones in {@code cmdCreated}.</p>
 */
final class LedgerUndo
{
	/** Tests: what was put back is compared with a picture of the whole ledger. */
	static volatile boolean check;

	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final LedgerState state;
	private final Map<String, Long> merch;
	/** Whether a recipe that nothing could fund is worth another try: what is put back didn't change. */
	private final Map<LedgerState.Unfunded, Boolean> unfunded = new IdentityHashMap<>();
	private final Map<Src, Set<Book>> wanting;
	final Map<Book, BookState> bookState = new IdentityHashMap<>();
	private final Map<Src, SrcState> srcState = new IdentityHashMap<>();
	/** Sources made or taken away, in order; {@link #lotAdded} says which. */
	private final List<Src> lots = new ArrayList<>();
	private final List<Boolean> lotAdded = new ArrayList<>();
	private final List<String> newBooks = new ArrayList<>();
	private final Map<String, Object> picture;

	LedgerUndo(LedgerState state)
	{
		this.state = state;
		this.merch = new HashMap<>(state.merchProgress);
		state.unfunded.values().forEach(u -> unfunded.put(u, u.changed));
		this.wanting = new LinkedHashMap<>(state.wanting);
		this.picture = check ? picture(state) : null;
	}

	/** The books a recalculation is about to change. */
	void save(Collection<Book> bs)
	{
		bs.forEach(this::save);
	}

	void save(Book b)
	{
		if (!bookState.containsKey(b))
		{
			bookState.put(b, new BookState(b));
		}
	}

	void newBook(String key)
	{
		newBooks.add(key);
	}

	void added(Src s)
	{
		lots.add(s);
		lotAdded.add(true);
	}

	void removed(Src s)
	{
		lots.add(s);
		lotAdded.add(false);
	}

	/** The units of a source are about to change (or whether they are in the lot index). */
	void touch(Src s)
	{
		if (srcState.containsKey(s))
		{
			return;
		}
		List<Seg> copy = new ArrayList<>(s.segs.size());
		boolean[] indexed = new boolean[s.segs.size()];
		for (int i = 0; i < indexed.length; i++)
		{
			Seg g = s.segs.get(i);
			copy.add(Src.copy(g, g.from, g.to));
			indexed[i] = g.indexed;
		}
		srcState.put(s, new SrcState(copy, indexed, s.basePool));
	}

	/** Puts everything back, once. */
	void restore()
	{
		state.reservations.clear();
		state.lateLots.clear();
		state.replaying = false;
		for (Tx t : state.cmdCreated)
		{
			t.active = false;
			books(t, false);
		}
		for (Tx t : state.cmdDeactivated)
		{
			t.active = true;
			state.active.put(t.id, t);
			books(t, true);
		}
		state.cmdCreated.clear();
		state.cmdDeactivated.clear();
		state.merchProgress.clear();
		state.merchProgress.putAll(merch);
		unfunded.forEach((u, changed) -> u.changed = changed);
		state.wanting.clear();
		state.wanting.putAll(wanting);
		for (Src s : srcState.keySet())
		{
			for (Seg g : s.segs)
			{
				if (g.indexed)
				{
					s.book.open.get(g.pool).remove(g);
					g.indexed = false;
				}
			}
		}
		for (int i = lots.size() - 1; i >= 0; i--)
		{
			Src s = lots.get(i);
			if (lotAdded.get(i))
			{
				state.srcs.remove(s.ref);
				s.book.srcs.remove(s);
			}
			else
			{
				state.srcs.put(s.ref, s);
				s.book.srcs.add(s);
			}
		}
		srcState.forEach((s, was) ->
		{
			s.segs.clear();
			s.segs.addAll(was.segs);
			s.basePool = was.basePool;
			for (int i = 0; i < was.indexed.length; i++)
			{
				if (was.indexed[i])
				{
					Seg g = was.segs.get(i);
					s.book.open.get(g.pool).add(g);
					g.indexed = true;
				}
			}
		});
		bookState.forEach((b, was) ->
		{
			b.poolEvents.clear();
			b.poolEvents.addAll(was.poolEvents);
			b.lastOutflow = was.lastOutflow;
			b.consumedTo = was.consumedTo;
			b.floor = was.floor;
			b.lateFrom = was.lateFrom;
			b.lateAnchors.clear();
			b.lateAnchors.addAll(was.lateAnchors);
		});
		newBooks.forEach(state.books::remove);
		if (picture != null)
		{
			compare(picture, picture(state));
		}
	}

	private static void books(Tx t, boolean in)
	{
		for (List<Tx.L> legs : Arrays.asList(t.in, t.out))
		{
			for (Tx.L l : legs)
			{
				if (in)
				{
					l.src.book.addTx(t);
				}
				else
				{
					l.src.book.removeTx(t);
				}
			}
		}
	}

	private static void compare(Map<String, Object> was, Map<String, Object> is)
	{
		if (!was.equals(is))
		{
			Map<String, Object> gone = new TreeMap<>(was);
			gone.entrySet().removeAll(is.entrySet());
			is.entrySet().removeAll(was.entrySet());
			throw new IllegalStateException("not put back: " + gone + " is " + is);
		}
	}

	/** Everything a recalculation reads, by what it belongs to. */
	private static Map<String, Object> picture(LedgerState state)
	{
		Map<String, Object> out = new TreeMap<>();
		state.srcs.forEach((ref, s) ->
		{
			List<Object> x = new ArrayList<>(Arrays.asList(System.identityHashCode(s), s.book.key(), s.usable, s.basePool));
			for (Seg g : s.segs)
			{
				x.add(g + " " + g.pool + " " + g.avail + " " + (g.owner == null ? 0 : System.identityHashCode(g.owner)) + " " + g.reservedBy
					+ " " + g.indexed);
			}
			out.put("lot " + ref, x);
		});
		state.books.forEach((key, b) ->
		{
			Set<Integer> txs = new TreeSet<>();
			b.txs.forEach(t -> txs.add(System.identityHashCode(t)));
			out.put("book " + key, Arrays.asList(b.srcs.toString(), txs, b.open.toString(), new ArrayList<>(b.poolEvents), b.lastOutflow,
				b.consumedTo, b.floor, String.valueOf(b.lateFrom), b.lateAnchors.toString(), String.valueOf(b.txIndexProblem())));
		});
		state.active.forEach((id, t) -> out.put("result " + id, System.identityHashCode(t) + " " + t.active));
		state.unfunded.forEach((id, u) -> out.put("unfunded " + id, u.changed));
		state.wanting.forEach((s, books) -> out.put("wanting " + s, new HashSet<>(books)));
		out.put("progress", new HashMap<>(state.merchProgress));
		return out;
	}

	/** A book as {@link LedgerUndo#save} found it, without its sources and transactions. */
	static final class BookState
	{
		final List<Book.PoolEvent> poolEvents;
		private final OKey lastOutflow;
		private final OKey consumedTo;
		private final OKey floor;
		private final OKey lateFrom;
		private final List<String> lateAnchors;

		private BookState(Book b)
		{
			poolEvents = new ArrayList<>(b.poolEvents);
			lastOutflow = b.lastOutflow;
			consumedTo = b.consumedTo;
			floor = b.floor;
			lateFrom = b.lateFrom;
			lateAnchors = new ArrayList<>(b.lateAnchors);
		}
	}

	/** A source's units (copies) as {@link LedgerUndo#touch} found them. */
	private static final class SrcState
	{
		final List<Seg> segs;
		/** Whether each of {@link #segs} was in the lot index. */
		final boolean[] indexed;
		final Pool basePool;

		SrcState(List<Seg> segs, boolean[] indexed, Pool basePool)
		{
			this.segs = segs;
			this.indexed = indexed;
			this.basePool = basePool;
		}
	}
}
