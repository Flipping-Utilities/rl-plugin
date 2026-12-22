package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Pool;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * What a run's recalculation changes, saved so the ledger can be put back exactly when the run can't stand for one
 * by one (a second recalculation would not always re-derive the state before the run). The source and book maps are
 * copied up front; the books the recalculation changes (and their sources' units) are saved by
 * {@link Rematcher#rematch} once it knows them; transactions it releases are in {@code cmdDeactivated}, new ones in
 * {@code cmdCreated}.
 */
final class LedgerUndo
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final LedgerState state;
	final Map<String, Src> srcs;
	final Map<String, Book> books;
	final Map<String, Long> merch;
	final Map<Book, BookState> bookState = new IdentityHashMap<>();
	final Map<Src, SrcState> srcState = new IdentityHashMap<>();

	LedgerUndo(LedgerState state)
	{
		this.state = state;
		this.srcs = new HashMap<>(state.srcs);
		this.books = new HashMap<>(state.books);
		this.merch = new HashMap<>(state.merchProgress);
	}

	void save(Collection<Book> bs)
	{
		for (Book b : bs)
		{
			if (bookState.containsKey(b))
			{
				continue;
			}
			bookState.put(b, new BookState(b));
			for (Src s : b.srcs)
			{
				save(s);
			}
		}
	}

	private void save(Src s)
	{
		if (srcState.containsKey(s))
		{
			return;
		}
		Seg[] copy = new Seg[s.segs.size()];
		boolean[] indexed = new boolean[copy.length];
		for (int i = 0; i < copy.length; i++)
		{
			Seg g = s.segs.get(i);
			copy[i] = new Seg(s, g.from, g.to, g.pool, g.avail);
			copy[i].owner = g.owner;
			copy[i].reservedBy = g.reservedBy;
			indexed[i] = g.indexed;
		}
		srcState.put(s, new SrcState(copy, indexed, s.basePool, s.book, s.producer));
	}

	void restore()
	{
		state.reservations.clear();
		state.lateLots.clear();
		state.replaying = false;
		for (Tx t : state.cmdCreated)
		{
			t.active = false;
		}
		for (Tx t : state.cmdDeactivated)
		{
			t.active = true;
			state.active.put(t.id, t);
		}
		state.cmdCreated.clear();
		state.cmdDeactivated.clear();
		state.srcs.clear();
		state.srcs.putAll(srcs);
		state.books.clear();
		state.books.putAll(books);
		state.merchProgress.clear();
		state.merchProgress.putAll(merch);
		for (Map.Entry<Src, SrcState> e : srcState.entrySet())
		{
			Src s = e.getKey();
			SrcState st = e.getValue();
			s.segs.clear();
			for (Seg g : st.segs)
			{
				// fresh copies: the saved ones stay untouched if the same snapshot were restored again
				Seg c = new Seg(s, g.from, g.to, g.pool, g.avail);
				c.owner = g.owner;
				c.reservedBy = g.reservedBy;
				s.segs.add(c);
			}
			s.basePool = st.basePool;
			s.book = st.book;
			s.producer = st.producer;
		}
		for (Map.Entry<Book, BookState> e : bookState.entrySet())
		{
			Book b = e.getKey();
			BookState st = e.getValue();
			b.srcs.clear();
			b.srcs.addAll(st.srcs);
			b.setTxs(st.txs);
			b.poolEvents.clear();
			b.poolEvents.addAll(st.poolEvents);
			b.lastOutflow = st.lastOutflow;
			b.consumedTo = st.consumedTo;
			b.floor = st.floor;
			b.lateFrom = st.lateFrom;
			b.lateAnchors.clear();
			b.lateAnchors.addAll(st.lateAnchors);
			for (TreeSet<Seg> open : b.open.values())
			{
				open.clear();
			}
		}
		for (Map.Entry<Src, SrcState> e : srcState.entrySet())
		{
			Src s = e.getKey();
			boolean[] indexed = e.getValue().indexed;
			for (int i = 0; i < indexed.length; i++)
			{
				if (indexed[i])
				{
					Seg g = s.segs.get(i);
					g.src.book.open.get(g.pool).add(g);
					g.indexed = true;
				}
			}
		}
	}

	/** A book as {@link LedgerUndo#save} found it. */
	static final class BookState
	{
		final List<Src> srcs;
		final List<Tx> txs;
		final List<Book.PoolEvent> poolEvents;
		final OKey lastOutflow;
		final OKey consumedTo;
		final OKey floor;
		final OKey lateFrom;
		final List<String> lateAnchors;

		BookState(Book b)
		{
			srcs = new ArrayList<>(b.srcs);
			txs = new ArrayList<>(b.txs);
			poolEvents = new ArrayList<>(b.poolEvents);
			lastOutflow = b.lastOutflow;
			consumedTo = b.consumedTo;
			floor = b.floor;
			lateFrom = b.lateFrom;
			lateAnchors = new ArrayList<>(b.lateAnchors);
		}
	}

	/** A source's units (copies) and links as {@link LedgerUndo#save} found them. */
	private static final class SrcState
	{
		final Seg[] segs;
		/** Whether each of {@link #segs} was in the lot index. */
		final boolean[] indexed;
		final Pool basePool;
		final Book book;
		final Tx producer;

		SrcState(Seg[] segs, boolean[] indexed, Pool basePool, Book book, Tx producer)
		{
			this.segs = segs;
			this.indexed = indexed;
			this.basePool = basePool;
			this.book = book;
			this.producer = producer;
		}
	}
}
