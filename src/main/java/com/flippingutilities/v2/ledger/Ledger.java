package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.MovementKind;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.PolicyType;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.ProducedMode;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.Rule;
import com.flippingutilities.v2.model.Shares;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.TxState;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The v2 matching core (docs/v2/records.md): facts and choices in, locked transactions out.
 *
 * <p>Not thread-safe: owned by the ledger thread ({@link LedgerEngine}). One instance holds the books it was given;
 * the engine gives it either everything (rebuild, tests) or the hot state plus hydrated books.</p>
 *
 * <p>How it matches:</p>
 * <ul>
 *   <li><b>In order</b> (the common case): a fact later than every outflow already matched in its book is processed
 *   at the frontier: an inflow becomes a lot (or is used up by a consumed rule, or closes open shorts), an outflow is
 *   matched by causal FIFO over its sell pools.</li>
 *   <li><b>Recalculation</b> ({@link #rematch}): every non-legacy transaction of the affected books from an order key
 *   on is released, lots are restored to their state at that key, decisions' explicit units are <b>reserved</b> first
 *   and the events are replayed in time order (reservations → causal FIFO). The result is diffed against what was
 *   active: identical transactions keep their id (nothing journaled), the rest is voided / written. Decisions,
 *   reverts, policies, rules and late data within the auto window all go through this one path, so undo restores
 *   exactly and a rematch equals the time-ordered replay.</li>
 *   <li><b>Late data beyond the window</b>: known pairings stay; a late inflow funds missing buys after it and a
 *   rematch suggestion is raised.</li>
 * </ul>
 */
public final class Ledger
{
	public static final long DAY_MS = 86_400_000L;
	public static final String PV_FIFO = "fifo@1";
	public static final String PV_SHORT = "short@1";

	// ------------------------------------------------------------------ settings

	private final long autoRematchWindowMs;
	private final IdSource ids;
	private final PriceSource prices;

	// ------------------------------------------------------------------ state

	private final Map<String, TradeRecord> trades = new HashMap<>();
	private final Map<String, Src> srcs = new HashMap<>();
	/** One instance per account id: every source keeps its account, ~25k open lots on a large history (perf follow-up). */
	private final Map<String, String> accountIds = new HashMap<>();
	private final Map<String, Book> books = new HashMap<>();
	/** Active transactions by id. */
	private final Map<String, Tx> active = new LinkedHashMap<>();
	private final Map<String, AccountRecord> accounts = new LinkedHashMap<>();
	private final Map<String, GroupRecord> groups = new LinkedHashMap<>();
	private final Map<String, String> scopeOfAccount = new HashMap<>();
	/** Non-deleted policies, oldest write first. */
	private final LinkedHashMap<String, PolicyRecord> policies = new LinkedHashMap<>();
	/** Latest version of every decision, in first-seen (journal) order. */
	private final LinkedHashMap<String, DecisionRecord> decisions = new LinkedHashMap<>();
	private final Map<String, Integer> decisionOrder = new HashMap<>();
	/**
	 * Unpinned decisions dropped by a later rematch, per rematch decision: undoing the rematch brings them back
	 * (review M18). {@link #dropped} is their union.
	 */
	private final Map<String, Set<String>> droppedBy = new HashMap<>();
	private final Set<String> dropped = new HashSet<>();
	/** Units consumed under each merch_next policy (from active transactions with pv policy:id). */
	private final Map<String, Long> merchProgress = new HashMap<>();
	/**
	 * Inflow units of legacy results the replay has not reached yet, by source ref ({@code {legacy id, from, to}}): a
	 * component replay claims them up front so no v2 match takes units v1 already used, whatever the arrival order of
	 * the accounts of a group (review L1).
	 */
	private final Map<String, List<Object[]>> legacyClaims = new HashMap<>();
	/** Movements the engine wrote (craft lots, transfer legs), by id, as last journaled. */
	private final Map<String, MovementRecord> engineMovements = new HashMap<>();
	/** Movement ids of facts already seen (an upsert of the same id edits). */
	private final Map<String, MovementRecord> movements = new HashMap<>();

	// ------------------------------------------------------------------ per command

	private long now;
	private final List<Tx> cmdCreated = new ArrayList<>();
	private final List<Tx> cmdDeactivated = new ArrayList<>();
	private String cmdWhy = "rematch";
	private String cmdBy;
	/** Craft lots created during a replay with an available time before the events already processed. */
	private final List<Src> lateLots = new ArrayList<>();
	/** Decision reservations in force during a replay: decision id → reserved segments. */
	private final Map<String, List<Seg>> reservations = new HashMap<>();
	private boolean replaying;
	/**
	 * The recipe decision being applied by the current line, or null. A recipe that none of its ingredients can fund is
	 * refused only then (decision-time validation, also when a journal replays the line, like any refused line); in any
	 * later recalculation it degrades: its sale is a missing buy again (review B3).
	 */
	private String strictRecipe;

	public final Stats stats = new Stats();

	public static final class Stats
	{
		public long facts;
		public long fastPath;
		public long lateAuto;
		public long lateLocked;
		public long rematches;
		public long replayedEvents;
		public long gapFills;
		public long restoreDivergences;
		/** Units recipe nodes with explicit lots took from FIFO because their refs no longer held them. */
		public long explicitShort;
		/** Runs of a batch applied with one recalculation ({@link #applyAll}). */
		public long sharedRecalculations;
		/** Event runs whose one recalculation changed other transactions: applied again one line at a time. */
		public long runFallbacks;
	}

	public Ledger()
	{
		this(DAY_MS, IdSource.random(), PriceSource.NONE);
	}

	public Ledger(long autoRematchWindowMs, IdSource ids, PriceSource prices)
	{
		this.autoRematchWindowMs = autoRematchWindowMs;
		this.ids = ids;
		this.prices = prices;
	}

	// ================================================================== commands

	/**
	 * Applies one journal line (a fact or a choice) that arrived at {@code arrivedAt}. Returns the records the engine
	 * derived (voids, engine movements, transactions), to be journaled right after the line. Transactions/voids in the
	 * input are ignored (they are this engine's own output). Throws {@link LedgerException} for a decision that cannot
	 * apply; then nothing changed.
	 *
	 * @param journalAccount the account whose journal the line belongs to (fills in a missing {@code ac})
	 */
	public List<LedgerRecord> apply(String journalAccount, LedgerRecord r, long arrivedAt)
	{
		begin(arrivedAt);
		try
		{
			dispatch(journalAccount, r, arrivedAt);
		}
		catch (LedgerException e)
		{
			if (!cmdCreated.isEmpty() || !cmdDeactivated.isEmpty())
			{
				// never let a caller skip a refused line and go on with a half-applied ledger (review P2)
				throw new IllegalStateException("ledger left half-applied by a refused line: " + e.getMessage(), e);
			}
			throw e;
		}
		return commit();
	}

	// ------------------------------------------------------------------ batches

	/** How a decision of a batch is applied. */
	private enum Mode
	{
		/** On its own, after the run so far is recalculated. */
		ALONE,
		/** Stored only (a dismissal, an answer marker): joins any run. */
		NEUTRAL,
		/** A new write-off, transfer or move, or the undo of one: one recalculation for the run, verified. */
		EVENT
	}

	/**
	 * Applies lines in order with the same result as {@link #apply} on each one after the other, and returns what they
	 * derived. Decisions whose recalculations can be shared run one recalculation for the whole run instead of one each:
	 * a bulk answer writes hundreds of decisions on one item, and one recalculation each cost decisions × lots.
	 * <ul>
	 *   <li><b>Event</b>: a new, re-applied or undone write-off, transfer or move whose units no other decision in force
	 *   targets. Each new line is checked against the state before the run (its units are open) and must not overlap
	 *   another line of the run, and the books it touches must be quiet (no fact, transaction, pool change or event
	 *   decision) between its key and the run's earliest key, so that one recalculation from the earliest key re-derives
	 *   what each line's own recalculation would. Taking units away or moving them to a pool changes the other units only
	 *   through what the outflows (and other matching) take: when the one recalculation re-makes every other transaction
	 *   and pool change exactly as it was, each new write-off or transfer makes exactly its own transaction and the only
	 *   transactions gone are those of the lines undone, the state after any prefix of the run was the same too, so each
	 *   line's check would have passed one by one. Otherwise (or when a transaction that makes lots, a transfer or a
	 *   craft, was re-made: its lots are new) the ledger is put back from a snapshot and the run applied line by
	 *   line.</li>
	 *   <li><b>Neutral</b>: dismissals and lines in force neither before nor after; stored, they join any run.</li>
	 *   <li>Everything else (facts, recipes, swaps, produced, trade pool / delete / include, rematch decisions, edits of a
	 *   decision in force, lines naming engine-made lots or units another decision targets, a line the run's state
	 *   refuses) is applied alone, after the run so far.</li>
	 * </ul>
	 * Transactions released and re-made identically keep their ids, as in one command; a transaction only an
	 * intermediate line would have made is never written.
	 *
	 * @param refused null: a refused line throws {@link LedgerException} (the lines before it stay applied, as with a
	 *                loop of {@link #apply}); else the line is skipped (nothing of it changed) and handed to it
	 */
	public List<LedgerRecord> applyAll(String journalAccount, List<? extends LedgerRecord> rs, long arrivedAt,
		java.util.function.Consumer<LedgerException> refused)
	{
		Batch b = new Batch(journalAccount, arrivedAt, refused);
		for (LedgerRecord r : rs)
		{
			if (!(r instanceof DecisionRecord))
			{
				b.flush();
				b.alone(r);
				continue;
			}
			DecisionRecord d = withAccount((DecisionRecord) r, journalAccount);
			DecisionRecord prev = decisions.get(d.getId());
			if (same(prev, d))
			{
				continue; // unchanged: nothing to do, as apply
			}
			Mode m = mode(d, prev);
			if (b.run != null && (m == Mode.ALONE || (m == Mode.EVENT && !b.run.fits(d, prev))))
			{
				b.flush();
				prev = decisions.get(d.getId());
				if (same(prev, d))
				{
					continue;
				}
				m = mode(d, prev);
			}
			if (m == Mode.ALONE)
			{
				b.alone(d);
				continue;
			}
			Change c;
			try
			{
				c = prepare(d);
			}
			catch (LedgerException e)
			{
				// checked against the state before the run: only the state after it is authoritative
				b.flush();
				b.alone(d);
				continue;
			}
			b.add(m, prev, d, c);
		}
		b.flush();
		lastAdded.clear();
		lastAdded.addAll(b.added);
		lastRemoved.clear();
		lastRemoved.addAll(b.removed);
		return b.out;
	}

	private Mode mode(DecisionRecord d, DecisionRecord prev)
	{
		if (d.getType() == DecisionType.DISMISS || d.getOp() == DecisionOp.NONE)
		{
			// a decision targeting units splits outflow ranges even with op none: keep it in journal order
			return d.getRef() == null ? Mode.NEUTRAL : Mode.ALONE;
		}
		if (d.getOp() == DecisionOp.REMATCH || namesEngineLot(d))
		{
			return Mode.ALONE;
		}
		boolean wasActive = prev != null && prev.isActive();
		if (!d.isActive() && !wasActive)
		{
			return Mode.NEUTRAL; // nothing in force before or after: stored only
		}
		if (!isEventOp(d.getOp()))
		{
			return Mode.ALONE;
		}
		// a new (or re-applied) event decision, or the undo of one; an edit of one in force is applied alone
		return (!d.isActive() || !wasActive) && !shared(d) ? Mode.EVENT : Mode.ALONE;
	}

	/**
	 * Whether another decision in force targets some of the same units, or names the lot as a ref: which one gets the
	 * units depends on where a recalculation starts (a reservation blocks an earlier move), so such a decision is
	 * recalculated from its own key, as one by one.
	 */
	private boolean shared(DecisionRecord d)
	{
		for (DecisionRecord x : targeting(d.getRef()))
		{
			if (!x.getId().equals(d.getId()) && x.getFrom() < d.getTo() && d.getFrom() < x.getTo())
			{
				return true;
			}
		}
		List<DecisionRecord> refs = index().byRef.get(d.getRef());
		return refs != null && !refs.isEmpty();
	}

	/** Craft lots and transfer legs come and go with recalculations: a decision naming one is checked after them. */
	private boolean namesEngineLot(DecisionRecord d)
	{
		Src s = d.getRef() == null ? null : srcs.get(d.getRef());
		if (s != null && s.engineMade())
		{
			return true;
		}
		for (String r : d.getRefs())
		{
			Src x = srcs.get(r);
			if (x != null && x.engineMade())
			{
				return true;
			}
		}
		return false;
	}

	/** Decisions stored and waiting for their shared recalculation. */
	private final class Run
	{
		Mode mode = Mode.NEUTRAL;
		/** {previous version, line} in batch order. */
		final List<DecisionRecord[]> lines = new ArrayList<>();
		/** Ids of {@link #lines}' decisions. */
		final Set<String> ids = new HashSet<>();
		final List<Change> changes = new ArrayList<>();
		/** Event runs: target units by source ref. */
		final Map<String, List<long[]>> units = new HashMap<>();
		/** Where the run's one recalculation starts: the earliest key of its lines. */
		OKey from;
		/** Each book the run recalculates → the earliest key a line of the run touches it at. */
		final Map<Book, OKey> books = new LinkedHashMap<>();

		/**
		 * Whether an event decision can join. It must not share units (or its id) with a line of the run. And the run's
		 * one recalculation, which starts at its earliest key in every book, must re-derive no book from earlier than
		 * one by one would (that book's earliest line): nothing may happen in a book between the two keys. One by one
		 * doesn't always re-derive the same thing from an earlier key (late data, reservations ahead of a move).
		 */
		boolean fits(DecisionRecord d, DecisionRecord prev)
		{
			if (overlaps(d))
			{
				return false;
			}
			Set<Book> bs = new LinkedHashSet<>();
			OKey[] k = {null};
			if (prev != null && effective(prev))
			{
				scope(prev, bs, k);
			}
			scope(d, bs, k);
			if (k[0] == null || from == null)
			{
				return true;
			}
			OKey start = OKey.min(from, k[0]);
			for (Map.Entry<Book, OKey> e : books.entrySet())
			{
				OKey first = bs.contains(e.getKey()) ? OKey.min(e.getValue(), k[0]) : e.getValue();
				if (!quiet(e.getKey(), start, first))
				{
					return false;
				}
			}
			for (Book b : bs)
			{
				if (!books.containsKey(b) && !quiet(b, start, k[0]))
				{
					return false;
				}
			}
			return true;
		}

		void note(Change c)
		{
			from = from == null ? c.from : OKey.min(from, c.from);
			for (Book b : c.bs)
			{
				books.merge(b, c.from, OKey::min);
			}
		}

		/** Same units (or the same decision) as a line of the run: the run is recalculated first. */
		boolean overlaps(DecisionRecord d)
		{
			if (ids.contains(d.getId()))
			{
				return true;
			}
			for (long[] u : units.getOrDefault(d.getRef(), Collections.emptyList()))
			{
				if (u[0] < d.getTo() && d.getFrom() < u[1])
				{
					return true;
				}
			}
			return false;
		}
	}

	private final class Batch
	{
		final String account;
		final long at;
		final java.util.function.Consumer<LedgerException> refused;
		final List<LedgerRecord> out = new ArrayList<>();
		final List<Tx> added = new ArrayList<>();
		final List<Tx> removed = new ArrayList<>();
		Run run;

		Batch(String account, long at, java.util.function.Consumer<LedgerException> refused)
		{
			this.account = account;
			this.at = at;
			this.refused = refused;
		}

		void add(Mode m, DecisionRecord prev, DecisionRecord d, Change c)
		{
			if (run == null)
			{
				run = new Run();
			}
			if (m != Mode.NEUTRAL)
			{
				run.mode = m;
			}
			run.lines.add(new DecisionRecord[]{prev, d});
			run.ids.add(d.getId());
			if (c != null)
			{
				run.changes.add(c);
			}
			if (c != null)
			{
				run.note(c);
			}
			if (m == Mode.EVENT)
			{
				run.units.computeIfAbsent(d.getRef(), k -> new ArrayList<>()).add(new long[]{d.getFrom(), d.getTo()});
			}
		}

		/** One line as {@link Ledger#apply} does it. */
		void alone(LedgerRecord r)
		{
			try
			{
				take(apply(account, r, at));
			}
			catch (LedgerException e)
			{
				if (refused == null)
				{
					throw e;
				}
				refused.accept(e);
			}
		}

		void take(List<LedgerRecord> records)
		{
			out.addAll(records);
			added.addAll(lastAdded);
			removed.addAll(lastRemoved);
		}

		/** Runs the run's one recalculation (or, when it can't stand for one per line, its lines one by one). */
		void flush()
		{
			Run x = run;
			run = null;
			if (x == null || x.changes.isEmpty())
			{
				return;
			}
			if (x.changes.size() == 1)
			{
				// nothing to share: as apply (no snapshot, no check)
				unstore(x);
				for (DecisionRecord[] l : x.lines)
				{
					alone(l[1]);
				}
				return;
			}
			Set<Book> bs = new LinkedHashSet<>();
			OKey from = null;
			boolean allReverts = true;
			for (Change c : x.changes)
			{
				bs.addAll(c.bs);
				from = from == null ? c.from : OKey.min(from, c.from);
				allReverts &= c.revert;
			}
			begin(at);
			cmdWhy = allReverts ? "revert" : "decision";
			cmdBy = x.changes.get(x.changes.size() - 1).d.getId();
			Snapshot before = new Snapshot();
			snapshot = before;
			boolean ok;
			try
			{
				rematch(bs, from);
				ok = onlyOwnEffects(x) && samePoolEvents(x, before);
			}
			catch (LedgerException e)
			{
				ok = false;
			}
			finally
			{
				snapshot = null;
			}
			if (ok)
			{
				stats.sharedRecalculations++;
				take(commit());
				return;
			}
			// put the ledger back as it was before the run, then apply its lines one by one
			stats.runFallbacks++;
			before.restore();
			unstore(x);
			for (DecisionRecord[] l : x.lines)
			{
				alone(l[1]);
			}
		}
	}

	/** Puts back the decisions a run stored (nothing was recalculated with them). */
	private void unstore(Run x)
	{
		for (int i = x.lines.size() - 1; i >= 0; i--)
		{
			DecisionRecord prev = x.lines.get(i)[0];
			DecisionRecord d = x.lines.get(i)[1];
			decisionChanged(prev == null ? decisions.remove(d.getId()) : decisions.put(d.getId(), prev), prev);
		}
	}

	/** Set while a run recalculates: {@link #rematch} saves the books it is about to change into it. */
	private Snapshot snapshot;

	/**
	 * Whether nothing happens in a book in {@code [from, to)}: no source, transaction, pool change or event decision. A
	 * recalculation of the book from either key then re-derives the same.
	 */
	private boolean quiet(Book b, OKey from, OKey to)
	{
		if (from.compareTo(to) >= 0)
		{
			return true;
		}
		Src next = b.srcs.ceiling(probe(from));
		if (next != null && next.key.compareTo(to) < 0)
		{
			return false;
		}
		for (Tx t : b.txs)
		{
			if (t.eventKey.compareTo(from) >= 0 && t.eventKey.compareTo(to) < 0)
			{
				return false;
			}
		}
		for (Book.PoolEvent e : b.poolEvents)
		{
			if (e.at.compareTo(from) >= 0 && e.at.compareTo(to) < 0)
			{
				return false;
			}
		}
		for (DecisionRecord d : index().eventKeys.subMap(from, true, to, false).values())
		{
			Src s = srcs.get(d.getRef());
			if (s != null && (s.book == b || decisionBooks(d).contains(b)))
			{
				return false;
			}
		}
		return true;
	}

	/**
	 * What a run's recalculation changes, saved so the ledger can be put back exactly when the run can't stand for one
	 * by one (a second recalculation would not always re-derive the state before the run). The source and book maps are
	 * copied up front; the books the recalculation changes (and their sources' units) are saved by {@link #rematch} once
	 * it knows them; transactions it releases are in {@code cmdDeactivated}, new ones in {@code cmdCreated}.
	 */
	private final class Snapshot
	{
		final Map<String, Src> srcs = new HashMap<>(Ledger.this.srcs);
		final Map<String, Book> books = new HashMap<>(Ledger.this.books);
		final Map<String, Long> merch = new HashMap<>(merchProgress);
		final Map<Book, Object[]> bookState = new IdentityHashMap<>();
		final Map<Src, Object[]> srcState = new IdentityHashMap<>();

		void save(Collection<Book> bs)
		{
			for (Book b : bs)
			{
				if (bookState.containsKey(b))
				{
					continue;
				}
				bookState.put(b, new Object[]{new ArrayList<>(b.srcs), new ArrayList<>(b.txs), new ArrayList<>(b.poolEvents),
					b.lastOutflow, b.consumedTo, b.floor, b.lateFrom, new ArrayList<>(b.lateAnchors)});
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
			srcState.put(s, new Object[]{copy, indexed, s.basePool, s.book, s.producer});
		}

		@SuppressWarnings("unchecked")
		void restore()
		{
			reservations.clear();
			lateLots.clear();
			replaying = false;
			for (Tx t : cmdCreated)
			{
				t.active = false;
			}
			for (Tx t : cmdDeactivated)
			{
				t.active = true;
				Ledger.this.active.put(t.id, t);
			}
			cmdCreated.clear();
			cmdDeactivated.clear();
			Ledger.this.srcs.clear();
			Ledger.this.srcs.putAll(srcs);
			Ledger.this.books.clear();
			Ledger.this.books.putAll(books);
			merchProgress.clear();
			merchProgress.putAll(merch);
			for (Map.Entry<Src, Object[]> e : srcState.entrySet())
			{
				Src s = e.getKey();
				Object[] st = e.getValue();
				s.segs.clear();
				for (Seg g : (Seg[]) st[0])
				{
					// fresh copies: the saved ones stay untouched if the same snapshot were restored again
					Seg c = new Seg(s, g.from, g.to, g.pool, g.avail);
					c.owner = g.owner;
					c.reservedBy = g.reservedBy;
					s.segs.add(c);
				}
				s.basePool = (Pool) st[2];
				s.book = (Book) st[3];
				s.producer = (Tx) st[4];
			}
			for (Map.Entry<Book, Object[]> e : bookState.entrySet())
			{
				Book b = e.getKey();
				Object[] st = e.getValue();
				b.srcs.clear();
				b.srcs.addAll((List<Src>) st[0]);
				b.txs.clear();
				b.txs.addAll((List<Tx>) st[1]);
				b.poolEvents.clear();
				b.poolEvents.addAll((List<Book.PoolEvent>) st[2]);
				b.lastOutflow = (OKey) st[3];
				b.consumedTo = (OKey) st[4];
				b.floor = (OKey) st[5];
				b.lateFrom = (OKey) st[6];
				b.lateAnchors.clear();
				b.lateAnchors.addAll((List<String>) st[7]);
				for (TreeSet<Seg> open : b.open.values())
				{
					open.clear();
				}
			}
			for (Map.Entry<Src, Object[]> e : srcState.entrySet())
			{
				Src s = e.getKey();
				boolean[] indexed = (boolean[]) e.getValue()[1];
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
	}

	/** Starts a command (what {@link #apply} resets before a line). */
	private void begin(long arrivedAt)
	{
		now = arrivedAt;
		cmdCreated.clear();
		cmdDeactivated.clear();
		cmdWhy = "rematch";
		cmdBy = null;
		lastNewOutflows.clear();
		lastLegacy.clear();
	}

	/**
	 * Whether a run's recalculation changed only what its own decisions make or unmake: every other transaction released
	 * was re-made identically, each new write-off or transfer made one transaction taking exactly its units, and the only
	 * transactions gone are those of the decisions the run undoes.
	 */
	private boolean onlyOwnEffects(Run x)
	{
		Map<String, DecisionRecord> made = new HashMap<>();
		Set<String> undone = new HashSet<>();
		for (DecisionRecord[] l : x.lines)
		{
			DecisionRecord d = l[1];
			if (!d.isActive())
			{
				undone.add("decision:" + d.getId());
			}
			else if (d.getOp() == DecisionOp.WRITEOFF || d.getOp() == DecisionOp.TRANSFER)
			{
				made.put("decision:" + d.getId(), d);
			}
		}
		Map<TransactionRecord, List<Tx>> gone = new HashMap<>();
		for (Tx t : cmdDeactivated)
		{
			if (t.id != null && !t.active)
			{
				gone.computeIfAbsent(signature(t), k -> new ArrayList<>()).add(t);
			}
		}
		for (Tx t : cmdCreated)
		{
			if (!t.active || t.id != null)
			{
				continue;
			}
			List<Tx> same = gone.isEmpty() ? null : gone.get(signature(t));
			if (same != null && !same.isEmpty())
			{
				if (!t.produces.isEmpty())
				{
					return false; // its lots are made anew: what one by one does with their units can differ
				}
				same.remove(same.size() - 1);
				continue;
			}
			DecisionRecord d = t.provenance == null ? null : made.remove(t.provenance);
			if (d == null || t.inQty() != d.getTo() - d.getFrom())
			{
				return false;
			}
			for (Tx.L l : t.in)
			{
				if (!l.src.ref.equals(d.getRef()) || l.from < d.getFrom() || l.to > d.getTo())
				{
					return false;
				}
			}
		}
		if (!made.isEmpty())
		{
			return false;
		}
		for (List<Tx> l : gone.values())
		{
			for (Tx t : l)
			{
				if (t.provenance == null || !undone.contains(t.provenance))
				{
					return false;
				}
			}
		}
		return true;
	}

	/**
	 * Whether a run's recalculation re-made every pool change it released (a displaced buy, a move) except those of its
	 * own decisions: a pool change re-made elsewhere (a recalculation from an earlier key, with the run's units
	 * reserved) leaves the transactions alone but changes the pool of free units, which one by one would have kept.
	 */
	private boolean samePoolEvents(Run x, Snapshot before)
	{
		Set<String> own = new HashSet<>();
		for (DecisionRecord[] l : x.lines)
		{
			own.add(l[1].getId());
		}
		for (Map.Entry<Book, Object[]> e : before.bookState.entrySet())
		{
			@SuppressWarnings("unchecked")
			List<Book.PoolEvent> was = (List<Book.PoolEvent>) e.getValue()[2];
			List<Book.PoolEvent> is = e.getKey().poolEvents;
			if (was.size() == is.size() && was.equals(is))
			{
				continue;
			}
			Map<String, Integer> n = new HashMap<>();
			for (Book.PoolEvent p : was)
			{
				if (!own.contains(p.decision))
				{
					n.merge(poolEventKey(p), 1, Integer::sum);
				}
			}
			for (Book.PoolEvent p : is)
			{
				if (!own.contains(p.decision))
				{
					n.merge(poolEventKey(p), -1, Integer::sum);
				}
			}
			for (int v : n.values())
			{
				if (v != 0)
				{
					return false;
				}
			}
		}
		return true;
	}

	private static String poolEventKey(Book.PoolEvent p)
	{
		return p.at + "|" + p.src.ref + "|" + p.from + "|" + p.to + "|" + p.pool + "|" + p.avail + "|" + p.decision;
	}

	private void dispatch(String journalAccount, LedgerRecord r, long arrivedAt)
	{
		if (r instanceof FillRecord)
		{
			onFill(withAccount((FillRecord) r, journalAccount), arrivedAt);
		}
		else if (r instanceof TradeRecord)
		{
			onTrade(withAccount((TradeRecord) r, journalAccount));
		}
		else if (r instanceof MovementRecord)
		{
			onMovement(withAccount((MovementRecord) r, journalAccount), arrivedAt);
		}
		else if (r instanceof DecisionRecord)
		{
			onDecision(withAccount((DecisionRecord) r, journalAccount));
		}
		else if (r instanceof PolicyRecord)
		{
			onPolicy(withAccount((PolicyRecord) r, journalAccount));
		}
		else if (r instanceof AccountRecord)
		{
			if (stale((AccountRecord) r, accounts.get(((AccountRecord) r).getId())))
			{
				return;
			}
			AccountRecord merged = withFreeze((AccountRecord) r, accounts.get(((AccountRecord) r).getId()));
			AccountRecord old = accounts.put(merged.getId(), merged);
			regroup();
			refreeze(old, merged);
		}
		else if (r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() == Method.LEGACY)
		{
			onLegacy(withAccount((TransactionRecord) r, journalAccount));
		}
		else if (r instanceof GroupRecord)
		{
			GroupRecord g = (GroupRecord) r;
			if (g.isDeleted())
			{
				groups.remove(g.getId());
			}
			else
			{
				groups.put(g.getId(), g);
			}
			regroup();
		}
	}

	private static TransactionRecord withAccount(TransactionRecord x, String acct)
	{
		return x.getAccount() != null || acct == null ? x : x.toBuilder().account(acct).build();
	}

	private static FillRecord withAccount(FillRecord f, String acct)
	{
		return f.getAccount() != null || acct == null ? f : f.toBuilder().account(acct).build();
	}

	private static TradeRecord withAccount(TradeRecord t, String acct)
	{
		return t.getAccount() != null || acct == null ? t : t.toBuilder().account(acct).build();
	}

	private static MovementRecord withAccount(MovementRecord m, String acct)
	{
		return m.getAccount() != null || acct == null ? m : m.toBuilder().account(acct).build();
	}

	private static DecisionRecord withAccount(DecisionRecord d, String acct)
	{
		// a rule without an account applies to every account: keep it null
		return d.getAccount() != null || acct == null || d.getType() == DecisionType.RULE ? d : d.toBuilder().account(acct).build();
	}

	private static PolicyRecord withAccount(PolicyRecord p, String acct)
	{
		return p.getAccount() != null || acct == null ? p : p.toBuilder().account(acct).build();
	}

	// ------------------------------------------------------------------ facts

	private void onTrade(TradeRecord t)
	{
		TradeRecord old = trades.put(t.getId(), t);
		if (old == null)
		{
			// usually the trade line comes first; if its fills came first, apply its flags now
			List<Src> fills = fillsOf(t.getId());
			if (!fills.isEmpty() && (fills.get(0).usable != tradeUsable(t.getId()) || t.getPool() != null))
			{
				retradeAndRematch(t.getId(), "delete", null);
			}
			return;
		}
		boolean usableBefore = !old.isExcluded() && !old.isDeleted();
		boolean usableNow = !t.isExcluded() && !t.isDeleted();
		if (usableBefore != usableNow || old.getPool() != t.getPool())
		{
			retradeAndRematch(t.getId(), "delete", null);
		}
	}

	private void retradeAndRematch(String tradeId, String why, String by)
	{
		List<Src> fills = fillsOf(tradeId);
		if (fills.isEmpty())
		{
			return;
		}
		OKey from = null;
		Set<Book> bs = new LinkedHashSet<>();
		for (Src s : fills)
		{
			from = from == null ? s.key : OKey.min(from, s.key);
			bs.add(s.book);
		}
		cmdWhy = why;
		cmdBy = by;
		for (Src s : fills)
		{
			s.usable = tradeUsable(tradeId) && !frozen(s);
		}
		rematch(bs, from);
	}

	private List<Src> fillsOf(String tradeId)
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

	private boolean tradeUsable(String tradeId)
	{
		TradeRecord t = trades.get(tradeId);
		boolean usable = t == null || (!t.isExcluded() && !t.isDeleted());
		DecisionRecord last = index().tradeToggles.get(tradeId);
		if (last != null)
		{
			usable = last.getOp() == DecisionOp.INCLUDE_TRADE;
		}
		return usable;
	}

	private void onFill(FillRecord f, long arrivedAt)
	{
		String ref = f.ref();
		if (hasSrc(ref))
		{
			return; // immutable: a duplicate line changes nothing
		}
		stats.facts++;
		TradeRecord t = trades.get(f.getTradeId());
		long created = t != null ? t.getCreatedAt() : f.getAtMin();
		boolean inflow = f.isBuy();
		OKey key = new OKey(f.orderTime(), inflow ? OKey.INFLOW : OKey.OUTFLOW, created, f.getTradeId(), f.getSeq());
		Src s = new Src(ref, f.getTradeId(), true, accountId(f.getAccount()), f.getItemId(), inflow, f.getQty(), f.getSpent(),
			f.tax(), key, f.getAtMax(), arrivedAt, f.getQuality(), null, null);
		s.usable = tradeUsable(f.getTradeId()) && !frozen(s);
		addFact(s);
	}

	private void onMovement(MovementRecord m, long arrivedAt)
	{
		if (m.getOrigin() == Origin.ENGINE)
		{
			return; // derived: the engine re-creates it from its producer
		}
		MovementRecord old = movements.get(m.getId());
		if (old != null && sameEncoding(old, m))
		{
			return;
		}
		movements.put(m.getId(), m);
		if (old != null)
		{
			// an edit or delete: replace the source and recalculate from the earlier of both times
			Src prev = src(m.ref());
			Set<Book> bs = new LinkedHashSet<>();
			OKey from = OKey.MIN;
			if (prev != null)
			{
				bs.add(prev.book);
				from = prev.key;
				prev.usable = false;
				removeSrc(prev);
			}
			Src next = m.isDeleted() ? null : movementSrc(m, arrivedAt);
			if (next != null)
			{
				registerSrc(next);
				bs.add(next.book);
				from = prev == null ? next.key : OKey.min(from, next.key);
			}
			cmdWhy = "delete";
			if (!bs.isEmpty())
			{
				rematch(bs, from);
			}
			return;
		}
		if (m.isDeleted())
		{
			return;
		}
		stats.facts++;
		addFact(movementSrc(m, arrivedAt));
	}

	private Src movementSrc(MovementRecord m, long arrivedAt)
	{
		boolean inflow = m.isInflow();
		OKey key = new OKey(m.getAt(), inflow ? OKey.INFLOW : OKey.OUTFLOW, m.getAt(), m.getId(), 0);
		Src s = new Src(m.ref(), m.getId(), false, accountId(m.getAccount()), m.getItemId(), inflow, Math.abs(m.getQty()),
			m.getValue(), 0, key, m.getAt(), arrivedAt, null, m.getType(), m);
		s.usable = !frozen(s);
		return s;
	}

	/** A new fact: in order → frontier processing; late → auto-recalculate within the window, else lock + suggest. */
	private void addFact(Src s)
	{
		registerSrc(s);
		if (!s.usable)
		{
			return;
		}
		Book b = s.book;
		if (s.key.compareTo(b.lastOutflow) > 0)
		{
			stats.fastPath++;
			process(s);
			return;
		}
		long lateness = s.arrivedAt - s.lateTime;
		if (lateness <= autoRematchWindowMs)
		{
			stats.lateAuto++;
			cmdWhy = "late";
			rematch(Collections.singleton(b), s.key);
			return;
		}
		stats.lateLocked++;
		b.lateFrom = b.lateFrom == null ? s.key : OKey.min(b.lateFrom, s.key);
		b.lateAnchors.add(s.id);
		if (s.inflow)
		{
			onInflow(s);
			fillGaps(b, s.key);
		}
		else
		{
			onOutflow(s);
		}
	}

	private void process(Src s)
	{
		if (s.inflow)
		{
			onInflow(s);
		}
		else
		{
			onOutflow(s);
			if (s.key.compareTo(s.book.lastOutflow) > 0)
			{
				s.book.lastOutflow = s.key;
			}
		}
	}

	private void registerSrc(Src s)
	{
		if (!s.inflow)
		{
			lastNewOutflows.add(s);
		}
		srcs.put(s.ref, s);
		Book b = book(scopeOf(s.account), s.item);
		s.book = b;
		b.srcs.add(s);
		if (s.inflow)
		{
			s.basePool = resolvePool(s);
		}
		Seg seg = new Seg(s, 0, s.qty, s.inflow ? s.basePool : null, s.orderTime);
		s.segs.add(seg);
		index(seg);
		applyClaims(s);
	}

	/**
	 * Claims, up front, the units the given legacy results use (engine component replays: their lines may come after
	 * another account's sale in arrival order). The claim ends when the result is applied.
	 */
	void claimLegacy(Collection<TransactionRecord> legacy)
	{
		for (TransactionRecord x : legacy)
		{
			for (com.flippingutilities.v2.model.Leg leg : x.getInputs())
			{
				legacyClaims.computeIfAbsent(leg.getRef(), k -> new ArrayList<>())
					.add(new Object[]{x.getId(), leg.getFrom(), leg.getTo()});
				Src s = src(leg.getRef());
				if (s != null)
				{
					applyClaims(s);
				}
			}
		}
	}

	/** Drops claims of legacy results never applied (their units are free again). */
	void releaseClaims()
	{
		List<String> refs = new ArrayList<>(legacyClaims.keySet());
		legacyClaims.clear();
		for (String ref : refs)
		{
			Src s = src(ref);
			if (s == null)
			{
				continue;
			}
			for (Seg g : s.segs)
			{
				if (g.owner == null && g.reservedBy != null && g.reservedBy.startsWith(CLAIM))
				{
					g.reservedBy = null;
					index(g);
				}
			}
			merge(s);
		}
	}

	private static final String CLAIM = "legacy:";

	private void applyClaims(Src s)
	{
		List<Object[]> claims = s.inflow ? legacyClaims.get(s.ref) : null;
		if (claims == null)
		{
			return;
		}
		for (Object[] c : claims)
		{
			if (active.containsKey((String) c[0]))
			{
				continue;
			}
			long from = Math.max(0, (Long) c[1]);
			long to = Math.min(s.qty, (Long) c[2]);
			if (from >= to)
			{
				continue;
			}
			for (Seg g : cut(s, from, to))
			{
				if (g.owner == null)
				{
					g.reservedBy = CLAIM + c[0];
				}
				else
				{
					index(g);
				}
			}
		}
	}

	private void removeSrc(Src s)
	{
		for (Seg g : s.segs)
		{
			unindex(g);
		}
		srcs.remove(s.ref);
		s.book.srcs.remove(s);
	}

	/** The book, its compact stubs turned into sources (callers read or change its lots). */
	private Book book(String scope, int item)
	{
		Book b = bookRaw(scope, item);
		hydrate(b);
		return b;
	}

	/** The book as it is (watermarks only: its lots may still be compact). */
	private Book bookRaw(String scope, int item)
	{
		return books.computeIfAbsent(Book.key(scope, item), k -> new Book(scope, item));
	}

	private String scopeOf(String account)
	{
		String s = scopeOfAccount.get(account);
		return s != null ? s : account;
	}

	private String groupOfScope(String scope)
	{
		return scope != null && scope.startsWith("g:") ? scope.substring(2) : null;
	}

	// ------------------------------------------------------------------ lot index

	private void index(Seg g)
	{
		if (!g.indexed && g.free() && g.src.inflow && g.src.usable && g.pool != null && srcs.get(g.src.ref) == g.src)
		{
			g.src.book.open.get(g.pool).add(g);
			g.indexed = true;
		}
	}

	private void unindex(Seg g)
	{
		if (g.indexed)
		{
			g.src.book.open.get(g.pool).remove(g);
			g.indexed = false;
		}
	}

	/**
	 * Cuts [a, b) out of a source, keeping the index consistent. The segments inside are returned unindexed: the
	 * caller changes them and must {@link #index} any it leaves free.
	 */
	private List<Seg> cut(Src s, long a, long b)
	{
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

	private void merge(Src s)
	{
		List<Seg> segs = s.segs;
		for (int i = segs.size() - 1; i > 0; i--)
		{
			Seg a = segs.get(i - 1);
			Seg b = segs.get(i);
			if (a.to == b.from && a.sameState(b))
			{
				unindex(a);
				unindex(b);
				a.to = b.to;
				segs.remove(i);
				index(a);
			}
		}
	}

	// ------------------------------------------------------------------ events

	private void onInflow(Src s)
	{
		if (s.fill)
		{
			String consumedBy = consumedBy(s);
			if (consumedBy != null)
			{
				List<Tx.L> legs = new ArrayList<>();
				for (Seg g : freeSegs(s))
				{
					legs.add(new Tx.L(s, g.from, g.to));
				}
				if (!legs.isEmpty())
				{
					Tx t = newTx(TxKind.WRITEOFF, s.account, s.book, s.key);
					t.in.addAll(legs);
					t.writeoffMode = WriteoffMode.LOSS;
					t.reason = "consumed";
					t.provenance = consumedBy;
					t.pool = s.basePool;
					t.closedAt = s.orderTime;
					finish(t);
				}
				return;
			}
			closeShorts(s);
		}
	}

	private List<Seg> freeSegs(Src s)
	{
		List<Seg> out = new ArrayList<>();
		for (Seg g : s.segs)
		{
			if (g.free())
			{
				out.add(g);
			}
		}
		return out;
	}

	/** The next buy closes open shorts (awaiting re-buy) of its book, oldest first. */
	private void closeShorts(Src buy)
	{
		Book b = buy.book;
		List<Tx> shorts = null;
		for (Tx t : b.txs)
		{
			if (t.isOpen() && t.eventKey.compareTo(buy.key) < 0 && t.out.get(0).src.book == b)
			{
				if (shorts == null)
				{
					shorts = new ArrayList<>();
				}
				shorts.add(t);
			}
		}
		if (shorts == null)
		{
			return;
		}
		shorts.sort(Comparator.comparing((Tx t) -> t.eventKey));
		for (Tx open : shorts)
		{
			List<Seg> free = freeSegs(buy);
			if (free.isEmpty())
			{
				return;
			}
			long need = open.outQty();
			List<Tx.L> legs = new ArrayList<>();
			Pool pool = free.get(0).pool;
			long got = 0;
			for (Seg g : free)
			{
				if (got == need || g.pool != pool)
				{
					break;
				}
				long take = Math.min(need - got, g.qty());
				legs.add(new Tx.L(buy, g.from, g.from + take));
				got += take;
			}
			Tx.L sale = open.out.get(0);
			String decision = open.shortOf;
			String pv = open.provenance;
			deactivate(open);
			Tx closed = newTx(TxKind.REVERSE, sale.src.account, b, buy.key);
			closed.in.addAll(legs);
			closed.out.add(new Tx.L(sale.src, sale.from, sale.from + got));
			closed.pool = pool;
			closed.provenance = PV_SHORT;
			closed.shortOf = decision;
			closed.openedAt = sale.src.orderTime;
			closed.closedAt = buy.orderTime;
			finish(closed);
			if (got < need)
			{
				awaiting(sale.src, sale.from + got, sale.to, decision, pv);
			}
		}
	}

	private Tx awaiting(Src sale, long from, long to, String decision, String pv)
	{
		Tx t = newTx(TxKind.REVERSE, sale.account, sale.book, sale.key);
		t.state = TxState.AWAITING_REBUY;
		t.method = Method.USER;
		t.out.add(new Tx.L(sale, from, to));
		t.provenance = pv;
		t.shortOf = decision;
		t.openedAt = sale.orderTime;
		t.closedAt = sale.orderTime;
		finish(t);
		return t;
	}

	private void onOutflow(Src s)
	{
		// ranges not yet covered, split by the decisions that target them (latest decision per unit wins)
		for (long[] r : uncoveredRanges(s))
		{
			long a = r[0];
			while (a < r[1])
			{
				DecisionRecord d = decisionAt(s, a);
				long b = r[1];
				// extend while the same decision (or none) applies
				long e = a + 1;
				while (e < b && decisionAt(s, e) == d)
				{
					e = nextBoundary(s, e, b);
				}
				b = Math.min(b, e);
				if (d == null)
				{
					regular(s, a, b, Method.V2, null);
				}
				else
				{
					applyOutflowDecision(d, s, a, b);
				}
				a = b;
			}
		}
	}

	private List<long[]> uncoveredRanges(Src s)
	{
		List<long[]> out = new ArrayList<>();
		for (Seg g : s.segs)
		{
			if (g.owner == null)
			{
				if (!out.isEmpty() && out.get(out.size() - 1)[1] == g.from)
				{
					out.get(out.size() - 1)[1] = g.to;
				}
				else
				{
					out.add(new long[]{g.from, g.to});
				}
			}
		}
		return out;
	}

	/** Next unit after {@code u} where the set of decisions targeting the source may change. */
	private long nextBoundary(Src s, long u, long limit)
	{
		long next = limit;
		for (DecisionRecord d : targeting(s.ref))
		{
			if (d.getFrom() > u && d.getFrom() < next)
			{
				next = d.getFrom();
			}
			if (d.getTo() > u && d.getTo() < next)
			{
				next = d.getTo();
			}
		}
		return next;
	}

	private DecisionRecord decisionAt(Src s, long unit)
	{
		DecisionRecord best = null;
		for (DecisionRecord d : targeting(s.ref))
		{
			if (unit >= d.getFrom() && unit < d.getTo() && isOutflowOp(d.getOp()))
			{
				best = d; // targeting() is in journal order: the latest wins
			}
		}
		return best;
	}

	private static boolean isOutflowOp(DecisionOp op)
	{
		return op == DecisionOp.SWAP_REVERSE || op == DecisionOp.SWAP_REGULAR || op == DecisionOp.RECIPE
			|| op == DecisionOp.PRODUCED;
	}

	/**
	 * Effective decisions by what the hot paths look up, in journal order, rebuilt on the first lookup after a change.
	 * The per-source lookups (pool, rules, trade flags) used to scan every decision: a recalculation cost lots ×
	 * decisions, so a batch of decisions on one item grew quadratically with the decisions of the profile.
	 */
	private static final class DecisionIndex
	{
		final Map<String, List<DecisionRecord>> byTarget = new HashMap<>();
		/** Source ref → decisions naming it as a ref (re-buys, recipe lots). */
		final Map<String, List<DecisionRecord>> byRef = new HashMap<>();
		/** Standing rules with a policy template (not dismiss rules). */
		final List<DecisionRecord> rules = new ArrayList<>();
		/** Trade id → the last pool tag decision with a pool. */
		final Map<String, DecisionRecord> poolTags = new HashMap<>();
		/** Trade id → the last delete / include decision. */
		final Map<String, DecisionRecord> tradeToggles = new HashMap<>();
		/** Write-offs, transfers and moves: events of a replay. */
		final List<DecisionRecord> events = new ArrayList<>();
		/** The same by order key. */
		final TreeMap<OKey, DecisionRecord> eventKeys = new TreeMap<>();
	}

	private DecisionIndex decisionIndex;

	private DecisionIndex index()
	{
		if (decisionIndex == null)
		{
			DecisionIndex x = new DecisionIndex();
			for (DecisionRecord d : decisions.values())
			{
				if (effective(d))
				{
					indexDecision(x, d, true);
				}
			}
			decisionIndex = x;
		}
		return decisionIndex;
	}

	/**
	 * Adds a decision to the index, or removes it: the lists stay in journal order (by first-stored position), so the
	 * index after a change equals one rebuilt from scratch.
	 */
	private void indexDecision(DecisionIndex x, DecisionRecord d, boolean add)
	{
		int ord = decisionOrder.get(d.getId());
		if (d.getRef() != null && d.getFrom() != null && d.getTo() != null)
		{
			place(x.byTarget.computeIfAbsent(d.getRef(), k -> new ArrayList<>()), d, ord, add);
		}
		for (String r : new LinkedHashSet<>(d.getRefs()))
		{
			List<DecisionRecord> l = x.byRef.computeIfAbsent(r, k -> new ArrayList<>());
			int n = Collections.frequency(d.getRefs(), r);
			for (int i = 0; i < n; i++)
			{
				place(l, d, ord, add);
			}
			if (l.isEmpty())
			{
				x.byRef.remove(r);
			}
		}
		if (d.getType() == DecisionType.RULE && d.getRule() != null && !d.getRule().isDismiss())
		{
			place(x.rules, d, ord, add);
		}
		if (d.getOp() == DecisionOp.POOL_TRADE && d.getTradeId() != null && d.getPool() != null)
		{
			lastOf(x.poolTags, d, ord, add);
		}
		if ((d.getOp() == DecisionOp.DELETE_TRADE || d.getOp() == DecisionOp.INCLUDE_TRADE) && d.getTradeId() != null)
		{
			lastOf(x.tradeToggles, d, ord, add);
		}
		if (isEventOp(d.getOp()))
		{
			place(x.events, d, ord, add);
			if (add)
			{
				x.eventKeys.put(decisionKey(d), d);
			}
			else
			{
				x.eventKeys.remove(decisionKey(d));
			}
		}
	}

	/** Inserts {@code d} at its journal position, or removes one copy of it. */
	private void place(List<DecisionRecord> l, DecisionRecord d, int ord, boolean add)
	{
		int lo = 0;
		int hi = l.size();
		while (lo < hi)
		{
			int mid = (lo + hi) >>> 1;
			if (decisionOrder.get(l.get(mid).getId()) < ord)
			{
				lo = mid + 1;
			}
			else
			{
				hi = mid;
			}
		}
		if (add)
		{
			l.add(lo, d);
		}
		else if (lo < l.size() && l.get(lo).getId().equals(d.getId()))
		{
			l.remove(lo);
		}
	}

	/** Trade id → the latest such decision: the map holds it; a removal falls back to the previous one in force. */
	private void lastOf(Map<String, DecisionRecord> m, DecisionRecord d, int ord, boolean add)
	{
		DecisionRecord cur = m.get(d.getTradeId());
		if (add)
		{
			if (cur == null || decisionOrder.get(cur.getId()) <= ord)
			{
				m.put(d.getTradeId(), d);
			}
			return;
		}
		if (cur == null || !cur.getId().equals(d.getId()))
		{
			return;
		}
		// the latest goes: find the one before it (rare: an undone pool tag or delete)
		m.remove(d.getTradeId());
		boolean toggle = d.getOp() != DecisionOp.POOL_TRADE;
		DecisionRecord best = null;
		for (DecisionRecord x : decisions.values())
		{
			if (x != d && effective(x) && d.getTradeId().equals(x.getTradeId()) && (toggle
				? x.getOp() == DecisionOp.DELETE_TRADE || x.getOp() == DecisionOp.INCLUDE_TRADE
				: x.getOp() == DecisionOp.POOL_TRADE && x.getPool() != null))
			{
				best = x;
			}
		}
		if (best != null)
		{
			m.put(d.getTradeId(), best);
		}
	}

	private static boolean sameIndex(DecisionIndex a, DecisionIndex b)
	{
		return nonEmpty(a.byTarget).equals(nonEmpty(b.byTarget)) && nonEmpty(a.byRef).equals(nonEmpty(b.byRef))
			&& a.rules.equals(b.rules) && a.poolTags.equals(b.poolTags) && a.tradeToggles.equals(b.tradeToggles)
			&& a.events.equals(b.events) && new ArrayList<>(a.eventKeys.values()).equals(new ArrayList<>(b.eventKeys.values()));
	}

	private static Map<String, List<DecisionRecord>> nonEmpty(Map<String, List<DecisionRecord>> m)
	{
		Map<String, List<DecisionRecord>> out = new HashMap<>();
		m.forEach((k, v) -> {
			if (!v.isEmpty())
			{
				out.put(k, v);
			}
		});
		return out;
	}

	private static String abbreviate(String s)
	{
		return s.length() <= 20_000 ? s : s.substring(0, 20_000) + "… (" + s.length() + " chars)";
	}

	private static String describe(DecisionIndex x)
	{
		java.util.function.Function<Collection<DecisionRecord>, String> ids = c -> {
			StringBuilder b = new StringBuilder("[");
			c.forEach(d -> b.append(RecordCodec.encode(d)).append(','));
			return b.append(']').toString();
		};
		StringBuilder b = new StringBuilder();
		new TreeMap<>(x.byTarget).forEach((k, v) -> { if (!v.isEmpty()) b.append("t ").append(k).append(ids.apply(v)); });
		new TreeMap<>(x.byRef).forEach((k, v) -> { if (!v.isEmpty()) b.append("r ").append(k).append(ids.apply(v)); });
		b.append("rules").append(ids.apply(x.rules));
		new TreeMap<>(x.poolTags).forEach((k, v) -> b.append("p ").append(k).append(RecordCodec.encode(v)));
		new TreeMap<>(x.tradeToggles).forEach((k, v) -> b.append("g ").append(k).append(RecordCodec.encode(v)));
		b.append("events").append(ids.apply(x.events)).append(ids.apply(x.eventKeys.values()));
		return b.toString();
	}

	/** One decision replaced {@code old} (null: new) by {@code now} (null: removed): the index follows. */
	private void decisionChanged(DecisionRecord old, DecisionRecord now)
	{
		if (decisionIndex == null)
		{
			return;
		}
		if (old != null && effective(old))
		{
			indexDecision(decisionIndex, old, false);
		}
		if (now != null && effective(now))
		{
			indexDecision(decisionIndex, now, true);
		}
	}

	private List<DecisionRecord> targeting(String ref)
	{
		List<DecisionRecord> l = index().byTarget.get(ref);
		return l == null ? Collections.emptyList() : l;
	}

	private boolean effective(DecisionRecord d)
	{
		return d.isActive() && !dropped.contains(d.getId());
	}

	private void decisionsChanged()
	{
		decisionIndex = null;
	}

	/** Regular matching of units [a, b) of an outflow: merch_next, then the sell pools by causal FIFO; then produced. */
	private void regular(Src s, long a, long b, Method method, String decisionPv)
	{
		long u = a;
		TxKind kind = outflowKind(s);
		{
			PolicyRecord next = s.fill ? merchNext(s) : null;
			if (next != null)
			{
				long left = next.getCount() - merchProgress.getOrDefault(next.getId(), 0L);
				if (left > 0)
				{
					long took = take(s, u, Math.min(b, u + left), Pool.MERCH, kind, method,
						decisionPv != null ? decisionPv : "policy:" + next.getId());
					u += took;
				}
			}
			for (Pool p : sellPools(s))
			{
				if (u >= b)
				{
					break;
				}
				u += take(s, u, b, p, kind, method, decisionPv != null ? decisionPv : PV_FIFO);
			}
		}
		if (u < b && s.fill)
		{
			Object[] produced = producedBy(s);
			if (produced != null)
			{
				produced(s, u, b, (ProducedMode) produced[0], null, Method.V2, (String) produced[1]);
			}
		}
	}

	/** Takes up to b - a units by causal FIFO from one pool; writes one transaction; returns the units funded. */
	private long take(Src s, long a, long b, Pool pool, TxKind kind, Method method, String pv)
	{
		List<Tx.L> legs = fifo(s.book, pool, b - a, s.key, null);
		long got = 0;
		for (Tx.L l : legs)
		{
			got += l.qty();
		}
		if (got == 0)
		{
			return 0;
		}
		Tx t = newTx(kind, s.account, s.book, s.key);
		t.in.addAll(legs);
		t.out.add(new Tx.L(s, a, a + got));
		t.pool = pool;
		t.method = method;
		t.provenance = pv;
		t.closedAt = s.orderTime;
		if (kind == TxKind.WRITEOFF)
		{
			t.writeoffMode = WriteoffMode.LOSS;
			t.reason = s.movementKind == MovementKind.DROP ? "dropped" : s.movementKind == MovementKind.GIFT ? "gift" : "consumed";
		}
		finish(t);
		return got;
	}

	/**
	 * Collects up to {@code need} free units of a pool available before {@code at}, earliest first. The returned legs
	 * are not owned yet: {@link #finish} assigns them.
	 */
	private List<Tx.L> fifo(Book b, Pool pool, long need, OKey at, Set<Seg> skip)
	{
		List<Tx.L> legs = new ArrayList<>(1);
		if (need <= 0)
		{
			return legs;
		}
		long got = 0;
		for (Seg g : b.open.get(pool))
		{
			if (got >= need)
			{
				break;
			}
			if (!g.availableFor(at))
			{
				break;
			}
			if (!g.free())
			{
				continue;
			}
			long take = Math.min(need - got, g.qty());
			legs.add(new Tx.L(g.src, g.from, g.from + take));
			got += take;
		}
		return legs;
	}

	private TxKind outflowKind(Src s)
	{
		if (s.fill)
		{
			return TxKind.FLIP;
		}
		switch (s.movementKind)
		{
			case ALCH:
				return TxKind.ALCH;
			case PLAYER_TRADE:
				return TxKind.TRADE;
			case TRANSFER:
				return TxKind.TRANSFER;
			case CONSUMED:
			case DROP:
			case GIFT:
				return TxKind.WRITEOFF;
			default:
				return TxKind.FLIP;
		}
	}

	private void produced(Src s, long a, long b, ProducedMode mode, Long uv, Method method, String pv)
	{
		Tx t = newTx(TxKind.PRODUCED, s.account, s.book, s.key);
		t.out.add(new Tx.L(s, a, b));
		t.producedMode = mode;
		t.method = method;
		t.provenance = pv;
		t.closedAt = s.orderTime;
		if (mode == ProducedMode.MARKET)
		{
			t.unitValue = uv != null ? uv : prices.unitValue(s.item, s.orderTime);
		}
		finish(t);
	}

	// ------------------------------------------------------------------ outflow decisions

	private void applyOutflowDecision(DecisionRecord d, Src s, long a, long b)
	{
		String pv = "decision:" + d.getId();
		switch (d.getOp())
		{
			case SWAP_REGULAR:
				regular(s, a, b, Method.USER, pv);
				break;
			case PRODUCED:
				produced(s, a, b, d.getProducedMode() == null ? ProducedMode.NONE : d.getProducedMode(), d.getUnitValue(),
					Method.USER, pv);
				break;
			case SWAP_REVERSE:
				swapReverse(d, s, a, b);
				break;
			case RECIPE:
				recipe(d, s, a, b);
				break;
			default:
				regular(s, a, b, Method.V2, null);
		}
	}

	private void swapReverse(DecisionRecord d, Src sale, long a, long b)
	{
		String pv = "decision:" + d.getId();
		// the buy a regular flip would have used is displaced to Kept (decision 6)
		long need = b - a;
		for (Pool p : sellPools(sale))
		{
			if (need <= 0)
			{
				break;
			}
			for (Tx.L l : fifo(sale.book, p, need, sale.key, null))
			{
				for (Seg g : cut(l.src, l.from, l.to))
				{
					unindex(g);
					g.pool = Pool.PERSONAL;
					index(g);
				}
				merge(l.src);
				sale.book.poolEvents.add(new Book.PoolEvent(sale.key, l.src, l.from, l.to, Pool.PERSONAL, null, d.getId()));
				need -= l.qty();
			}
		}
		// the re-buys reserved for this decision fund the reverse flip; the rest waits for a re-buy
		List<Tx.L> legs = takeReserved(d.getId(), b - a);
		long got = 0;
		long rebuyAt = Long.MIN_VALUE;
		Pool pool = null;
		for (Tx.L l : legs)
		{
			got += l.qty();
			rebuyAt = Math.max(rebuyAt, l.src.orderTime);
			pool = pool == null ? segPool(l) : pool;
		}
		if (got > 0)
		{
			Tx t = newTx(TxKind.REVERSE, sale.account, sale.book, sale.key);
			t.in.addAll(legs);
			t.out.add(new Tx.L(sale, a, a + got));
			t.method = Method.USER;
			t.provenance = pv;
			t.pool = pool;
			t.openedAt = sale.orderTime;
			t.closedAt = rebuyAt;
			finish(t);
		}
		if (a + got < b)
		{
			awaiting(sale, a + got, b, d.getId(), pv);
		}
	}

	private Pool segPool(Tx.L l)
	{
		for (Seg g : l.src.segs)
		{
			if (g.from <= l.from && g.to > l.from)
			{
				return g.pool;
			}
		}
		return Pool.FLIP;
	}

	/** Takes up to {@code n} units reserved by a decision, in reservation order. Unreserves them (owned by finish). */
	private List<Tx.L> takeReserved(String decisionId, long n)
	{
		List<Tx.L> legs = new ArrayList<>();
		List<Seg> res = reservations.get(decisionId);
		if (res == null)
		{
			return legs;
		}
		// the reserved units as the sources hold them now (a reserved segment may have been cut since), in reservation order
		Set<Src> order = new LinkedHashSet<>();
		for (Seg g : res)
		{
			order.add(g.src);
		}
		long got = 0;
		for (Src s : order)
		{
			for (Seg g : s.segs)
			{
				if (got >= n)
				{
					break;
				}
				if (g.owner != null || !decisionId.equals(g.reservedBy))
				{
					continue;
				}
				long take = Math.min(n - got, g.qty());
				legs.add(new Tx.L(g.src, g.from, g.from + take));
				got += take;
			}
		}
		for (Tx.L l : legs)
		{
			for (Seg g : l.src.cut(l.from, l.to))
			{
				g.reservedBy = null;
			}
		}
		return legs;
	}

	// ------------------------------------------------------------------ recipes

	private final class RecipeBuild
	{
		final DecisionRecord d;
		final Src sale;
		final List<Tx.L> legs = new ArrayList<>();
		/** Tree with node leg indices pointing into {@link #legs}. */
		RecipeNode tree;
		boolean unknown;
		long otherCost;
		long retained;
		final List<Src> crafts = new ArrayList<>();
		final List<Tx.L> makes = new ArrayList<>();
		/** Reserved legs per decision ref index. */
		final Map<Integer, List<Tx.L>> refLegs = new HashMap<>();

		RecipeBuild(DecisionRecord d, Src sale)
		{
			this.d = d;
			this.sale = sale;
		}
	}

	private void recipe(DecisionRecord d, Src sale, long a, long b)
	{
		RecipeBuild rb = new RecipeBuild(d, sale);
		// explicit lots: every unit reserved for the decision, by ref
		List<Seg> res = reservations.getOrDefault(d.getId(), Collections.emptyList());
		for (int i = 0; i < d.getRefs().size(); i++)
		{
			String ref = d.getRefs().get(i);
			List<Tx.L> legs = new ArrayList<>();
			Src held = null;
			for (Seg g : res)
			{
				if (g.src.ref.equals(ref))
				{
					held = g.src;
					break;
				}
			}
			// the reserved units as the source holds them now (a reserved segment may have been cut since)
			for (Seg g : held == null ? Collections.<Seg>emptyList() : held.segs)
			{
				if (g.owner == null && d.getId().equals(g.reservedBy))
				{
					legs.add(new Tx.L(g.src, g.from, g.to));
				}
			}
			for (Tx.L l : legs)
			{
				for (Seg g : l.src.cut(l.from, l.to))
				{
					g.reservedBy = null;
				}
			}
			rb.refLegs.put(i, legs);
		}
		long[] used = new long[1];
		RecipeNode tree = d.getTree();
		if (a != d.getFrom() || b != d.getTo())
		{
			// a later decision covers part of the sale: the recipe makes only [a, b), so every quantity of the tree is
			// its conserving share of that range (review M15)
			tree = scaleTree(tree, a - d.getFrom(), b - d.getFrom(), d.getTo() - d.getFrom());
		}
		RecipeNode root = tree.toBuilder().qty(b - a).build();
		NodeCost rc = node(rb, root, used);
		if (rc.node == null || rb.legs.isEmpty())
		{
			// nothing to make it from (no ingredient lot before the sale): never a record without inputs
			for (List<Tx.L> legs : rb.refLegs.values())
			{
				for (Tx.L l : legs)
				{
					for (Seg g : l.src.cut(l.from, l.to))
					{
						index(g);
					}
				}
			}
			if (d.getId().equals(strictRecipe))
			{
				// the decision being made now: refused (decision-time validation)
				throw new LedgerException("recipe " + d.getId() + ": no ingredient lots before the sale");
			}
			// a recipe that can no longer be funded (its ingredients went to an earlier sale meanwhile): degraded, the
			// units stay a missing buy (Unresolved) and the decision applies again once a lot is there (review B3)
			return;
		}
		rb.tree = rc.node;
		long rootRest = root.batch() - root.getQty();
		if (rootRest > 0 && root.getLeftover() != null)
		{
			// the root batch made more than was sold: the extra product units are a craft lot (same rule as any node)
			Long leftoverCost = rc.batch == null ? null : rc.batch - Shares.share(rc.batch, 0, root.getQty(), root.batch());
			MovementRecord m = MovementRecord.builder().id(Refs.id(root.getLeftover())).account(sale.account)
				.itemId(root.getItemId()).qty(rootRest).value(leftoverCost).type(MovementKind.CRAFT)
				.at(rc.inputsAt == Long.MIN_VALUE ? sale.orderTime : rc.inputsAt).origin(Origin.ENGINE).build();
			Src craft = movementSrc(m, now);
			rb.crafts.add(craft);
			rb.makes.add(new Tx.L(craft, 0, rootRest));
			if (leftoverCost != null)
			{
				rb.retained += leftoverCost;
			}
		}
		Long cost = null;
		boolean known = !rb.unknown;
		long c = 0;
		for (Tx.L l : rb.legs)
		{
			Long v = l.src.value(l.from, l.to);
			if (v == null)
			{
				known = false;
			}
			else
			{
				c = Math.addExact(c, v);
			}
		}
		if (known)
		{
			cost = c;
		}
		Tx t = newTx(TxKind.RECIPE, sale.account, sale.book, sale.key);
		t.in.addAll(rb.legs);
		t.out.add(new Tx.L(sale, a, b));
		t.mk.addAll(rb.makes);
		t.method = Method.USER;
		t.provenance = "decision:" + d.getId();
		t.tree = rb.tree;
		t.otherCost = rb.otherCost;
		t.retained = known ? rb.retained : 0;
		long last = sale.orderTime;
		for (Tx.L l : rb.legs)
		{
			last = Math.max(last, l.src.orderTime);
		}
		t.closedAt = last;
		t.costOverride = cost;
		t.costOverrideSet = true;
		t.produces.addAll(rb.crafts);
		finish(t);
		for (Src craft : rb.crafts)
		{
			craft.producer = t;
			registerCraft(craft);
		}
	}

	/**
	 * The part of a recipe tree for units {@code [a, b)} of the {@code q} units it was made for: quantities, batches and
	 * other costs are conserving shares (the parts of a split add up to the whole). Leftover craft lots of a part that
	 * doesn't start at unit 0 get their own ref (two parts never share a lot). Nodes scaled to nothing are left out.
	 */
	static RecipeNode scaleTree(RecipeNode n, long a, long b, long q)
	{
		RecipeNode.RecipeNodeBuilder x = n.toBuilder().clearChildren();
		long qty = Shares.share(n.getQty(), a, b, q);
		long produced = n.getProduced() > 0 ? Shares.share(n.getProduced(), a, b, q) : 0;
		x.qty(qty).produced(produced > qty ? produced : 0).otherCost(Shares.share(n.getOtherCost(), a, b, q));
		if (n.getLeftover() != null && a > 0)
		{
			x.leftover(n.getLeftover() + ".u" + a);
		}
		x.clearCoProducts();
		for (RecipeNode.CoProduct co : n.getCoProducts())
		{
			long cq = Shares.share(co.getQty(), a, b, q);
			if (cq > 0)
			{
				x.coProduct(new RecipeNode.CoProduct(co.getItemId(), cq, a > 0 ? co.getLot() + ".u" + a : co.getLot(), co.getWeight()));
			}
		}
		if (x.build().getCoProducts().isEmpty())
		{
			x.weight(0);
		}
		for (RecipeNode c : n.getChildren())
		{
			RecipeNode sc = scaleTree(c, a, b, q);
			if (sc.getQty() > 0)
			{
				x.child(sc);
			}
		}
		RecipeNode out = x.build();
		boolean wasFifo = n.getLegs().isEmpty() && n.getChildren().isEmpty() && n.getOtherCost() == 0;
		if (!wasFifo && out.getLegs().isEmpty() && out.getChildren().isEmpty() && out.getOtherCost() == 0)
		{
			// everything below it scaled to nothing: never turn an intermediate into a FIFO node of its own item
			return out.toBuilder().qty(0).build();
		}
		return out;
	}

	private static final class NodeCost
	{
		RecipeNode node;
		Long batch;
		long inputsAt = Long.MIN_VALUE;
	}

	private NodeCost node(RecipeBuild rb, RecipeNode n, long[] unused)
	{
		NodeCost nc = new NodeCost();
		RecipeNode.RecipeNodeBuilder out = n.toBuilder().clearLegs().clearChildren();
		Long batch = n.getOtherCost();
		rb.otherCost += n.getOtherCost();
		if (n.getLegs().isEmpty() && n.getChildren().isEmpty() && n.getOtherCost() == 0)
		{
			// FIFO node: q units of its own item, causal to the sale
			Book b = book(rb.sale.book.scope, n.getItemId());
			OKey at = rb.sale.key;
			// the recipe uses the ingredient at the sale: a late ingredient fact before it must recalculate (review B3)
			b.consumedTo = OKey.max(b.consumedTo, at);
			b.lastOutflow = OKey.max(b.lastOutflow, at);
			List<Tx.L> legs = fifo(b, Pool.FLIP, n.getQty(), at, null);
			long got = 0;
			for (Tx.L l : legs)
			{
				got += l.qty();
				out.leg(rb.legs.size());
				rb.legs.add(l);
				// own them now so a sibling FIFO node of the same item takes the next units
				for (Seg g : cut(l.src, l.from, l.to))
				{
					g.reservedBy = "recipe:" + rb.d.getId();
				}
			}
			for (Tx.L l : legs)
			{
				for (Seg g : l.src.cut(l.from, l.to))
				{
					g.reservedBy = null;
				}
			}
			if (got < n.getQty())
			{
				rb.unknown = true;
			}
			batch = sumValues(legs, batch);
			for (Tx.L l : legs)
			{
				nc.inputsAt = Math.max(nc.inputsAt, l.src.orderTime);
			}
			// an ingredient with no lot at all leaves the tree (its units are a missing buy: the cost is unknown)
			nc.node = legs.isEmpty() ? null : out.build();
			nc.batch = got < n.getQty() ? null : batch;
			return nc;
		}
		for (int i : n.getLegs())
		{
			for (Tx.L l : rb.refLegs.getOrDefault(i, Collections.emptyList()))
			{
				out.leg(rb.legs.size());
				rb.legs.add(l);
				batch = sumValues(Collections.singletonList(l), batch);
				nc.inputsAt = Math.max(nc.inputsAt, l.src.orderTime);
			}
			if (rb.refLegs.getOrDefault(i, Collections.emptyList()).isEmpty() && !explicitLots(rb.d, n))
			{
				rb.unknown = true;
				batch = null;
			}
		}
		if (explicitLots(rb.d, n))
		{
			// lots of its own item: exactly its batch; units its refs no longer hold (used by a frozen result, or by
			// an earlier recipe) come from FIFO lots of the item, causal to the sale, like a FIFO node
			long got = 0;
			for (int i : n.getLegs())
			{
				for (Tx.L l : rb.refLegs.getOrDefault(i, Collections.emptyList()))
				{
					got += l.qty();
				}
			}
			if (got < n.batch())
			{
				stats.explicitShort += n.batch() - got;
				NodeCost rest = node(rb, RecipeNode.builder().itemId(n.getItemId()).qty(n.batch() - got).build(), unused);
				if (rest.node != null)
				{
					for (int li : rest.node.getLegs())
					{
						out.leg(li);
					}
				}
				nc.inputsAt = Math.max(nc.inputsAt, rest.inputsAt);
				batch = rest.batch == null || batch == null ? null : Math.addExact(batch, rest.batch);
				if (rest.batch == null)
				{
					rb.unknown = true;
				}
			}
		}
		for (RecipeNode child : n.getChildren())
		{
			NodeCost cc = node(rb, child, unused);
			if (cc.node != null)
			{
				out.child(cc.node);
			}
			nc.inputsAt = Math.max(nc.inputsAt, cc.inputsAt);
			if (cc.batch == null || batch == null)
			{
				batch = null;
			}
			else
			{
				batch = Math.addExact(batch, Shares.share(cc.batch, 0, child.getQty(), child.batch()));
			}
			long rest = child.batch() - child.getQty();
			if (rest > 0 && child.getLeftover() != null)
			{
				Long leftoverCost = cc.batch == null ? null : cc.batch - Shares.share(cc.batch, 0, child.getQty(), child.batch());
				String id = Refs.id(child.getLeftover());
				MovementRecord m = MovementRecord.builder().id(id).account(rb.sale.account).itemId(child.getItemId())
					.qty(rest).value(leftoverCost).type(MovementKind.CRAFT).at(cc.inputsAt == Long.MIN_VALUE ? rb.sale.orderTime : cc.inputsAt)
					.origin(Origin.ENGINE).build();
				Src craft = movementSrc(m, now);
				rb.crafts.add(craft);
				rb.makes.add(new Tx.L(craft, 0, rest));
				if (leftoverCost != null)
				{
					rb.retained += leftoverCost;
				}
			}
		}
		batch = coProducts(rb, n, batch, nc.inputsAt);
		nc.node = out.build();
		nc.batch = batch;
		return nc;
	}

	/**
	 * The other items a node's batch made (review M22): each becomes a craft lot of its own item at its weight's share of
	 * the batch cost (null when the cost is unknown); returns what is left for the node's own units.
	 */
	private Long coProducts(RecipeBuild rb, RecipeNode n, Long batch, long inputsAt)
	{
		if (n.getCoProducts().isEmpty())
		{
			return batch;
		}
		long total = n.getWeight();
		for (RecipeNode.CoProduct co : n.getCoProducts())
		{
			total += co.getWeight();
		}
		long w = n.getWeight();
		long coCost = 0;
		for (RecipeNode.CoProduct co : n.getCoProducts())
		{
			Long v = batch == null || total <= 0 ? null : Shares.share(batch, w, w + co.getWeight(), total);
			w += co.getWeight();
			MovementRecord m = MovementRecord.builder().id(Refs.id(co.getLot())).account(rb.sale.account).itemId(co.getItemId())
				.qty(co.getQty()).value(v).type(MovementKind.CRAFT).at(inputsAt == Long.MIN_VALUE ? rb.sale.orderTime : inputsAt)
				.origin(Origin.ENGINE).build();
			Src craft = movementSrc(m, now);
			rb.crafts.add(craft);
			rb.makes.add(new Tx.L(craft, 0, co.getQty()));
			if (v != null)
			{
				rb.retained += v;
				coCost += v;
			}
		}
		return batch == null ? null : batch - coCost;
	}

	private static Long sumValues(List<Tx.L> legs, Long base)
	{
		if (base == null)
		{
			return null;
		}
		long sum = base;
		for (Tx.L l : legs)
		{
			Long v = l.src.value(l.from, l.to);
			if (v == null)
			{
				return null;
			}
			sum = Math.addExact(sum, v);
		}
		return sum;
	}

	private void registerCraft(Src craft)
	{
		srcs.put(craft.ref, craft);
		Book b = book(scopeOf(craft.account), craft.item);
		craft.book = b;
		b.srcs.add(craft);
		craft.basePool = resolvePool(craft);
		Seg seg = new Seg(craft, 0, craft.qty, craft.inflow ? craft.basePool : null, craft.orderTime);
		craft.segs.add(seg);
		index(seg);
		if (craft.inflow)
		{
			lateLots.add(craft);
		}
	}

	// ------------------------------------------------------------------ decision events (at the decision time)

	private OKey decisionKey(DecisionRecord d)
	{
		return new OKey(d.getMadeAt(), OKey.DECISION, d.getMadeAt(), d.getId(), 0);
	}

	private static boolean isEventOp(DecisionOp op)
	{
		return op == DecisionOp.WRITEOFF || op == DecisionOp.TRANSFER || op == DecisionOp.MOVE;
	}

	private void onDecisionEvent(DecisionRecord d)
	{
		Src s = src(d.getRef());
		if (s == null || !s.usable)
		{
			return;
		}
		String pv = "decision:" + d.getId();
		OKey at = decisionKey(d);
		switch (d.getOp())
		{
			case MOVE:
			{
				for (Seg g : cut(s, d.getFrom(), d.getTo()))
				{
					if (g.free())
					{
						unindex(g);
						g.pool = d.getPool();
						g.avail = d.getMadeAt();
						index(g);
						s.book.poolEvents.add(new Book.PoolEvent(at, s, g.from, g.to, d.getPool(), d.getMadeAt(), d.getId()));
					}
				}
				merge(s);
				break;
			}
			case WRITEOFF:
			{
				List<Tx.L> legs = takeReserved(d.getId(), Long.MAX_VALUE);
				if (legs.isEmpty())
				{
					return;
				}
				Tx t = newTx(TxKind.WRITEOFF, s.account, s.book, at);
				t.in.addAll(legs);
				t.method = Method.USER;
				t.provenance = pv;
				t.writeoffMode = d.getWriteoffMode();
				t.reason = d.getReason();
				t.otherCost = d.getOtherCost() == null ? 0 : d.getOtherCost();
				t.pool = segPool(legs.get(0));
				t.closedAt = d.getMadeAt();
				finish(t);
				break;
			}
			case TRANSFER:
			{
				List<Tx.L> legs = takeReserved(d.getId(), Long.MAX_VALUE);
				if (legs.isEmpty())
				{
					return;
				}
				long q = 0;
				Long cost = 0L;
				for (Tx.L l : legs)
				{
					q += l.qty();
					Long v = l.src.value(l.from, l.to);
					cost = cost == null || v == null ? null : cost + v;
				}
				MovementRecord outM = MovementRecord.builder().id(d.getId() + ".out").account(s.account).itemId(s.item)
					.qty(-q).value(cost).type(MovementKind.TRANSFER).at(d.getMadeAt()).origin(Origin.ENGINE).build();
				MovementRecord inM = MovementRecord.builder().id(d.getId() + ".in").account(d.getToAccount()).itemId(s.item)
					.qty(q).value(cost).type(MovementKind.TRANSFER).at(d.getMadeAt()).origin(Origin.ENGINE).build();
				Src outS = movementSrc(outM, now);
				Src inS = movementSrc(inM, now);
				Tx t = newTx(TxKind.TRANSFER, s.account, s.book, at);
				t.in.addAll(legs);
				t.method = Method.USER;
				t.provenance = pv;
				t.pool = segPool(legs.get(0));
				t.closedAt = d.getMadeAt();
				t.produces.add(outS);
				t.produces.add(inS);
				outS.producer = t;
				inS.producer = t;
				registerCraft(outS);
				registerCraft(inS);
				lateLots.remove(inS); // available from the transfer on: later events see it in order
				t.out.add(new Tx.L(outS, 0, q));
				finish(t);
				break;
			}
			default:
				break;
		}
	}

	// ------------------------------------------------------------------ late lots: fund missing buys after them

	private void fillGaps(Book b, OKey from)
	{
		for (Src s : new ArrayList<>(b.srcs.tailSet(probe(from), true)))
		{
			if (s.inflow || !s.usable || s.engineMade())
			{
				continue;
			}
			for (long[] r : uncoveredRanges(s))
			{
				long u = r[0];
				TxKind kind = outflowKind(s);
				for (Pool p : sellPools(s))
				{
					if (u >= r[1])
					{
						break;
					}
					long got = take(s, u, r[1], p, kind, Method.V2, PV_FIFO);
					if (got > 0)
					{
						stats.gapFills++;
					}
					u += got;
				}
			}
		}
	}

	private static Src probe(OKey k)
	{
		return new Src("", "", false, null, 0, true, 0, 0L, 0, k, 0, 0, null, null, null);
	}

	// ------------------------------------------------------------------ transactions

	private Tx newTx(TxKind kind, String account, Book book, OKey eventKey)
	{
		Tx t = new Tx();
		t.kind = kind;
		t.account = account;
		t.group = groupOfScope(book.scope);
		t.eventKey = eventKey;
		return t;
	}

	/** Computes totals and activates the transaction (owns its units). */
	private void finish(Tx t)
	{
		Long cost = 0L;
		for (Tx.L l : t.in)
		{
			Long v = l.src.value(l.from, l.to);
			cost = cost == null || v == null ? null : Math.addExact(cost, v);
		}
		if (t.costOverrideSet)
		{
			cost = t.costOverride;
		}
		Long proceeds = 0L;
		long tax = 0;
		for (Tx.L l : t.out)
		{
			Long v = l.src.value(l.from, l.to);
			proceeds = proceeds == null || v == null ? null : Math.addExact(proceeds, v);
			tax += l.src.taxShare(l.from, l.to);
		}
		Long opened = null;
		for (Tx.L l : t.in)
		{
			opened = opened == null ? l.src.orderTime : Math.min(opened, l.src.orderTime);
		}
		if (t.openedAt == null)
		{
			t.openedAt = opened;
		}
		t.tax = tax;
		switch (t.kind)
		{
			case WRITEOFF:
				t.cost = cost;
				t.proceeds = 0L;
				t.tax = 0;
				t.profit = t.writeoffMode == WriteoffMode.CLOSE ? Long.valueOf(0) : cost == null ? null : -(cost + t.otherCost);
				break;
			case TRANSFER:
				t.cost = cost;
				t.proceeds = cost;
				t.tax = 0;
				t.profit = cost == null ? null : 0L;
				break;
			case PRODUCED:
				t.proceeds = proceeds;
				if (proceeds == null)
				{
					t.cost = null;
				}
				else if (t.producedMode == ProducedMode.NONE)
				{
					t.cost = proceeds - tax;
				}
				else if (t.producedMode == ProducedMode.ZERO)
				{
					t.cost = 0L;
				}
				else
				{
					t.cost = t.unitValue == null ? null : Math.multiplyExact(t.unitValue, t.outQty());
				}
				t.profit = t.cost == null || proceeds == null ? null : proceeds - tax - t.cost;
				break;
			case REVERSE:
				t.proceeds = proceeds;
				if (t.isOpen())
				{
					t.cost = null;
					t.profit = null;
				}
				else
				{
					t.cost = cost;
					t.profit = cost == null || proceeds == null ? null : proceeds - tax - cost;
				}
				break;
			default:
				t.cost = cost;
				t.proceeds = proceeds;
				t.profit = cost == null || proceeds == null ? null : proceeds - tax - cost - t.otherCost + t.retained;
		}
		activate(t);
		cmdCreated.add(t);
	}

	private void activate(Tx t)
	{
		t.active = true;
		for (Tx.L l : t.in)
		{
			for (Seg g : cut(l.src, l.from, l.to))
			{
				unindex(g);
				g.owner = t;
				g.reservedBy = null;
			}
			l.src.book.txs.add(t);
		}
		for (Tx.L l : t.out)
		{
			for (Seg g : cut(l.src, l.from, l.to))
			{
				g.owner = t;
			}
			l.src.book.txs.add(t);
		}
		if (t.id != null)
		{
			active.put(t.id, t);
		}
		countPolicy(t, +1);
	}

	private void countPolicy(Tx t, int sign)
	{
		if (t.provenance != null && t.provenance.startsWith("policy:") && t.pool == Pool.MERCH)
		{
			merchProgress.merge(t.provenance.substring(7), sign * t.inQty(), Long::sum);
		}
	}

	/** Releases a transaction's units (inputs back to lots in the pool they were taken from) and its crafted sources. */
	private void deactivate(Tx t)
	{
		if (!t.active)
		{
			return;
		}
		t.active = false;
		countPolicy(t, -1);
		if (t.id != null)
		{
			active.remove(t.id);
			cmdDeactivated.add(t);
		}
		for (Tx.L l : t.in)
		{
			for (Seg g : l.src.cut(l.from, l.to))
			{
				if (g.owner == t)
				{
					g.owner = null;
					index(g);
				}
			}
			merge(l.src);
			l.src.book.txs.remove(t);
		}
		for (Tx.L l : t.out)
		{
			for (Seg g : l.src.cut(l.from, l.to))
			{
				if (g.owner == t)
				{
					g.owner = null;
				}
			}
			merge(l.src);
			l.src.book.txs.remove(t);
		}
		for (Src p : t.produces)
		{
			if (srcs.get(p.ref) == p)
			{
				removeSrc(p);
			}
		}
	}

	// ================================================================== recalculation

	/**
	 * Recalculates the books from an order key on (time-ordered replay with reservations), then journals only the
	 * difference. The books touched by released transactions are pulled in, and the start moves back until every
	 * released transaction is re-made by the replay.
	 */
	void rematch(Collection<Book> seed, OKey from)
	{
		for (Book b : seed)
		{
			if (!b.hydrated)
			{
				throw new IllegalStateException("recalculation on a book seeded from derived state: " + b);
			}
		}
		stats.rematches++;
		Set<Book> bs = new LinkedHashSet<>(seed);
		OKey t0 = from;
		Map<String, List<Seg>> candidates = reservationCandidates();
		Set<Tx> touched;
		while (true)
		{
			touched = new LinkedHashSet<>();
			for (Book b : bs)
			{
				for (Tx t : b.txs)
				{
					if (!t.isLegacy() && isTouched(t, t0))
					{
						touched.add(t);
					}
				}
			}
			// decisions replayed from t0 need their reserved units back
			for (Map.Entry<String, List<Seg>> e : candidates.entrySet())
			{
				DecisionRecord d = decisions.get(e.getKey());
				if (!replayedFrom(d, t0, bs))
				{
					continue;
				}
				for (Seg g : e.getValue())
				{
					for (Seg cur : g.src.segs)
					{
						if (cur.owner != null && cur.to > g.from && cur.from < g.to && !cur.owner.isLegacy())
						{
							touched.add(cur.owner);
						}
					}
				}
			}
			// cascade: consumers of crafted lots whose producer is released
			boolean grew = true;
			while (grew)
			{
				grew = false;
				for (Tx t : new ArrayList<>(touched))
				{
					for (Src p : t.produces)
					{
						for (Seg g : p.segs)
						{
							if (g.owner != null && g.owner != t && !g.owner.isLegacy() && touched.add(g.owner))
							{
								grew = true;
							}
						}
					}
				}
			}
			boolean changed = false;
			for (Tx t : touched)
			{
				if (t.eventKey.compareTo(t0) < 0)
				{
					t0 = t.eventKey;
					changed = true;
				}
				for (Tx.L l : legs(t))
				{
					if (bs.add(l.src.book))
					{
						changed = true;
					}
				}
			}
			for (Map.Entry<String, List<Seg>> e : candidates.entrySet())
			{
				DecisionRecord d = decisions.get(e.getKey());
				if (replayedFrom(d, t0, bs))
				{
					for (Book b : decisionBooks(d))
					{
						if (bs.add(b))
						{
							changed = true;
						}
					}
				}
			}
			if (!changed)
			{
				break;
			}
		}
		final OKey start = t0;
		if (snapshot != null)
		{
			snapshot.save(bs);
		}
		for (Tx t : touched)
		{
			release(t, start);
		}
		rebuildLots(bs, start);
		reserve(candidates, bs, start);
		replay(bs, start);
		clearReservations();
		for (Book b : bs)
		{
			recomputeLastOutflow(b);
			if (b.lateFrom != null && b.lateFrom.compareTo(start) >= 0)
			{
				b.lateFrom = null;
				b.lateAnchors.clear();
			}
		}
	}

	private static List<Tx.L> legs(Tx t)
	{
		List<Tx.L> all = new ArrayList<>(t.in.size() + t.out.size() + t.mk.size());
		all.addAll(t.in);
		all.addAll(t.out);
		all.addAll(t.mk);
		return all;
	}

	private static boolean isTouched(Tx t, OKey from)
	{
		if (t.eventKey.compareTo(from) >= 0)
		{
			return true;
		}
		for (Tx.L l : t.in)
		{
			if (l.src.key.compareTo(from) >= 0)
			{
				return true;
			}
		}
		for (Tx.L l : t.out)
		{
			if (l.src.key.compareTo(from) >= 0)
			{
				return true;
			}
		}
		for (Tx.L l : t.mk)
		{
			if (l.src.key.compareTo(from) >= 0)
			{
				return true;
			}
		}
		return false;
	}

	/** Whether a decision's effect is re-made by a replay of {@code bs} from {@code from}. */
	private boolean replayedFrom(DecisionRecord d, OKey from, Set<Book> bs)
	{
		if (d == null || !effective(d))
		{
			return false;
		}
		Src s = src(d.getRef());
		if (s == null || !bs.contains(s.book))
		{
			return false;
		}
		OKey at = isEventOp(d.getOp()) ? decisionKey(d) : s.key;
		return at.compareTo(from) >= 0;
	}

	private List<Book> decisionBooks(DecisionRecord d)
	{
		List<Book> out = new ArrayList<>();
		Src s = d.getRef() == null ? null : src(d.getRef());
		if (s != null)
		{
			out.add(s.book);
			if (d.getOp() == DecisionOp.TRANSFER && d.getToAccount() != null)
			{
				out.add(book(scopeOf(d.getToAccount()), s.item));
			}
			if (d.getOp() == DecisionOp.RECIPE && d.getTree() != null)
			{
				collectItems(d.getTree(), out, s.book.scope);
			}
		}
		for (String r : d.getRefs())
		{
			Src x = src(r);
			if (x != null)
			{
				out.add(x.book);
			}
		}
		return out;
	}

	private void collectItems(RecipeNode n, List<Book> out, String scope)
	{
		out.add(book(scope, n.getItemId()));
		for (RecipeNode.CoProduct co : n.getCoProducts())
		{
			out.add(book(scope, co.getItemId()));
		}
		for (RecipeNode c : n.getChildren())
		{
			collectItems(c, out, scope);
		}
	}

	private void release(Tx t, OKey start)
	{
		if (!t.active)
		{
			return;
		}
		Tx.L sale = PV_SHORT.equals(t.provenance) && !t.out.isEmpty() ? t.out.get(0) : null;
		String shortOf = t.shortOf;
		String pv = t.provenance;
		deactivate(t);
		if (sale != null && sale.src.key.compareTo(start) < 0 && srcs.get(sale.src.ref) == sale.src)
		{
			// the closure of an older short is undone: the short is open again until the replay closes it
			DecisionRecord d = shortOf == null ? null : decisions.get(shortOf);
			awaiting(sale.src, sale.from, sale.to, shortOf, d == null ? pv : "decision:" + shortOf);
		}
	}

	/** Restores free units' pools to their state at {@code start}: base pool, then pool events before it. */
	private void rebuildLots(Set<Book> bs, OKey start)
	{
		for (Book b : bs)
		{
			b.poolEvents.removeIf(e -> e.at.compareTo(start) >= 0);
			Map<Src, List<Book.PoolEvent>> bySrc = new IdentityHashMap<>();
			for (Book.PoolEvent e : b.poolEvents)
			{
				bySrc.computeIfAbsent(e.src, k -> new ArrayList<>()).add(e);
			}
			for (Src s : b.srcs)
			{
				if (!s.inflow)
				{
					continue;
				}
				s.basePool = resolvePool(s);
				List<Book.PoolEvent> events = bySrc.getOrDefault(s, Collections.emptyList());
				List<Seg> rebuilt = new ArrayList<>();
				for (Seg g : s.segs)
				{
					unindex(g);
					if (g.owner != null)
					{
						rebuilt.add(g);
						continue;
					}
					// attribute runs over [g.from, g.to)
					List<Seg> runs = new ArrayList<>();
					runs.add(new Seg(s, g.from, g.to, s.basePool, s.orderTime));
					for (Book.PoolEvent e : events)
					{
						List<Seg> next = new ArrayList<>();
						for (Seg r : runs)
						{
							if (e.to <= r.from || e.from >= r.to)
							{
								next.add(r);
								continue;
							}
							if (r.from < e.from)
							{
								next.add(new Seg(s, r.from, e.from, r.pool, r.avail));
							}
							long lo = Math.max(r.from, e.from);
							long hi = Math.min(r.to, e.to);
							next.add(new Seg(s, lo, hi, e.pool, e.avail != null ? e.avail : r.avail));
							if (r.to > e.to)
							{
								next.add(new Seg(s, e.to, r.to, r.pool, r.avail));
							}
						}
						runs = next;
					}
					rebuilt.addAll(runs);
				}
				s.segs.clear();
				s.segs.addAll(rebuilt);
				for (Seg g : s.segs)
				{
					index(g);
				}
				merge(s);
				applyClaims(s);
			}
			for (Src s : b.srcs)
			{
				if (!s.inflow)
				{
					merge(s);
				}
			}
		}
	}

	/**
	 * Units each effective decision reserves (in journal order, so an earlier decision wins a shared re-buy): the
	 * lowest units of its refs not used by a legacy transaction and not reserved by an earlier decision; write-off /
	 * transfer reserve their exact target units.
	 */
	private Map<String, List<Seg>> reservationCandidates()
	{
		Map<String, List<Seg>> out = new LinkedHashMap<>();
		Map<Src, List<long[]>> taken = new IdentityHashMap<>();
		for (DecisionRecord d : decisions.values())
		{
			if (!effective(d))
			{
				continue;
			}
			List<Seg> res = new ArrayList<>();
			switch (d.getOp())
			{
				case WRITEOFF:
				case TRANSFER:
				{
					Src s = src(d.getRef());
					if (s != null)
					{
						res.add(new Seg(s, d.getFrom(), d.getTo(), null, 0));
						taken.computeIfAbsent(s, k -> new ArrayList<>()).add(new long[]{d.getFrom(), d.getTo()});
					}
					break;
				}
				case SWAP_REVERSE:
				case RECIPE:
				{
					Src target = src(d.getRef());
					if (target == null || d.getRefs().isEmpty())
					{
						break;
					}
					long need = d.getOp() == DecisionOp.SWAP_REVERSE ? effectiveUnits(d, target) : Long.MAX_VALUE;
					// recipe nodes picking lots of their own item take only the units they use (explicit lots)
					Map<Integer, long[]> caps = d.getOp() == DecisionOp.RECIPE ? explicitLotCaps(d) : Collections.emptyMap();
					for (int ri = 0; ri < d.getRefs().size(); ri++)
					{
						String r = d.getRefs().get(ri);
						Src s = src(r);
						long[] cap = caps.get(ri);
						if (d.getOp() == DecisionOp.RECIPE)
						{
							need = cap != null ? cap[0] : Long.MAX_VALUE;
						}
						if (s == null || !s.inflow || need <= 0)
						{
							continue;
						}
						List<long[]> busy = new ArrayList<>(taken.getOrDefault(s, Collections.emptyList()));
						for (Seg g : s.segs)
						{
							if (g.owner != null && g.owner.isLegacy())
							{
								busy.add(new long[]{g.from, g.to});
							}
						}
						for (long[] free : complement(busy, s.qty))
						{
							if (need <= 0)
							{
								break;
							}
							long take = Math.min(need, free[1] - free[0]);
							res.add(new Seg(s, free[0], free[0] + take, null, 0));
							taken.computeIfAbsent(s, k -> new ArrayList<>()).add(new long[]{free[0], free[0] + take});
							if (need != Long.MAX_VALUE)
							{
								need -= take;
							}
							if (cap != null)
							{
								cap[0] -= take;
							}
						}
					}
					break;
				}
				default:
					break;
			}
			if (!res.isEmpty())
			{
				out.put(d.getId(), res);
			}
		}
		return out;
	}

	/**
	 * Recipe nodes whose lots are all of the node's own item (a v1 recipe flip's exact buys, or lots the user picked):
	 * ref index → the units still to take for that node, shared by its refs in order. Such a node uses
	 * {@link RecipeNode#batch()} units, so its refs reserve only those instead of every free unit (a buy shared by
	 * several recipes, or partly sold as a flip). Other refs (ingredient lots of a component batch) keep reserving the
	 * whole free part of the ref.
	 */
	private Map<Integer, long[]> explicitLotCaps(DecisionRecord d)
	{
		if (d.getTree() == null)
		{
			return Collections.emptyMap();
		}
		Map<Integer, long[]> out = new HashMap<>();
		explicitLotCaps(d, d.getTree(), out);
		return out;
	}

	private void explicitLotCaps(DecisionRecord d, RecipeNode n, Map<Integer, long[]> out)
	{
		if (explicitLots(d, n))
		{
			long[] cap = {n.batch()};
			for (int i : n.getLegs())
			{
				out.putIfAbsent(i, cap);
			}
		}
		for (RecipeNode c : n.getChildren())
		{
			explicitLotCaps(d, c, out);
		}
	}

	/** A leaf whose legs are all lots of its own item: it takes exactly its batch from them. */
	private boolean explicitLots(DecisionRecord d, RecipeNode n)
	{
		if (n.getLegs().isEmpty() || !n.getChildren().isEmpty() || !n.getCoProducts().isEmpty())
		{
			return false;
		}
		for (int i : n.getLegs())
		{
			Src s = i >= 0 && i < d.getRefs().size() ? src(d.getRefs().get(i)) : null;
			if (s == null || s.item != n.getItemId())
			{
				return false;
			}
		}
		return true;
	}

	private long effectiveUnits(DecisionRecord d, Src target)
	{
		long n = 0;
		for (long u = d.getFrom(); u < d.getTo(); u++)
		{
			if (decisionAt(target, u) == d)
			{
				n++;
			}
			if (n > 1_000_000)
			{
				return d.getTo() - d.getFrom();
			}
		}
		return n;
	}

	private static List<long[]> complement(List<long[]> busy, long q)
	{
		busy.sort(Comparator.comparingLong(x -> x[0]));
		List<long[]> out = new ArrayList<>();
		long u = 0;
		for (long[] b : busy)
		{
			if (b[0] > u)
			{
				out.add(new long[]{u, b[0]});
			}
			u = Math.max(u, b[1]);
		}
		if (u < q)
		{
			out.add(new long[]{u, q});
		}
		return out;
	}

	private void reserve(Map<String, List<Seg>> candidates, Set<Book> bs, OKey start)
	{
		reservations.clear();
		for (Map.Entry<String, List<Seg>> e : candidates.entrySet())
		{
			DecisionRecord d = decisions.get(e.getKey());
			if (!replayedFrom(d, start, bs))
			{
				continue;
			}
			List<Seg> held = new ArrayList<>();
			for (Seg c : e.getValue())
			{
				if (srcs.get(c.src.ref) != c.src)
				{
					continue;
				}
				for (Seg g : cut(c.src, c.from, c.to))
				{
					if (g.owner == null && g.reservedBy == null)
					{
						unindex(g);
						g.reservedBy = d.getId();
						held.add(g);
					}
				}
			}
			reservations.put(d.getId(), held);
		}
	}

	private void clearReservations()
	{
		// by source, not by the reserved segments: a segment cut or merged during the replay is another object whose
		// reservation would be left behind (and block the units in every later command)
		Set<Src> touched = Collections.newSetFromMap(new IdentityHashMap<>());
		for (List<Seg> l : reservations.values())
		{
			for (Seg g : l)
			{
				touched.add(g.src);
			}
		}
		for (Src s : touched)
		{
			boolean changed = false;
			for (Seg g : s.segs)
			{
				if (g.reservedBy != null && reservations.containsKey(g.reservedBy))
				{
					g.reservedBy = null;
					index(g);
					changed = true;
				}
			}
			if (changed)
			{
				merge(s);
			}
		}
		reservations.clear();
	}

	private void replay(Set<Book> bs, OKey start)
	{
		replaying = true;
		lateLots.clear();
		List<Object> events = new ArrayList<>();
		Map<Object, OKey> keys = new IdentityHashMap<>();
		for (Book b : bs)
		{
			for (Src s : b.srcs.tailSet(probe(start), true))
			{
				if (s.usable && !s.engineMade())
				{
					events.add(s);
					keys.put(s, s.key);
				}
			}
		}
		for (DecisionRecord d : index().events)
		{
			{
				Src s = src(d.getRef());
				OKey k = decisionKey(d);
				if (s != null && bs.contains(s.book) && k.compareTo(start) >= 0)
				{
					events.add(d);
					keys.put(d, k);
				}
			}
		}
		events.sort(Comparator.comparing(keys::get));
		for (Object e : events)
		{
			stats.replayedEvents++;
			if (e instanceof Src)
			{
				Src s = (Src) e;
				if (s.inflow)
				{
					onInflow(s);
				}
				else
				{
					onOutflow(s);
				}
			}
			else
			{
				onDecisionEvent((DecisionRecord) e);
			}
		}
		for (int i = 0; i < lateLots.size(); i++)
		{
			Src lot = lateLots.get(i);
			if (srcs.get(lot.ref) == lot)
			{
				fillGaps(lot.book, lot.key);
			}
		}
		lateLots.clear();
		replaying = false;
	}

	private void recomputeLastOutflow(Book b)
	{
		OKey last = OKey.max(b.floor, b.consumedTo);
		for (Iterator<Src> it = b.srcs.descendingIterator(); it.hasNext(); )
		{
			Src s = it.next();
			if (!s.inflow && s.usable && !s.engineMade())
			{
				last = OKey.max(last, s.key);
				break;
			}
		}
		b.lastOutflow = last;
	}

	// ------------------------------------------------------------------ regroup

	private void regroup()
	{
		Map<String, String> next = new HashMap<>();
		for (GroupRecord g : groups.values())
		{
			for (String m : g.getMembers())
			{
				next.putIfAbsent(m, "g:" + g.getId());
			}
		}
		Set<String> changedAccounts = new HashSet<>();
		Set<String> all = new HashSet<>(next.keySet());
		all.addAll(scopeOfAccount.keySet());
		for (String a : all)
		{
			if (!Objects.equals(next.get(a), scopeOfAccount.get(a)))
			{
				changedAccounts.add(a);
			}
		}
		if (changedAccounts.isEmpty())
		{
			return;
		}
		// membership applies to the whole history: release everything of the old books, re-key, replay from the start
		hydrateAll();
		Set<Book> old = new LinkedHashSet<>();
		for (Src s : srcs.values())
		{
			if (changedAccounts.contains(s.account))
			{
				old.add(s.book);
			}
		}
		for (Book b : old)
		{
			for (Tx t : new ArrayList<>(b.txs))
			{
				if (!t.isLegacy())
				{
					deactivate(t);
				}
			}
		}
		scopeOfAccount.clear();
		scopeOfAccount.putAll(next);
		Set<Book> bs = new LinkedHashSet<>(old);
		for (Src s : new ArrayList<>(srcs.values()))
		{
			if (!changedAccounts.contains(s.account) || s.engineMade())
			{
				continue;
			}
			Book nb = book(scopeOf(s.account), s.item);
			if (nb != s.book)
			{
				for (Seg g : s.segs)
				{
					unindex(g);
				}
				s.book.srcs.remove(s);
				s.book = nb;
				nb.srcs.add(s);
				for (Seg g : s.segs)
				{
					index(g);
				}
			}
			bs.add(nb);
		}
		for (Book b : bs)
		{
			b.poolEvents.clear();
			b.lastOutflow = OKey.MIN;
		}
		cmdWhy = "rematch";
		rebuildLots(bs, OKey.MIN);
		reserve(reservationCandidates(), bs, OKey.MIN);
		replay(bs, OKey.MIN);
		clearReservations();
		for (Book b : bs)
		{
			recomputeLastOutflow(b);
		}
	}

	// ------------------------------------------------------------------ choices

	private void onPolicy(PolicyRecord p)
	{
		PolicyRecord old = policies.remove(p.getId());
		if (!p.isDeleted())
		{
			policies.put(p.getId(), p);
		}
		cmdWhy = "decision";
		cmdBy = p.getId();
		OKey from = OKey.MIN;
		boolean past = p.getApplyTo() == ApplyTo.FUTURE_AND_PAST || (old != null && old.getApplyTo() == ApplyTo.FUTURE_AND_PAST);
		if (!past)
		{
			long sn = p.getSince();
			if (old != null)
			{
				sn = Math.min(sn, old.getSince());
			}
			from = timeKey(sn);
		}
		Set<Book> bs = booksFor(p.getAccount(), p.getItemId() == null ? null : Collections.singletonList(p.getItemId()));
		if (old != null && old.getItemId() != null && !Objects.equals(old.getItemId(), p.getItemId()))
		{
			bs.addAll(booksFor(old.getAccount(), Collections.singletonList(old.getItemId())));
		}
		if (!bs.isEmpty())
		{
			rematch(bs, from);
		}
	}

	private static OKey timeKey(long t)
	{
		return new OKey(t, OKey.INFLOW, Long.MIN_VALUE, "", 0);
	}

	/** Books of an account (null = every account) and items (null = every item). */
	private Set<Book> booksFor(String account, List<Integer> items)
	{
		Set<Book> out = new LinkedHashSet<>();
		String scope = account == null ? null : scopeOf(account);
		for (Book b : books.values())
		{
			if ((scope == null || b.scope.equals(scope)) && (items == null || items.isEmpty() || items.contains(b.item)))
			{
				out.add(b);
			}
		}
		return out;
	}

	private void onDecision(DecisionRecord d)
	{
		Change c = prepare(d);
		if (c == null)
		{
			return;
		}
		strictRecipe = d.isActive() && !c.revert && d.getOp() == DecisionOp.RECIPE ? d.getId() : null;
		try
		{
			rematch(c.bs, c.from);
		}
		catch (LedgerException e)
		{
			strictRecipe = null;
			restore(c.prev, d, c.bs, c.from);
			throw e;
		}
		finally
		{
			strictRecipe = null;
		}
	}

	/** A stored decision whose recalculation is still to run: the books and the order key it starts at. */
	private static final class Change
	{
		final DecisionRecord prev;
		final DecisionRecord d;
		final boolean revert;
		final Set<Book> bs;
		final OKey from;

		Change(DecisionRecord prev, DecisionRecord d, boolean revert, Set<Book> bs, OKey from)
		{
			this.prev = prev;
			this.d = d;
			this.revert = revert;
			this.bs = bs;
			this.from = from;
		}
	}

	private static boolean same(DecisionRecord a, DecisionRecord b)
	{
		return a != null && sameEncoding(a, b);
	}

	/**
	 * Whether two records journal the same line. Equal records always do (the encoding is a function of the fields), so
	 * that common case skips the encoding; unequal ones still compare encoded, because a few unequal records encode the
	 * same (an {@code extra} key the record also has, a null that decodes to a default).
	 */
	private static boolean sameEncoding(LedgerRecord a, LedgerRecord b)
	{
		return a.equals(b) || RecordCodec.encode(a).equals(RecordCodec.encode(b));
	}

	/**
	 * Everything {@link #onDecision} does before its recalculation: validates, stores and returns what to recalculate,
	 * or null when nothing is (an unchanged line, a dismissal, a choice without books). Throws {@link LedgerException}
	 * before anything changed.
	 */
	private Change prepare(DecisionRecord d)
	{
		DecisionRecord prev = decisions.get(d.getId());
		if (same(prev, d))
		{
			return null;
		}
		if (d.getType() == DecisionType.DISMISS || d.getOp() == DecisionOp.NONE)
		{
			store(d);
			return null;
		}
		boolean revert = prev != null && prev.isActive() && !d.isActive();
		if (d.isActive() && !revert)
		{
			validate(d);
		}
		cmdWhy = revert ? "revert" : d.getOp() == DecisionOp.REMATCH ? "rematch" : "decision";
		cmdBy = d.getId();
		Set<Book> bs = new LinkedHashSet<>();
		OKey[] from = {null};
		if (prev != null && effective(prev))
		{
			scope(prev, bs, from);
		}
		store(d);
		if (d.getOp() == DecisionOp.REMATCH && d.isActive())
		{
			// unpinned decisions in its scope are dropped and their suggestions re-evaluated
			List<Integer> items = d.getItemId() == null ? null : Collections.singletonList(d.getItemId());
			Set<String> mine = new HashSet<>();
			for (DecisionRecord x : decisions.values())
			{
				if (x != d && !x.isPinned() && x.isActive() && x.getRef() != null && x.getOp() != DecisionOp.REMATCH)
				{
					Src s = src(x.getRef());
					if (s != null && (d.getAccount() == null || s.book.scope.equals(scopeOf(d.getAccount())))
						&& (items == null || items.contains(s.item)) && (d.getSince() == null || s.orderTime >= d.getSince()))
					{
						mine.add(x.getId());
					}
				}
			}
			droppedBy.put(d.getId(), mine);
			recomputeDropped();
		}
		else if (d.getOp() == DecisionOp.REMATCH && droppedBy.remove(d.getId()) != null)
		{
			// the rematch is undone: what it dropped applies again
			recomputeDropped();
		}
		if (d.isActive() || revert)
		{
			scope(d, bs, from);
		}
		if (d.getOp() == DecisionOp.DELETE_TRADE || d.getOp() == DecisionOp.INCLUDE_TRADE)
		{
			for (Src s : fillsOf(d.getTradeId()))
			{
				s.usable = tradeUsable(d.getTradeId()) && !frozen(s);
			}
		}
		return bs.isEmpty() || from[0] == null ? null : new Change(prev, d, revert, bs, from[0]);
	}

	/**
	 * Undoes a decision refused in the middle of its recalculation: the previous version comes back and the same
	 * books are recalculated again, so "refused, then nothing changed" holds (review B3). Released transactions
	 * re-made identically keep their ids.
	 */
	private void restore(DecisionRecord prev, DecisionRecord d, Set<Book> bs, OKey from)
	{
		clearReservations();
		replaying = false;
		lateLots.clear();
		decisionChanged(prev == null ? decisions.remove(d.getId()) : decisions.put(d.getId(), prev), prev);
		rematch(bs, from);
		List<LedgerRecord> diverged = commit();
		if (!diverged.isEmpty())
		{
			// the books were not a time-ordered replay before (stub or late-locked data): what the restore re-derived
			// is kept, the caller's journal doesn't list it
			stats.restoreDivergences += diverged.size();
		}
	}

	private void recomputeDropped()
	{
		dropped.clear();
		for (Set<String> ids : droppedBy.values())
		{
			dropped.addAll(ids);
		}
		decisionsChanged();
	}

	private void store(DecisionRecord d)
	{
		decisionOrder.putIfAbsent(d.getId(), decisionOrder.size());
		decisionChanged(decisions.put(d.getId(), d), d);
	}

	/** The books a decision touches and the order key its effect starts at. */
	private void scope(DecisionRecord d, Set<Book> bs, OKey[] from)
	{
		switch (d.getOp())
		{
			case REMATCH:
			{
				List<Integer> items = d.getItemId() == null ? null : Collections.singletonList(d.getItemId());
				bs.addAll(booksFor(d.getAccount(), items));
				lower(from, d.getSince() == null ? OKey.MIN : timeKey(d.getSince()));
				return;
			}
			case POLICY:
			{
				Rule r = d.getRule();
				List<Integer> items = r == null || r.getWhen() == null ? null : r.getWhen().getItems();
				bs.addAll(booksFor(d.getAccount(), items));
				boolean past = d.getApplyTo() == ApplyTo.FUTURE_AND_PAST;
				lower(from, past ? OKey.MIN : timeKey(d.getSince() != null ? d.getSince() : d.getMadeAt()));
				return;
			}
			case POOL_TRADE:
			case DELETE_TRADE:
			case INCLUDE_TRADE:
			{
				for (Src s : fillsOf(d.getTradeId()))
				{
					bs.add(s.book);
					lower(from, s.key);
				}
				return;
			}
			default:
				break;
		}
		Src s = d.getRef() == null ? null : src(d.getRef());
		if (s == null)
		{
			return;
		}
		bs.addAll(decisionBooks(d));
		lower(from, isEventOp(d.getOp()) ? decisionKey(d) : s.key);
		if (!isEventOp(d.getOp()))
		{
			for (String r : d.getRefs())
			{
				Src x = src(r);
				if (x != null)
				{
					lower(from, x.key);
				}
			}
		}
	}

	private static void lower(OKey[] from, OKey k)
	{
		from[0] = from[0] == null ? k : OKey.min(from[0], k);
	}

	/** A decision must apply cleanly before it is journaled (docs/v2/records.md §10.1). */
	private void validate(DecisionRecord d)
	{
		DecisionOp op = d.getOp();
		if (op == DecisionOp.REMATCH || op == DecisionOp.POLICY)
		{
			return;
		}
		if (op == DecisionOp.POOL_TRADE || op == DecisionOp.DELETE_TRADE || op == DecisionOp.INCLUDE_TRADE)
		{
			if (!trades.containsKey(d.getTradeId()) && fillsOf(d.getTradeId()).isEmpty())
			{
				throw new LedgerException("unknown trade " + d.getTradeId());
			}
			return;
		}
		Src s = src(d.getRef());
		if (s == null)
		{
			throw new LedgerException("unknown source " + d.getRef());
		}
		if (d.getFrom() < 0 || d.getTo() > s.qty || d.getFrom() >= d.getTo())
		{
			throw new LedgerException("units [" + d.getFrom() + "," + d.getTo() + ") out of range for " + d.getRef());
		}
		if (!s.usable)
		{
			throw new LedgerException(d.getRef() + " belongs to an excluded or deleted trade");
		}
		switch (op)
		{
			case MOVE:
			case WRITEOFF:
			case TRANSFER:
				if (!s.inflow)
				{
					throw new LedgerException(op.wire() + " needs inflow units: " + d.getRef());
				}
				for (Seg g : s.segs)
				{
					if (g.to > d.getFrom() && g.from < d.getTo() && !g.free())
					{
						throw new LedgerException("units of " + d.getRef() + " are not open");
					}
				}
				if (op == DecisionOp.TRANSFER && (d.getToAccount() == null || d.getToAccount().equals(s.account)))
				{
					throw new LedgerException("transfer needs another account");
				}
				break;
			case SWAP_REVERSE:
			case SWAP_REGULAR:
			case RECIPE:
			case PRODUCED:
				if (s.inflow)
				{
					throw new LedgerException(op.wire() + " needs outflow units: " + d.getRef());
				}
				for (String r : d.getRefs())
				{
					Src x = src(r);
					if (x == null || !x.inflow || !x.usable)
					{
						throw new LedgerException("ref " + r + " is not a usable inflow");
					}
					if (op == DecisionOp.SWAP_REVERSE && x.key.compareTo(s.key) <= 0)
					{
						throw new LedgerException("a re-buy must come after the sale: " + r);
					}
				}
				if (op == DecisionOp.SWAP_REVERSE && !d.isCascade() && !d.getRefs().isEmpty())
				{
					long free = 0;
					for (String r : d.getRefs())
					{
						for (Seg g : src(r).segs)
						{
							if (g.owner == null || coversTarget(g.owner, d))
							{
								free += g.qty();
							}
						}
					}
					if (free < d.getTo() - d.getFrom())
					{
						throw new LedgerException("the re-buys are already used by other sales (needs cascade)");
					}
				}
				break;
			default:
				break;
		}
	}

	private static boolean coversTarget(Tx t, DecisionRecord d)
	{
		for (Tx.L l : t.out)
		{
			if (l.src.ref.equals(d.getRef()) && l.from < d.getTo() && l.to > d.getFrom())
			{
				return true;
			}
		}
		return false;
	}

	// ------------------------------------------------------------------ pools and policies

	private Pool resolvePool(Src s)
	{
		if (s.fill)
		{
			Pool tag = null;
			TradeRecord t = trades.get(s.id);
			if (t != null && t.getPool() != null)
			{
				tag = t.getPool();
			}
			DecisionRecord d = index().poolTags.get(s.id);
			if (d != null)
			{
				tag = d.getPool();
			}
			if (tag != null)
			{
				return tag;
			}
		}
		else if (s.movement != null && s.movement.getPool() != null)
		{
			return s.movement.getPool();
		}
		DecisionRecord rule = rule(s, PolicyType.POOL);
		if (rule != null && rule.getRule().getPool() != null)
		{
			return rule.getRule().getPool();
		}
		PolicyRecord p = policy(s, PolicyType.POOL);
		return p != null && p.getPool() != null ? p.getPool() : Pool.FLIP;
	}

	private List<Pool> sellPools(Src s)
	{
		DecisionRecord rule = rule(s, PolicyType.SELL);
		if (rule != null && !rule.getRule().getPools().isEmpty())
		{
			return rule.getRule().getPools();
		}
		if (s.movement != null && s.movement.getPool() != null)
		{
			return Collections.singletonList(s.movement.getPool());
		}
		PolicyRecord p = policy(s, PolicyType.SELL);
		return p != null && !p.getPools().isEmpty() ? p.getPools() : Collections.singletonList(Pool.FLIP);
	}

	private PolicyRecord merchNext(Src s)
	{
		PolicyRecord best = null;
		for (PolicyRecord p : policies.values())
		{
			if (p.getType() == PolicyType.MERCH_NEXT && p.getItemId() != null && p.getItemId() == s.item
				&& accountMatches(p.getAccount(), s.account) && s.orderTime >= p.getSince() && p.getCount() != null)
			{
				best = p;
			}
		}
		return best;
	}

	private String consumedBy(Src s)
	{
		DecisionRecord rule = rule(s, PolicyType.CONSUMED);
		if (rule != null)
		{
			return "decision:" + rule.getId();
		}
		PolicyRecord p = policy(s, PolicyType.CONSUMED);
		return p == null ? null : "policy:" + p.getId();
	}

	/** [mode, provenance] when a produced policy or rule covers the sale, else null. */
	private Object[] producedBy(Src s)
	{
		DecisionRecord rule = rule(s, PolicyType.PRODUCED);
		if (rule != null)
		{
			ProducedMode m = rule.getRule().getProducedMode();
			return new Object[]{m == null ? ProducedMode.NONE : m, "decision:" + rule.getId()};
		}
		PolicyRecord p = policy(s, PolicyType.PRODUCED);
		if (p == null)
		{
			return null;
		}
		return new Object[]{p.getProducedMode() == null ? ProducedMode.NONE : p.getProducedMode(), "policy:" + p.getId()};
	}

	/** Item policy beats account policy; the last written wins among equals. */
	private PolicyRecord policy(Src s, PolicyType type)
	{
		PolicyRecord item = null;
		PolicyRecord acct = null;
		for (PolicyRecord p : policies.values())
		{
			if (p.getType() != type || !accountMatches(p.getAccount(), s.account))
			{
				continue;
			}
			if (p.getApplyTo() != ApplyTo.FUTURE_AND_PAST && s.orderTime < p.getSince())
			{
				continue;
			}
			if (p.getItemId() == null)
			{
				acct = p;
			}
			else if (p.getItemId() == s.item)
			{
				item = p;
			}
		}
		return item != null ? item : acct;
	}

	private static boolean accountMatches(String policyAccount, String account)
	{
		return policyAccount == null || policyAccount.equals(account);
	}

	/** Newest matching standing rule with the given policy template. */
	private DecisionRecord rule(Src s, PolicyType type)
	{
		DecisionRecord best = null;
		for (DecisionRecord d : index().rules)
		{
			if (d.getRule().getPolicy() != type)
			{
				continue;
			}
			if (!accountMatches(d.getAccount(), s.account))
			{
				continue;
			}
			long since = d.getSince() != null ? d.getSince() : d.getMadeAt();
			if (d.getApplyTo() != ApplyTo.FUTURE_AND_PAST && s.orderTime < since)
			{
				continue;
			}
			Rule.Predicate w = d.getRule().getWhen();
			if (w != null)
			{
				if (!w.getItems().isEmpty() && !w.getItems().contains(s.item))
				{
					continue;
				}
				if (w.getBuy() != null && w.getBuy() != s.inflow)
				{
					continue;
				}
				if (w.getMinQty() != null && s.qty < w.getMinQty())
				{
					continue;
				}
				if (w.getMinGp() != null && (s.total == null || s.total < w.getMinGp()))
				{
					continue;
				}
				if (!w.getAccounts().isEmpty() && !w.getAccounts().contains(s.account))
				{
					continue;
				}
			}
			best = d;
		}
		return best;
	}

	// ================================================================== commit

	/**
	 * Turns this command's changes into journal records: a transaction released and re-made identically keeps its id
	 * and writes nothing; the rest are voids and new transactions. Engine movements are written when they change.
	 */
	private List<LedgerRecord> commit()
	{
		List<LedgerRecord> out = new ArrayList<>();
		Map<TransactionRecord, List<Tx>> removedBySig = new HashMap<>();
		List<Tx> removed = new ArrayList<>();
		for (Tx t : cmdDeactivated)
		{
			if (t.id != null && !t.active)
			{
				removed.add(t);
				removedBySig.computeIfAbsent(signature(t), k -> new ArrayList<>()).add(t);
			}
		}
		List<Tx> added = new ArrayList<>();
		for (Tx t : cmdCreated)
		{
			if (t.active && t.id == null)
			{
				added.add(t);
			}
		}
		Set<Tx> kept = Collections.newSetFromMap(new IdentityHashMap<>());
		List<Tx> fresh = new ArrayList<>();
		for (Tx t : added)
		{
			// nothing released (the usual in-order fill): no signature to build
			List<Tx> same = removedBySig.isEmpty() ? null : removedBySig.get(signature(t));
			if (same != null && !same.isEmpty())
			{
				Tx old = same.remove(0);
				kept.add(old);
				t.id = old.id;
				t.createdAt = old.createdAt;
				t.provenance = old.provenance;
				t.note = old.note;
				t.supersedes = old.supersedes;
				t.extra = old.extra;
			}
			else
			{
				t.id = ids.next();
				t.createdAt = now;
				fresh.add(t);
			}
			active.put(t.id, t);
		}
		for (Tx t : removed)
		{
			if (!kept.contains(t))
			{
				out.add(VoidRecord.builder().transactionId(t.id).at(now).reason(cmdWhy).by(cmdBy).build());
			}
		}
		for (Tx t : fresh)
		{
			for (Tx r : removed)
			{
				if (!kept.contains(r) && sharesOutput(r, t))
				{
					t.supersedes = r.id;
					break;
				}
			}
		}
		// engine movements: write new / changed, tombstone retracted
		Map<String, MovementRecord> nowEngine = new HashMap<>();
		for (Tx t : added)
		{
			for (Src p : t.produces)
			{
				nowEngine.put(p.id, p.movement);
			}
		}
		Set<String> retracted = new TreeSet<>();
		for (Tx t : removed)
		{
			if (!kept.contains(t))
			{
				for (Src p : t.produces)
				{
					if (!nowEngine.containsKey(p.id) && !hasSrc(p.ref))
					{
						retracted.add(p.id);
					}
				}
			}
		}
		for (String id : retracted)
		{
			MovementRecord last = engineMovements.remove(id);
			if (last != null)
			{
				out.add(last.toBuilder().deleted(true).modifiedAt(now).build());
			}
		}
		for (Map.Entry<String, MovementRecord> e : nowEngine.entrySet())
		{
			MovementRecord last = engineMovements.get(e.getKey());
			if (last == null || !sameEncoding(last, e.getValue()))
			{
				engineMovements.put(e.getKey(), e.getValue());
				out.add(e.getValue());
			}
		}
		for (Tx t : fresh)
		{
			out.add(t.toRecord());
		}
		lastAdded.clear();
		lastAdded.addAll(fresh);
		lastRemoved.clear();
		for (Tx t : removed)
		{
			if (!kept.contains(t))
			{
				lastRemoved.add(t);
			}
		}
		cmdCreated.clear();
		cmdDeactivated.clear();
		return out;
	}

	private static boolean sharesOutput(Tx a, Tx b)
	{
		for (Tx.L x : a.out)
		{
			for (Tx.L y : b.out)
			{
				if (x.src == y.src && x.from < y.to && y.from < x.to)
				{
					return true;
				}
			}
		}
		return false;
	}

	/** Content of a transaction without identity/bookkeeping fields: equal signature = the same locked result. */
	private static TransactionRecord signature(Tx t)
	{
		return signature(t.toRecord());
	}

	// ================================================================== queries

	/** Active transactions as records, in no particular order. */
	public List<TransactionRecord> transactions()
	{
		List<TransactionRecord> out = new ArrayList<>(active.size());
		for (Tx t : active.values())
		{
			out.add(t.toRecord());
		}
		return out;
	}

	public int transactionCount()
	{
		return active.size();
	}

	/** Σ known profit of the active transactions. */
	public long profit()
	{
		long sum = 0;
		for (Tx t : active.values())
		{
			if (t.profit != null)
			{
				sum += t.profit;
			}
		}
		return sum;
	}

	/** Open units (holdings): one entry per run of the same source and pool. */
	public List<OpenUnits> openLots()
	{
		return openLots(null);
	}

	/** {@link #openLots()} of some items only (null = every item). */
	public List<OpenUnits> openLots(Set<Integer> items)
	{
		List<OpenUnits> out = new ArrayList<>();
		if (stubRows > 0)
		{
			for (Book b : books.values())
			{
				if (b.stubs != null && (items == null || items.contains(b.item)))
				{
					stubOpenLots(b.stubs, b.item, out);
				}
			}
		}
		addObjectLots(items, out);
		return out;
	}

	private void addObjectLots(Set<Integer> items, List<OpenUnits> out)
	{
		for (Src s : srcs.values())
		{
			if (!s.inflow || !s.usable || (items != null && !items.contains(s.item)))
			{
				continue;
			}
			OpenUnits cur = null;
			for (Seg g : s.segs)
			{
				if (g.owner != null)
				{
					cur = null;
					continue;
				}
				if (cur != null && cur.to == g.from && cur.pool == g.pool)
				{
					cur = cur.extend(g.to);
					out.set(out.size() - 1, cur);
				}
				else
				{
					cur = new OpenUnits(s.ref, s.account, s.item, g.from, g.to, g.pool, g.avail, s.orderTime, s.qty, s.total);
					out.add(cur);
				}
			}
		}
	}

	/**
	 * {@link #openLots(Set)} for the snapshot: each single-account book still in compact form as one lazy list (its
	 * units in lot order, made on read), everything else in {@code flat}. A large recalculated history keeps ~23k
	 * seeded lots in compact form; the snapshot holding them as objects cost ~2.5 MB.
	 */
	void openLotsForSnapshot(Set<Integer> items, List<OpenUnits> flat, List<StubLots> compact)
	{
		if (stubRows > 0)
		{
			for (Book b : books.values())
			{
				if (b.stubs == null || (items != null && !items.contains(b.item)))
				{
					continue;
				}
				if (groupOfScope(b.scope) == null)
				{
					compact.add(new StubLots(b.stubs, b.item));
				}
				else
				{
					stubOpenLots(b.stubs, b.item, flat);
				}
			}
		}
		addObjectLots(items, flat);
	}

	/**
	 * The open lots of one single-account compact book, as {@link #stubOpenLots} gives them, made on read. Stubs are
	 * immutable, so the list stays what it was when the snapshot was taken.
	 */
	static final class StubLots extends java.util.AbstractList<OpenUnits> implements java.util.RandomAccess
	{
		private final Stubs st;
		final int item;
		/** Merged runs: first run of each entry, or null when no adjacent runs merge (one entry per run). */
		private final int[] starts;
		private final int size;

		StubLots(Stubs st, int item)
		{
			this.st = st;
			this.item = item;
			int runs = st.from.length;
			int n = 0;
			for (int i = 0; i < st.rows(); i++)
			{
				for (int k = st.runStart[i]; k < st.runStart[i + 1]; k++)
				{
					if (k == st.runStart[i] || !mergesWithPrevious(k))
					{
						n++;
					}
				}
			}
			size = n;
			if (n == runs)
			{
				starts = null;
			}
			else
			{
				starts = new int[n];
				int e = 0;
				for (int i = 0; i < st.rows(); i++)
				{
					for (int k = st.runStart[i]; k < st.runStart[i + 1]; k++)
					{
						if (k == st.runStart[i] || !mergesWithPrevious(k))
						{
							starts[e++] = k;
						}
					}
				}
			}
		}

		private boolean mergesWithPrevious(int k)
		{
			return st.to[k - 1] == st.from[k] && st.pool[k - 1] == st.pool[k];
		}

		String account()
		{
			return st.accounts[0];
		}

		@Override
		public int size()
		{
			return size;
		}

		@Override
		public OpenUnits get(int index)
		{
			if (index < 0 || index >= size)
			{
				throw new IndexOutOfBoundsException(String.valueOf(index));
			}
			int k = starts == null ? index : starts[index];
			int row = Arrays.binarySearch(st.runStart, k);
			if (row < 0)
			{
				row = -row - 2;
			}
			else
			{
				while (row + 1 < st.rows() && st.runStart[row + 1] == k)
				{
					row++; // rows always have a run; stay safe
				}
			}
			int end = k + 1;
			while (end < st.runStart[row + 1] && mergesWithPrevious(end))
			{
				end++;
			}
			return new OpenUnits(st.ref(row), st.accounts[row], item, st.from[k], st.to[end - 1], st.pool(k), st.avail[k],
				st.orderTime[row], st.qty[row], st.total(row));
		}
	}

	/** {@link #openLots} of compact stubs: what their sources would give (adjacent runs of one pool merge). */
	static void stubOpenLots(Stubs st, int item, List<OpenUnits> out)
	{
		for (int i = 0; i < st.rows(); i++)
		{
			OpenUnits cur = null;
			Long total = st.total(i);
			for (int k = st.runStart[i]; k < st.runStart[i + 1]; k++)
			{
				Pool pool = st.pool(k);
				if (cur != null && cur.to == st.from[k] && cur.pool == pool)
				{
					cur = cur.extend(st.to[k]);
					out.set(out.size() - 1, cur);
				}
				else
				{
					cur = new OpenUnits(st.ref(i), st.accounts[i], item, st.from[k], st.to[k], pool, st.avail[k], st.orderTime[i],
						st.qty[i], total);
					out.add(cur);
				}
			}
		}
	}

	/** Missing buys (stubs are lots, never outflows): outflow units no active transaction covers. */
	public List<OpenUnits> unfunded()
	{
		List<OpenUnits> out = new ArrayList<>();
		for (Src s : srcs.values())
		{
			if (s.inflow || !s.usable || s.engineMade())
			{
				continue;
			}
			for (long[] r : uncoveredRanges(s))
			{
				out.add(new OpenUnits(s.ref, s.account, s.item, r[0], r[1], null, s.orderTime, s.orderTime, s.qty, s.total));
			}
		}
		return out;
	}

	/** Engine-made movements currently in force (craft lots, transfer legs). */
	public List<MovementRecord> engineMovements()
	{
		List<MovementRecord> out = new ArrayList<>();
		for (Src s : srcs.values())
		{
			if (s.engineMade() && s.producer.active)
			{
				out.add(s.movement);
			}
		}
		return out;
	}

	/** Rematch suggestions for late data beyond the auto window (docs/v2/records.md §7). */
	public List<SuggestionRecord> suggestions()
	{
		List<SuggestionRecord> out = new ArrayList<>();
		for (Book b : books.values())
		{
			if (b.lateFrom == null || b.lateAnchors.isEmpty())
			{
				continue;
			}
			String acct = groupOfScope(b.scope) == null ? b.scope : null;
			List<String> anchors = new ArrayList<>(b.lateAnchors);
			DecisionRecord guess = DecisionRecord.builder().type(DecisionType.ANSWER).op(DecisionOp.REMATCH)
				.account(acct).itemId(b.item).since(b.lateFrom.time).pinned(true)
				.key(SuggestionRecord.key("rematch", b.item, anchors)).build();
			out.add(SuggestionRecord.builder().key(SuggestionRecord.key("rematch", b.item, anchors)).detector("rematch")
				.itemId(b.item).account(acct).anchors(anchors).confidence(com.flippingutilities.v2.model.Confidence.SURE)
				.origin(Origin.LIVE).createdAt(now).guess(guess).build());
		}
		return out;
	}

	/** One run of open (or missing) units of a source. */
	public static final class OpenUnits
	{
		public final String ref;
		public final String account;
		public final int itemId;
		public final long from;
		public final long to;
		public final Pool pool;
		public final long availableAt;
		public final long orderTime;
		final long sourceQty;
		final Long sourceTotal;

		OpenUnits(String ref, String account, int itemId, long from, long to, Pool pool, long availableAt, long orderTime,
			long sourceQty, Long sourceTotal)
		{
			this.ref = ref;
			this.account = account;
			this.itemId = itemId;
			this.from = from;
			this.to = to;
			this.pool = pool;
			this.availableAt = availableAt;
			this.orderTime = orderTime;
			this.sourceQty = sourceQty;
			this.sourceTotal = sourceTotal;
		}

		OpenUnits extend(long to)
		{
			return new OpenUnits(ref, account, itemId, from, to, pool, availableAt, orderTime, sourceQty, sourceTotal);
		}

		public long qty()
		{
			return to - from;
		}

		/** Cost (lots) or proceeds before tax (missing buys) of these units; null when unknown. */
		public Long value()
		{
			return sourceTotal == null ? null : Shares.share(sourceTotal, from, to, sourceQty);
		}

		@Override
		public String toString()
		{
			return ref + "[" + from + "," + to + ")" + (pool == null ? "" : " " + pool.wire());
		}
	}

	// ================================================================== invariants

	/**
	 * Cross-record checks (docs/v2/records.md §14): units of every source tiled exactly; every active transaction owns
	 * exactly its legs; totals equal the legs' shares; single-record validity; causality of v2 flips; the lot index
	 * matches the free units. Returns the problems (empty = ok).
	 */
	public List<String> checkInvariants()
	{
		List<String> p = new ArrayList<>();
		if (decisionIndex != null)
		{
			DecisionIndex kept = decisionIndex;
			decisionIndex = null;
			DecisionIndex rebuilt = index();
			// compared as data first: describing a long history's index takes more memory than the check needs
			if (!sameIndex(kept, rebuilt))
			{
				String fresh = describe(rebuilt);
				String was = describe(kept);
				if (!fresh.equals(was))
				{
					p.add("decision index kept up to date differs from a rebuild: " + abbreviate(was) + " vs " + abbreviate(fresh));
				}
			}
			decisionIndex = kept;
		}
		Map<Tx, Long> owned = new IdentityHashMap<>();
		for (Src s : srcs.values())
		{
			long u = 0;
			for (Seg g : s.segs)
			{
				if (g.from != u || g.to <= g.from)
				{
					p.add(s.ref + ": segments don't tile at " + u + " (" + s.segs + ")");
					break;
				}
				u = g.to;
				if (g.owner != null)
				{
					if (!g.owner.active)
					{
						p.add(s.ref + ": units owned by void transaction " + g.owner.id);
					}
					owned.merge(g.owner, g.qty(), Long::sum);
				}
				if (g.reservedBy != null && !(g.owner == null && g.reservedBy.startsWith(CLAIM)))
				{
					p.add(s.ref + ": reservation left after a command");
				}
				boolean shouldIndex = g.free() && s.inflow && s.usable && g.pool != null;
				if (shouldIndex != g.indexed || (g.indexed && !s.book.open.get(g.pool).contains(g)))
				{
					p.add(s.ref + ": lot index out of sync at " + g);
				}
			}
			if (u != s.qty)
			{
				p.add(s.ref + ": segments cover " + u + " of " + s.qty);
			}
			if (!s.usable)
			{
				for (Seg g : s.segs)
				{
					if (g.owner != null && !g.owner.isLegacy())
					{
						p.add(s.ref + ": unusable source used by " + g.owner.id);
					}
				}
			}
		}
		int compactRows = 0;
		for (Book b : books.values())
		{
			if (b.stubs != null)
			{
				compactRows += b.stubs.rows();
				if (!b.srcs.isEmpty() || !b.txs.isEmpty() || b.hydrated)
				{
					p.add(b + ": compact stubs next to sources or transactions");
				}
				for (int i = 0; i < b.stubs.rows(); i++)
				{
					String ref = b.stubs.ref(i);
					if (srcs.containsKey(ref) || stubBook(ref) != b)
					{
						p.add(b + ": compact stub " + ref + " not found by its ref");
					}
				}
			}
			for (Map.Entry<Pool, TreeSet<Seg>> e : b.open.entrySet())
			{
				for (Seg g : e.getValue())
				{
					if (!g.indexed || g.pool != e.getKey() || !g.free() || srcs.get(g.src.ref) != g.src)
					{
						p.add(b + ": stale lot index entry " + g);
					}
				}
			}
		}
		if (compactRows != stubRows)
		{
			p.add("compact stub count " + stubRows + " != " + compactRows);
		}
		for (Tx t : active.values())
		{
			long legsQty = t.inQty() + t.outQty();
			if (!Objects.equals(owned.get(t), legsQty == 0 ? null : legsQty))
			{
				p.add(t.id + ": owns " + owned.get(t) + " units, legs say " + legsQty);
			}
			TransactionRecord r = t.toRecord();
			List<String> single = com.flippingutilities.v2.model.RecordValidator.problems(r);
			if (!single.isEmpty())
			{
				p.add(t.id + ": " + single + " " + RecordCodec.encode(r));
			}
			long tax = 0;
			Long proceeds = 0L;
			for (Tx.L l : t.out)
			{
				tax += l.src.taxShare(l.from, l.to);
				Long v = l.src.value(l.from, l.to);
				proceeds = proceeds == null || v == null ? null : proceeds + v;
			}
			if (t.isLegacy())
			{
				continue; // frozen v1 numbers: totals need not match the legs' shares
			}
			if (t.kind != TxKind.WRITEOFF && t.kind != TxKind.TRANSFER && tax != t.tax)
			{
				p.add(t.id + ": tax " + t.tax + " != legs " + tax);
			}
			if (t.kind != TxKind.WRITEOFF && t.kind != TxKind.TRANSFER && !Objects.equals(proceeds, t.proceeds))
			{
				p.add(t.id + ": proceeds " + t.proceeds + " != legs " + proceeds);
			}
			if (t.method == Method.V2 && (t.kind == TxKind.FLIP || t.kind == TxKind.RECIPE))
			{
				for (Tx.L o : t.out)
				{
					for (Tx.L i : t.in)
					{
						if (i.src.orderTime > o.src.orderTime)
						{
							p.add(t.id + ": input " + i.src.ref + " after output " + o.src.ref);
						}
					}
				}
			}
			if (t.kind == TxKind.REVERSE && !t.isOpen() && t.method == Method.V2)
			{
				for (Tx.L i : t.in)
				{
					if (i.src.key.compareTo(t.out.get(0).src.key) <= 0)
					{
						p.add(t.id + ": reverse re-buy before the sale");
					}
				}
			}
			for (Tx.L l : legs(t))
			{
				if (srcs.get(l.src.ref) != l.src)
				{
					p.add(t.id + ": leg on a missing source " + l.src.ref);
				}
			}
		}
		return p;
	}

	// ================================================================== hybrid: frozen v1 results

	/**
	 * Freeze cutover of an account ({@code acct.fz}, hybrid migration): its outflows ordered before it keep their v1
	 * result and are never matched by the engine (nor listed as missing buys); inflow units its legacy transactions don't
	 * use stay open and fund later sales.
	 */
	private Long freezeOf(String account)
	{
		AccountRecord a = account == null ? null : accounts.get(account);
		return a == null ? null : a.getFrozenBefore();
	}

	private boolean frozen(Src s)
	{
		if (s.inflow || s.engineMade())
		{
			return false;
		}
		Long fz = freezeOf(s.account);
		return fz != null && s.orderTime < fz;
	}

	/**
	 * An account record older ({@code mt}) than the one in force changes nothing: the site keeps the latest by
	 * {@code mt} whatever the order it got them in (review m9), and a PC with a skewed clock otherwise made the PCs and
	 * the site disagree on a rename or a cutover.
	 */
	static boolean stale(AccountRecord r, AccountRecord old)
	{
		return old != null && r.getModifiedAt() != null && old.getModifiedAt() != null
			&& r.getModifiedAt() < old.getModifiedAt();
	}

	/**
	 * An account record keeps the freeze cutover an earlier one set: a hybrid upgrade's cutover is never undone by a
	 * later record without one (sync v2: another PC's account record, written by the upgrade of an empty 1.x file there,
	 * or a rename). A later cutover replaces it.
	 */
	static AccountRecord withFreeze(AccountRecord r, AccountRecord old)
	{
		if (r.getFrozenBefore() != null || old == null || old.getFrozenBefore() == null)
		{
			return r;
		}
		return r.toBuilder().frozenBefore(old.getFrozenBefore()).build();
	}

	/** A changed cutover re-evaluates the account's outflows and recalculates its books from the earlier cutover. */
	private void refreeze(AccountRecord old, AccountRecord now)
	{
		Long a = old == null ? null : old.getFrozenBefore();
		Long b = now.getFrozenBefore();
		if (Objects.equals(a, b))
		{
			return;
		}
		OKey from = null;
		Set<Book> bs = new LinkedHashSet<>();
		for (Src s : srcs.values())
		{
			if (!s.inflow && now.getId().equals(s.account) && !s.engineMade())
			{
				boolean usable = (s.fill ? tradeUsable(s.id) : !(s.movement != null && s.movement.isDeleted())) && !frozen(s);
				if (usable != s.usable)
				{
					s.usable = usable;
					bs.add(s.book);
					from = from == null ? s.key : OKey.min(from, s.key);
				}
			}
		}
		if (!bs.isEmpty())
		{
			cmdWhy = "rematch";
			rematch(bs, from);
		}
	}

	/** Legacy transactions restored by the last command (journal input, not engine output). */
	private final List<Tx> lastLegacy = new ArrayList<>();

	List<Tx> lastLegacy()
	{
		return lastLegacy;
	}

	/**
	 * A frozen v1 result ({@code m: legacy}, written by the migration): its legs' units are used for good (a rematch
	 * never releases them) and its totals are v1's. Legs on sources not loaded here are ignored (another component owns
	 * them); a numbers-only record touches no lot. Refused when one of its units is already matched by the engine:
	 * legacy results are journaled before live matching starts.
	 */
	private void onLegacy(TransactionRecord x)
	{
		if (active.containsKey(x.getId()))
		{
			return;
		}
		List<Tx.L> in = new ArrayList<>();
		List<Tx.L> out = new ArrayList<>();
		for (int side = 0; side < 2; side++)
		{
			for (com.flippingutilities.v2.model.Leg leg : side == 0 ? x.getInputs() : x.getOutputs())
			{
				Src s = src(leg.getRef());
				if (s == null)
				{
					continue;
				}
				if (!s.book.hydrated)
				{
					throw new IllegalStateException("recalculation on a book seeded from derived state: legacy " + x.getId());
				}
				for (Seg g : s.segs)
				{
					if (g.owner != null && g.to > leg.getFrom() && g.from < leg.getTo())
					{
						throw new LedgerException("legacy transaction " + x.getId() + " uses units of " + s.ref
							+ " already matched by " + g.owner.id);
					}
					if (g.reservedBy != null && !g.reservedBy.equals(CLAIM + x.getId()) && g.to > leg.getFrom()
						&& g.from < leg.getTo())
					{
						throw new LedgerException("legacy transaction " + x.getId() + " uses units of " + s.ref
							+ " reserved by " + g.reservedBy);
					}
				}
				(side == 0 ? in : out).add(new Tx.L(s, leg.getFrom(), leg.getTo()));
			}
		}
		Tx t = new Tx();
		t.id = x.getId();
		t.kind = x.getType();
		t.state = x.getState() == null ? TxState.CLOSED : x.getState();
		t.method = Method.LEGACY;
		t.account = x.getAccount();
		t.group = x.getGroup();
		t.pool = x.getPool() == null ? Pool.FLIP : x.getPool();
		t.cost = x.getCost();
		t.proceeds = x.getProceeds();
		t.tax = x.getTax();
		t.otherCost = x.getOtherCost();
		t.retained = x.getRetained();
		t.profit = x.getProfit();
		t.openedAt = x.getOpenedAt();
		t.closedAt = x.getClosedAt();
		t.tree = x.getTree();
		t.provenance = x.getProvenance();
		t.createdAt = x.getCreatedAt();
		t.supersedes = x.getSupersedes();
		t.note = x.getNote();
		t.extra = x.getExtra();
		t.legacyRecord = x;
		t.eventKey = new OKey(x.getClosedAt(), OKey.OUTFLOW, Long.MIN_VALUE, x.getId(), 0);
		t.in.addAll(in);
		t.out.addAll(out);
		t.active = true;
		for (Tx.L l : in)
		{
			for (Seg g : cut(l.src, l.from, l.to))
			{
				unindex(g);
				g.owner = t;
				g.reservedBy = null;
			}
			l.src.book.txs.add(t);
		}
		for (Tx.L l : out)
		{
			for (Seg g : cut(l.src, l.from, l.to))
			{
				g.owner = t;
			}
			l.src.book.txs.add(t);
		}
		active.put(t.id, t);
		lastLegacy.add(t);
	}


	// ================================================================== hot state: stub books, restore, reconcile

	/** Owner of the units of a stub source that were used in months not loaded. Never released. */
	static final Tx EXTERNAL = external();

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
	 * Seeds open lots from derived state ({@code lots.json}) as stub sources: their open ranges are free in their pool,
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
		Map<Book, List<Stubs.Row>> compact = new LinkedHashMap<>();
		for (List<DerivedState.OpenLot> group : byRef.values())
		{
			DerivedState.OpenLot f = group.get(0);
			if (hasSrc(f.getRef()))
			{
				continue;
			}
			group.sort(Comparator.comparingLong(DerivedState.OpenLot::getFrom));
			String account = accountId(f.getAccount());
			Book b = bookRaw(scopeOf(account), f.getItemId());
			b.hydrated = false;
			Stubs.Row row = new Stubs.Row(f.getRef(), account, f.getSourceQty(), f.getSourceTotal(), f.getOrderTime(),
				f.getTieCreatedAt());
			for (DerivedState.OpenLot l : group)
			{
				row.run(l.getFrom(), l.getTo(), Pool.fromWire(l.getPool()), l.getAvailableAt());
			}
			if (b.srcs.isEmpty())
			{
				compact.computeIfAbsent(b, k -> new ArrayList<>()).add(row);
			}
			else
			{
				placeStub(stubLot(row, b.item), b);
			}
		}
		for (Map.Entry<Book, List<Stubs.Row>> e : compact.entrySet())
		{
			Book b = e.getKey();
			Stubs prev = b.stubs;
			b.stubs = Stubs.of(prev, e.getValue());
			stubRows += b.stubs.rows() - (prev == null ? 0 : prev.rows());
			indexLater(b);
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

	/** Compact stub rows (all books). */
	private int stubRows;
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
		for (Book b : books.values())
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
	private Book stubBook(String ref)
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
		if (x != null && x.stubs != null && books.get(x.key()) == x)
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

	/** Whether a source with this ref is loaded (as an object or a compact stub). Never hydrates. */
	private boolean hasSrc(String ref)
	{
		return srcs.containsKey(ref) || stubBook(ref) != null;
	}

	/** The source with this ref, turning its book's compact stubs into sources first if it's one of them. */
	private Src src(String ref)
	{
		Src s = srcs.get(ref);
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
		return srcs.get(ref);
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

	/** Rows still in compact form (tests). */
	int compactRows()
	{
		return stubRows;
	}

	/** Every compact stub as sources (commands that scan all sources, e.g. a group change; tests). */
	void hydrateAll()
	{
		if (stubRows == 0)
		{
			return;
		}
		for (Book b : new ArrayList<>(books.values()))
		{
			hydrate(b);
		}
	}

	private Src stubSrc(String ref, String account, int item, boolean inflow, long qty, Long total, long tax, long orderTime,
		long tieCreated)
	{
		boolean fill = Refs.isFill(ref);
		String id = Refs.id(ref);
		int seq = fill ? Refs.seq(ref) : 0;
		OKey key = new OKey(orderTime, inflow ? OKey.INFLOW : OKey.OUTFLOW, tieCreated, id, seq);
		return new Src(ref, id, fill, accountId(account), item, inflow, qty, total, tax, key, orderTime, 0, null,
			fill ? null : MovementKind.OTHER, null);
	}

	private String accountId(String account)
	{
		if (account == null)
		{
			return null;
		}
		String known = accountIds.putIfAbsent(account, account);
		return known != null ? known : account;
	}

	private void placeStub(Src s, Book b)
	{
		srcs.put(s.ref, s);
		b.hydrated = false;
		s.book = b;
		b.srcs.add(s);
		for (Seg g : s.segs)
		{
			index(g);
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
			placeStub(sale, book(scopeOf(sale.account), item));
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
		active.put(t.id, t);
		sale.book.txs.add(t);
	}

	/** Book watermarks restored from derived state (late-data detection without the old outflows loaded). */
	void seedBook(String scope, int item, OKey lastOutflow, OKey lateFrom, Collection<String> anchors)
	{
		Book b = bookRaw(scope, item);
		b.hydrated = false;
		b.floor = OKey.max(b.floor, lastOutflow);
		b.lastOutflow = OKey.max(b.lastOutflow, lastOutflow);
		if (lateFrom != null)
		{
			b.lateFrom = b.lateFrom == null ? lateFrom : OKey.min(b.lateFrom, lateFrom);
			b.lateAnchors.addAll(anchors);
		}
	}

	void seedMerchProgress(String policyId, long units)
	{
		merchProgress.put(policyId, units);
	}

	/** Loads a choice (or account/group/trade) without recalculating anything: its effects are already journaled. */
	void restoreChoice(LedgerRecord r)
	{
		if (r instanceof DecisionRecord)
		{
			store((DecisionRecord) r);
		}
		else if (r instanceof PolicyRecord)
		{
			PolicyRecord p = (PolicyRecord) r;
			policies.remove(p.getId());
			if (!p.isDeleted())
			{
				policies.put(p.getId(), p);
			}
		}
		else if (r instanceof AccountRecord)
		{
			AccountRecord old = accounts.get(((AccountRecord) r).getId());
			if (!stale((AccountRecord) r, old))
			{
				accounts.put(((AccountRecord) r).getId(), withFreeze((AccountRecord) r, old));
			}
		}
		else if (r instanceof GroupRecord)
		{
			GroupRecord g = (GroupRecord) r;
			if (g.isDeleted())
			{
				groups.remove(g.getId());
			}
			else
			{
				groups.put(g.getId(), g);
			}
			scopeOfAccount.clear();
			for (GroupRecord x : groups.values())
			{
				for (String m : x.getMembers())
				{
					scopeOfAccount.putIfAbsent(m, "g:" + x.getId());
				}
			}
		}
		else if (r instanceof TradeRecord)
		{
			trades.put(((TradeRecord) r).getId(), (TradeRecord) r);
		}
		else if (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE)
		{
			movements.put(((MovementRecord) r).getId(), (MovementRecord) r);
		}
	}

	/**
	 * Whether applying this fact here would need a recalculation (a late fact, a trade whose flags change, an edited
	 * movement): on a ledger with stub books such a command must run on a hydrated ledger instead.
	 */
	boolean needsRecalculation(String journalAccount, LedgerRecord r)
	{
		if (r instanceof TransactionRecord)
		{
			// legacy results only; on a stub book onLegacy refuses and the engine takes the component path
			return false;
		}
		if (r instanceof FillRecord)
		{
			FillRecord f = withAccount((FillRecord) r, journalAccount);
			if (hasSrc(f.ref()))
			{
				return false;
			}
			TradeRecord t = trades.get(f.getTradeId());
			if (t != null && (t.isExcluded() || t.isDeleted()))
			{
				return false;
			}
			long created = t != null ? t.getCreatedAt() : f.getAtMin();
			OKey key = new OKey(f.orderTime(), f.isBuy() ? OKey.INFLOW : OKey.OUTFLOW, created, f.getTradeId(), f.getSeq());
			Book b = books.get(Book.key(scopeOf(f.getAccount()), f.getItemId()));
			return b != null && key.compareTo(b.lastOutflow) <= 0;
		}
		if (r instanceof TradeRecord)
		{
			TradeRecord t = (TradeRecord) r;
			TradeRecord old = trades.get(t.getId());
			if (old == null)
			{
				return t.isExcluded() || t.isDeleted() || t.getPool() != null;
			}
			return old.isExcluded() != t.isExcluded() || old.isDeleted() != t.isDeleted() || old.getPool() != t.getPool();
		}
		if (r instanceof MovementRecord)
		{
			MovementRecord m = withAccount((MovementRecord) r, journalAccount);
			if (m.getOrigin() == Origin.ENGINE)
			{
				return false;
			}
			if (movements.containsKey(m.getId()) || m.isDeleted())
			{
				return true;
			}
			OKey key = new OKey(m.getAt(), m.isInflow() ? OKey.INFLOW : OKey.OUTFLOW, m.getAt(), m.getId(), 0);
			Book b = books.get(Book.key(scopeOf(m.getAccount()), m.getItemId()));
			return b != null && key.compareTo(b.lastOutflow) <= 0;
		}
		return true;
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
		List<Tx> mine = new ArrayList<>(active.values());
		active.clear();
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
			active.put(t.id, t);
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

	// ------------------------------------------------------------------ derived state out

	/** Open lots of the given books (all when null), for {@code lots.json}: by account, item, source and unit. */
	List<DerivedState.OpenLot> exportLots(Set<String> bookKeys)
	{
		List<DerivedState.OpenLot> out = new ArrayList<>();
		if (stubRows > 0)
		{
			for (Book b : books.values())
			{
				Stubs st = b.stubs;
				if (st == null || (bookKeys != null && !bookKeys.contains(b.key())))
				{
					continue;
				}
				for (int i = 0; i < st.rows(); i++)
				{
					for (int k = st.runStart[i]; k < st.runStart[i + 1]; k++)
					{
						Pool pool = st.pool(k);
						if (pool == null)
						{
							continue;
						}
						out.add(DerivedState.OpenLot.builder().account(st.accounts[i]).itemId(b.item).ref(st.ref(i)).from(st.from[k])
							.to(st.to[k]).pool(pool.wire()).availableAt(st.avail[k]).orderTime(st.orderTime[i]).sourceQty(st.qty[i])
							.sourceTotal(st.total(i)).tieCreatedAt(st.tieCreated[i]).producer(null).build());
					}
				}
			}
		}
		for (Src s : srcs.values())
		{
			if (!s.inflow || !s.usable || (bookKeys != null && !bookKeys.contains(s.book.key())))
			{
				continue;
			}
			for (Seg g : s.segs)
			{
				if (g.owner != null || g.pool == null)
				{
					continue;
				}
				out.add(DerivedState.OpenLot.builder().account(s.account).itemId(s.item).ref(s.ref).from(g.from).to(g.to)
					.pool(g.pool.wire()).availableAt(g.avail).orderTime(s.orderTime).sourceQty(s.qty).sourceTotal(s.total)
					.tieCreatedAt(s.key.created).producer(s.producer == null ? null : s.producer.id).build());
			}
		}
		// whatever is compact or not, the same lots in the same order (derived state is compared across clients)
		out.sort(EXPORT_ORDER);
		return out;
	}

	private static final Comparator<DerivedState.OpenLot> EXPORT_ORDER = Comparator
		.comparing(DerivedState.OpenLot::getAccount, Comparator.nullsFirst(Comparator.naturalOrder()))
		.thenComparingInt(DerivedState.OpenLot::getItemId).thenComparingLong(DerivedState.OpenLot::getOrderTime)
		.thenComparing(DerivedState.OpenLot::getRef).thenComparingLong(DerivedState.OpenLot::getFrom);

	/** Open shorts (awaiting re-buy) of the given books (all when null) with their sale's facts. */
	List<ShortState> exportShorts(Set<String> bookKeys)
	{
		List<ShortState> out = new ArrayList<>();
		for (Tx t : active.values())
		{
			if (t.isOpen())
			{
				Src s = t.out.get(0).src;
				if (bookKeys == null || bookKeys.contains(s.book.key()))
				{
					out.add(new ShortState(t.toRecord(), s.ref, s.account, s.item, s.qty, s.total, s.tax, s.orderTime, s.key.created));
				}
			}
		}
		return out;
	}

	/** An open short and the facts of its sale (enough to restore it without the sale's month). */
	static final class ShortState
	{
		final TransactionRecord tx;
		final String saleRef;
		final String account;
		final int item;
		final long qty;
		final Long total;
		final long tax;
		final long orderTime;
		final long tieCreated;

		ShortState(TransactionRecord tx, String saleRef, String account, int item, long qty, Long total, long tax,
			long orderTime, long tieCreated)
		{
			this.tx = tx;
			this.saleRef = saleRef;
			this.account = account;
			this.item = item;
			this.qty = qty;
			this.total = total;
			this.tax = tax;
			this.orderTime = orderTime;
			this.tieCreated = tieCreated;
		}
	}

	/** Book watermarks of the given books (all when null). */
	List<Book> exportBooks(Set<String> bookKeys)
	{
		List<Book> out = new ArrayList<>();
		for (Book b : books.values())
		{
			if ((bookKeys == null || bookKeys.contains(b.key())) && (b.lastOutflow != OKey.MIN || b.lateFrom != null))
			{
				out.add(b);
			}
		}
		return out;
	}

	Map<String, Long> merchProgress()
	{
		return merchProgress;
	}

	/** Drops every source, transaction and watermark of the given books (before re-seeding them). */
	void dropBooks(Set<String> bookKeys)
	{
		for (String k : bookKeys)
		{
			Book b = books.remove(k);
			if (b == null)
			{
				continue;
			}
			if (b.stubs != null)
			{
				// its index entries are skipped from now on (book.stubs is no longer the indexed instance)
				stubRows -= b.stubs.rows();
				b.stubs = null;
			}
			for (Tx t : new ArrayList<>(b.txs))
			{
				if (t.id != null)
				{
					active.remove(t.id);
				}
				t.active = false;
				for (Tx.L l : legs(t))
				{
					l.src.book.txs.remove(t);
				}
			}
			for (Src s : b.srcs)
			{
				srcs.remove(s.ref);
				for (Seg g : s.segs)
				{
					g.indexed = false;
				}
			}
		}
	}

	// ------------------------------------------------------------------ per-command results for the engine

	private final List<Tx> lastAdded = new ArrayList<>();
	private final List<Tx> lastRemoved = new ArrayList<>();
	private final List<Src> lastNewOutflows = new ArrayList<>();

	/** Transactions the last command wrote (new ids only). */
	List<Tx> lastAdded()
	{
		return lastAdded;
	}

	/** Transactions the last command voided. */
	List<Tx> lastRemoved()
	{
		return lastRemoved;
	}

	/** Outflow sources the last command registered. */
	List<Src> lastNewOutflows()
	{
		return lastNewOutflows;
	}

	// ================================================================== accessors for the engine

	Map<String, Book> books()
	{
		return books;
	}

	Src source(String ref)
	{
		return src(ref);
	}

	/** Sources as objects: compact stubs (open lots, never outflows) are not among them. */
	Collection<Src> sources()
	{
		return srcs.values();
	}

	Tx activeTx(String id)
	{
		return active.get(id);
	}

	Collection<Tx> activeTxs()
	{
		return active.values();
	}

	Collection<DecisionRecord> decisions()
	{
		return decisions.values();
	}

	Collection<PolicyRecord> policies()
	{
		return policies.values();
	}

	String scopeFor(String account)
	{
		return scopeOf(account);
	}

	Map<String, TradeRecord> trades()
	{
		return trades;
	}

	Map<String, GroupRecord> groups()
	{
		return groups;
	}

	Map<String, AccountRecord> accounts()
	{
		return accounts;
	}

}
