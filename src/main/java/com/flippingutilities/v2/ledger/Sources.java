package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.MovementKind;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.TxState;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Finds sources and books by key, and holds the open lots seeded from derived state ({@code lots.json.gz}, open shorts,
 * book watermarks) that are not loaded as objects yet.
 *
 * <p>A seeded book with no sources keeps its lots in compact form ({@link Stubs}, one row per source) until something
 * touches it: {@link #src} and {@link #book} turn its stubs into sources first ({@link #hydrate}), exactly what
 * seeding them as objects makes. Most seeded books of a large history are never touched in a session.</p>
 */
final class Sources
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final LedgerState state;
	private final LotIndex lots;

	/** Owner of the units of a stub source that were used in months not loaded. Never released. */
	static final Tx EXTERNAL = external();
	/** Compact stub rows (all books). */
	int stubRows;
	/**
	 * Ref lookup over the compact stubs: {@code (ref hash << 32) | entry}, sorted; entries numbered book by book in
	 * {@link #stubBooks} order. Null = rebuild on next use. Entries of a book hydrated since are skipped
	 * ({@code book.stubs} no longer the indexed instance).
	 */
	private long[] stubIndex;
	/**
	 * Refs of compact stubs placed since {@link #stubIndex} was built (a recalculation re-seeds one component's books at
	 * a time: rebuilding the whole index for each would cost the size of the profile per component).
	 */
	private final Map<String, Book> stubExtra = new HashMap<>();
	private Book[] stubBooks;
	private Stubs[] stubOf;
	private int[] stubStart;

	Sources(LedgerState state, LotIndex lots)
	{
		this.state = state;
		this.lots = lots;
	}

	/** The book, its compact stubs turned into sources (callers read or change its lots). */
	Book book(String scope, int item)
	{
		Book b = state.bookRaw(scope, item);
		hydrate(b);
		return b;
	}

	/** The source with this ref, turning its book's compact stubs into sources first if it's one of them. */
	Src src(String ref)
	{
		Src s = state.srcs.get(ref);
		if (s != null || ref == null || stubRows == 0)
		{
			return s;
		}
		Book b = stubBook(ref);
		if (b == null)
		{
			return null;
		}
		hydrate(b);
		return state.srcs.get(ref);
	}

	/** Whether a source with this ref is loaded (as an object or a compact stub). Never hydrates. */
	boolean hasSrc(String ref)
	{
		return state.srcs.containsKey(ref) || stubBook(ref) != null;
	}

	/** The account whose source this is, or null when there is none. Never hydrates. */
	String ownerOf(String ref)
	{
		Src s = state.srcs.get(ref);
		Book b = s == null ? stubBook(ref) : null;
		return s != null ? s.account : b == null ? null : b.stubs.accounts[b.stubs.indexOf(ref)];
	}

	List<Src> fillsOf(String tradeId)
	{
		List<Src> out = new ArrayList<>();
		for (int seq = 0; ; seq++)
		{
			Src s = src(Refs.fill(tradeId, seq));
			if (s == null)
			{
				// seqs are dense in practice; tolerate one gap
				if (src(Refs.fill(tradeId, seq + 1)) == null)
				{
					break;
				}
				continue;
			}
			out.add(s);
		}
		return out;
	}

	private static Tx external()
	{
		Tx t = new Tx();
		t.kind = TxKind.FLIP;
		t.method = Method.LEGACY;
		t.active = true;
		t.eventKey = OKey.MIN;
		return t;
	}

	/**
	 * Seeds open lots from derived state ({@code lots.json.gz}) as stub sources: their open ranges are free in their pool,
	 * the rest of each source is used elsewhere. Their books are not hydrated: in-order facts match against them, and
	 * anything needing a recalculation must run on a ledger built from the item's full history.
	 *
	 * <p>A book with no sources yet keeps them in compact form ({@link Stubs}) until something touches it
	 * ({@link #hydrate}): most seeded books of a large history are never touched in a session.</p>
	 */
	void seedLots(Collection<DerivedState.OpenLot> lots)
	{
		Map<String, List<DerivedState.OpenLot>> byRef = new LinkedHashMap<>();
		for (DerivedState.OpenLot l : lots)
		{
			byRef.computeIfAbsent(l.getRef(), k -> new ArrayList<>()).add(l);
		}
		Map<Book, List<Stubs.Row>> compact = new LinkedHashMap<>(), twins = new LinkedHashMap<>();
		for (List<DerivedState.OpenLot> group : byRef.values())
		{
			DerivedState.OpenLot f = group.get(0);
			String account = state.accountId(f.getAccount()), owner = ownerOf(f.getRef());
			if (owner != null && state.scopeOf(owner).equals(state.scopeOf(account)))
			{
				continue; // (accounts that share their stock have it once)
			}
			group.sort(Comparator.comparingLong(DerivedState.OpenLot::getFrom));
			Book b = state.bookRaw(state.scopeOf(account), f.getItemId());
			b.hydrated = false;
			Stubs.Row row = new Stubs.Row(f.getRef(), account, f.getSourceQty(), f.getSourceTotal(), f.getOrderTime(),
				f.getTieCreatedAt());
			for (DerivedState.OpenLot l : group)
			{
				row.run(l.getFrom(), l.getTo(), Pool.fromWire(l.getPool()), l.getAvailableAt());
			}
			if (owner != null)
			{
				twins.computeIfAbsent(b, k -> new ArrayList<>()).add(row);
			}
			else if (b.srcs.isEmpty())
			{
				compact.computeIfAbsent(b, k -> new ArrayList<>()).add(row);
			}
			else
			{
				placeStub(stubLot(row, b.item), b);
			}
		}
		twins.forEach((b, rows) ->
		{
			b.twins = Stubs.of(b.twins, rows);
			state.twins.computeIfAbsent(b.scope, k -> new HashSet<>()).add(b.item);
		});
		for (Map.Entry<Book, List<Stubs.Row>> e : compact.entrySet())
		{
			Book b = e.getKey();
			Stubs prev = b.stubs;
			b.stubs = Stubs.of(prev, e.getValue());
			stubRows += b.stubs.rows() - (prev == null ? 0 : prev.rows());
			indexLater(b);
		}
	}

	/** Restores an open short (awaiting re-buy) of a stub book with a stub of its sale. */
	void seedShort(TransactionRecord x, String saleRef, String account, int item, long qty, Long total, long tax,
		long orderTime, long tieCreated)
	{
		Src sale = src(saleRef);
		if (sale == null)
		{
			sale = stubSrc(saleRef, account, item, false, qty, total, tax, orderTime, tieCreated);
			Seg all = new Seg(sale, 0, qty, null, orderTime);
			all.owner = EXTERNAL;
			sale.segs.add(all);
			placeStub(sale, book(state.scopeOf(sale.account), item));
		}
		com.flippingutilities.v2.model.Leg out = x.getOutputs().get(0);
		Tx t = new Tx();
		t.id = x.getId();
		t.kind = TxKind.REVERSE;
		t.state = TxState.AWAITING_REBUY;
		t.method = x.getMethod();
		t.account = x.getAccount();
		t.group = x.getGroup();
		t.pool = x.getPool();
		t.proceeds = x.getProceeds();
		t.tax = x.getTax();
		t.openedAt = x.getOpenedAt();
		t.closedAt = x.getClosedAt();
		t.provenance = x.getProvenance();
		t.shortOf = x.getProvenance() != null && x.getProvenance().startsWith("decision:") ? x.getProvenance().substring(9) : null;
		t.createdAt = x.getCreatedAt();
		t.supersedes = x.getSupersedes();
		t.note = x.getNote();
		t.extra = x.getExtra();
		t.eventKey = sale.key;
		t.out.add(new Tx.L(sale, out.getFrom(), out.getTo()));
		for (Seg g : sale.cut(out.getFrom(), out.getTo()))
		{
			g.owner = t;
		}
		t.active = true;
		state.active.put(t.id, t);
		sale.book.addTx(t);
	}

	/** Book watermarks restored from derived state (late-data detection without the old outflows loaded). */
	void seedBook(String scope, int item, OKey lastOutflow, OKey lateFrom, Collection<String> anchors)
	{
		Book b = state.bookRaw(scope, item);
		b.hydrated = false;
		b.floor = OKey.max(b.floor, lastOutflow);
		b.lastOutflow = OKey.max(b.lastOutflow, lastOutflow);
		if (lateFrom != null)
		{
			b.lateFrom = b.lateFrom == null ? lateFrom : OKey.min(b.lateFrom, lateFrom);
			b.lateAnchors.addAll(anchors);
		}
	}

	/** A stub source with its open runs; units between them (and after the last) are used elsewhere. */
	private Src stubLot(Stubs.Row row, int item)
	{
		Src s = stubSrc(row.ref, row.account, item, true, row.qty, row.total, 0, row.orderTime, row.tieCreated);
		long u = 0;
		for (int j = 0; j < row.runs.size(); j++)
		{
			long[] r = row.runs.get(j);
			Pool pool = row.pools.get(j);
			if (r[0] > u)
			{
				Seg used = new Seg(s, u, r[0], pool, s.orderTime);
				used.owner = EXTERNAL;
				s.segs.add(used);
			}
			s.segs.add(new Seg(s, r[0], r[1], pool, r[2]));
			u = r[1];
		}
		if (u < s.qty)
		{
			Seg used = new Seg(s, u, s.qty, Pool.FLIP, s.orderTime);
			used.owner = EXTERNAL;
			s.segs.add(used);
		}
		return s;
	}

	Src movementSrc(MovementRecord m, long arrivedAt)
	{
		boolean inflow = m.isInflow();
		OKey key = new OKey(m.getAt(), inflow ? OKey.INFLOW : OKey.OUTFLOW, m.getAt(), m.getId(), 0);
		Src s = new Src(m.ref(), m.getId(), false, state.accountId(m.getAccount()), m.getItemId(), inflow, Math.abs(m.getQty()),
			m.getValue(), 0, key, m.getAt(), arrivedAt, null, m.getType(), m);
		s.usable = !state.frozen(s);
		return s;
	}

	private Src stubSrc(String ref, String account, int item, boolean inflow, long qty, Long total, long tax, long orderTime,
		long tieCreated)
	{
		boolean fill = Refs.isFill(ref);
		String id = Refs.id(ref);
		int seq = fill ? Refs.seq(ref) : 0;
		OKey key = new OKey(orderTime, inflow ? OKey.INFLOW : OKey.OUTFLOW, tieCreated, id, seq);
		return new Src(ref, id, fill, state.accountId(account), item, inflow, qty, total, tax, key, orderTime, 0, null,
			fill ? null : MovementKind.OTHER, null);
	}

	private void placeStub(Src s, Book b)
	{
		state.srcs.put(s.ref, s);
		b.hydrated = false;
		s.book = b;
		b.srcs.add(s);
		for (Seg g : s.segs)
		{
			lots.index(g);
		}
	}

	/** A book's compact stubs changed: found through {@link #stubExtra} until the index is next rebuilt. */
	private void indexLater(Book b)
	{
		if (stubIndex == null)
		{
			return;
		}
		if (stubExtra.size() + b.stubs.rows() > Math.max(4_096, stubRows / 8))
		{
			stubIndex = null;
			stubExtra.clear();
			return;
		}
		for (int i = 0; i < b.stubs.rows(); i++)
		{
			stubExtra.put(b.stubs.ref(i), b);
		}
	}

	private void buildStubIndex()
	{
		stubExtra.clear();
		List<Book> bs = new ArrayList<>();
		int n = 0;
		for (Book b : state.books.values())
		{
			if (b.stubs != null)
			{
				bs.add(b);
				n += b.stubs.rows();
			}
		}
		stubBooks = bs.toArray(new Book[0]);
		stubOf = new Stubs[stubBooks.length];
		stubStart = new int[stubBooks.length + 1];
		long[] idx = new long[n];
		int e = 0;
		for (int k = 0; k < stubBooks.length; k++)
		{
			Stubs st = stubBooks[k].stubs;
			stubOf[k] = st;
			stubStart[k] = e;
			for (int i = 0; i < st.rows(); i++)
			{
				idx[e] = ((long) st.ref(i).hashCode() << 32) | e;
				e++;
			}
		}
		stubStart[stubBooks.length] = e;
		Arrays.sort(idx);
		stubIndex = idx;
		stubRows = n;
	}

	/** The book whose compact stubs hold {@code ref}, or null. */
	Book stubBook(String ref)
	{
		if (stubRows == 0)
		{
			return null;
		}
		if (stubIndex == null)
		{
			buildStubIndex();
		}
		Book x = stubExtra.get(ref);
		if (x != null && x.stubs != null && state.books.get(x.key()) == x)
		{
			return x;
		}
		long h = (long) ref.hashCode() << 32;
		int i = Arrays.binarySearch(stubIndex, h);
		if (i < 0)
		{
			i = -i - 1;
		}
		for (; i < stubIndex.length && (stubIndex[i] & 0xFFFFFFFF00000000L) == h; i++)
		{
			int e = (int) stubIndex[i];
			int k = Arrays.binarySearch(stubStart, e);
			if (k < 0)
			{
				k = -k - 2;
			}
			else
			{
				while (k + 1 < stubBooks.length && stubStart[k + 1] == e)
				{
					k++; // books with no rows don't exist, but stay safe
				}
			}
			Stubs st = stubOf[k];
			if (stubBooks[k].stubs == st && st.ref(e - stubStart[k]).equals(ref))
			{
				return stubBooks[k];
			}
		}
		return null;
	}

	/** Turns a book's compact stubs into sources (exactly what seeding them as objects makes). */
	private void hydrate(Book b)
	{
		Stubs st = b.stubs;
		if (st == null)
		{
			return;
		}
		b.stubs = null;
		stubRows -= st.rows();
		for (int i = 0; i < st.rows(); i++)
		{
			Stubs.Row row = new Stubs.Row(st.ref(i), st.accounts[i], st.qty[i], st.total(i), st.orderTime[i], st.tieCreated[i]);
			for (int k = st.runStart[i]; k < st.runStart[i + 1]; k++)
			{
				row.run(st.from[k], st.to[k], st.pool(k), st.avail[k]);
			}
			placeStub(stubLot(row, b.item), b);
		}
		if (stubRows == 0)
		{
			stubIndex = null;
			stubExtra.clear();
			stubBooks = null;
			stubOf = null;
			stubStart = null;
		}
	}

	/** Every compact stub as sources (commands that scan all sources, e.g. a group change; tests). */
	void hydrateAll()
	{
		if (stubRows == 0)
		{
			return;
		}
		for (Book b : new ArrayList<>(state.books.values()))
		{
			hydrate(b);
		}
	}

	/** Rows still in compact form (tests). */
	int compactRows()
	{
		return stubRows;
	}
}
