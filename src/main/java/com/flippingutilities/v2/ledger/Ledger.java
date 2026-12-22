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
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Rule;
import com.flippingutilities.v2.model.Shares;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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

	/** Shared by the parts below; owned by the ledger thread. */
	final LedgerState state;

	private final LotIndex lots;
	final DecisionIndex decisionIndex;
	private final Policies policies;
	final Sources sources;
	private final Reconciler reconciler;
	private final Transactions txs;
	private final LegacyFreeze legacy;
	private final Matcher matcher;
	private final RecipeMatcher recipes;
	private final Rematcher rematcher;
	public final Stats stats;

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
		state = new LedgerState(autoRematchWindowMs, ids, prices);
		stats = state.stats;
		lots = new LotIndex(state);
		decisionIndex = new DecisionIndex(state);
		policies = new Policies(state, decisionIndex);
		sources = new Sources(state, lots);
		reconciler = new Reconciler(state);
		txs = new Transactions(state, lots, sources);
		legacy = new LegacyFreeze(state, lots, sources);
		matcher = new Matcher(state, lots, sources, decisionIndex, policies, txs);
		recipes = matcher.recipes;
		rematcher = new Rematcher(state, lots, sources, decisionIndex, policies, txs, matcher, recipes, legacy);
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
		state.begin(arrivedAt);
		try
		{
			dispatch(journalAccount, r, arrivedAt);
		}
		catch (LedgerException e)
		{
			if (!state.cmdCreated.isEmpty() || !state.cmdDeactivated.isEmpty())
			{
				// never let a caller skip a refused line and go on with a half-applied ledger (review P2)
				throw new IllegalStateException("ledger left half-applied by a refused line: " + e.getMessage(), e);
			}
			throw e;
		}
		return txs.commit();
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
			DecisionRecord prev = state.decisions.get(d.getId());
			if (Reconciler.same(prev, d))
			{
				continue; // unchanged: nothing to do, as apply
			}
			Mode m = mode(d, prev);
			if (b.run != null && (m == Mode.ALONE || (m == Mode.EVENT && !b.run.fits(d, prev))))
			{
				b.flush();
				prev = state.decisions.get(d.getId());
				if (Reconciler.same(prev, d))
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
		state.lastAdded.clear();
		state.lastAdded.addAll(b.added);
		state.lastRemoved.clear();
		state.lastRemoved.addAll(b.removed);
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
		if (!DecisionIndex.isEventOp(d.getOp()))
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
		for (DecisionRecord x : decisionIndex.targeting(d.getRef()))
		{
			if (!x.getId().equals(d.getId()) && x.getFrom() < d.getTo() && d.getFrom() < x.getTo())
			{
				return true;
			}
		}
		List<DecisionRecord> refs = decisionIndex.entries().byRef.get(d.getRef());
		return refs != null && !refs.isEmpty();
	}

	/** Craft lots and transfer legs come and go with recalculations: a decision naming one is checked after them. */
	private boolean namesEngineLot(DecisionRecord d)
	{
		Src s = d.getRef() == null ? null : state.srcs.get(d.getRef());
		if (s != null && s.engineMade())
		{
			return true;
		}
		for (String r : d.getRefs())
		{
			Src x = state.srcs.get(r);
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
			if (prev != null && decisionIndex.effective(prev))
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
			added.addAll(state.lastAdded);
			removed.addAll(state.lastRemoved);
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
			state.begin(at);
			state.cmdWhy = allReverts ? "revert" : "decision";
			state.cmdBy = x.changes.get(x.changes.size() - 1).d.getId();
			LedgerUndo before = new LedgerUndo(state);
			state.undo = before;
			boolean ok;
			try
			{
				rematcher.rematch(bs, from);
				ok = onlyOwnEffects(x) && samePoolEvents(x, before);
			}
			catch (LedgerException e)
			{
				ok = false;
			}
			finally
			{
				state.undo = null;
			}
			if (ok)
			{
				stats.sharedRecalculations++;
				take(txs.commit());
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
			decisionIndex.decisionChanged(prev == null ? state.decisions.remove(d.getId()) : state.decisions.put(d.getId(), prev), prev);
		}
	}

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
		Src next = b.srcs.ceiling(Matcher.probe(from));
		if (next != null && next.key.compareTo(to) < 0)
		{
			return false;
		}
		if (b.anyTxIn(from, to))
		{
			return false;
		}
		for (Book.PoolEvent e : b.poolEvents)
		{
			if (e.at.compareTo(from) >= 0 && e.at.compareTo(to) < 0)
			{
				return false;
			}
		}
		for (DecisionRecord d : decisionIndex.entries().eventKeys.subMap(from, true, to, false).values())
		{
			Src s = state.srcs.get(d.getRef());
			if (s != null && (s.book == b || rematcher.decisionBooks(d).contains(b)))
			{
				return false;
			}
		}
		return true;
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
		for (Tx t : state.cmdDeactivated)
		{
			if (t.id != null && !t.active)
			{
				gone.computeIfAbsent(Reconciler.signature(t), k -> new ArrayList<>()).add(t);
			}
		}
		for (Tx t : state.cmdCreated)
		{
			if (!t.active || t.id != null)
			{
				continue;
			}
			List<Tx> same = gone.isEmpty() ? null : gone.get(Reconciler.signature(t));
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
	private boolean samePoolEvents(Run x, LedgerUndo before)
	{
		Set<String> own = new HashSet<>();
		for (DecisionRecord[] l : x.lines)
		{
			own.add(l[1].getId());
		}
		for (Map.Entry<Book, LedgerUndo.BookState> e : before.bookState.entrySet())
		{
			List<Book.PoolEvent> was = e.getValue().poolEvents;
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
			if (LegacyFreeze.stale((AccountRecord) r, state.accounts.get(((AccountRecord) r).getId())))
			{
				return;
			}
			AccountRecord merged = LegacyFreeze.withFreeze((AccountRecord) r, state.accounts.get(((AccountRecord) r).getId()));
			AccountRecord old = state.accounts.put(merged.getId(), merged);
			rematcher.regroup();
			refreeze(old, merged);
		}
		else if (r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() == Method.LEGACY)
		{
			legacy.onLegacy(withAccount((TransactionRecord) r, journalAccount));
		}
		else if (r instanceof GroupRecord)
		{
			GroupRecord g = (GroupRecord) r;
			if (g.isDeleted())
			{
				state.groups.remove(g.getId());
			}
			else
			{
				state.groups.put(g.getId(), g);
			}
			rematcher.regroup();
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
		TradeRecord old = state.trades.put(t.getId(), t);
		if (old == null)
		{
			// usually the trade line comes first; if its fills came first, apply its flags now
			List<Src> fills = sources.fillsOf(t.getId());
			if (!fills.isEmpty() && (fills.get(0).usable != policies.tradeUsable(t.getId()) || t.getPool() != null))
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
		List<Src> fills = sources.fillsOf(tradeId);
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
		state.cmdWhy = why;
		state.cmdBy = by;
		for (Src s : fills)
		{
			s.usable = policies.tradeUsable(tradeId) && !state.frozen(s);
		}
		rematcher.rematch(bs, from);
	}

	private void onFill(FillRecord f, long arrivedAt)
	{
		String ref = f.ref();
		if (sources.hasSrc(ref))
		{
			return; // immutable: a duplicate line changes nothing
		}
		stats.facts++;
		TradeRecord t = state.trades.get(f.getTradeId());
		long created = t != null ? t.getCreatedAt() : f.getAtMin();
		boolean inflow = f.isBuy();
		OKey key = new OKey(f.orderTime(), inflow ? OKey.INFLOW : OKey.OUTFLOW, created, f.getTradeId(), f.getSeq());
		Src s = new Src(ref, f.getTradeId(), true, state.accountId(f.getAccount()), f.getItemId(), inflow, f.getQty(), f.getSpent(),
			f.tax(), key, f.getAtMax(), arrivedAt, f.getQuality(), null, null);
		s.usable = policies.tradeUsable(f.getTradeId()) && !state.frozen(s);
		addFact(s);
	}

	private void onMovement(MovementRecord m, long arrivedAt)
	{
		if (m.getOrigin() == Origin.ENGINE)
		{
			return; // derived: the engine re-creates it from its producer
		}
		MovementRecord old = state.movements.get(m.getId());
		if (old != null && Reconciler.sameEncoding(old, m))
		{
			return;
		}
		state.movements.put(m.getId(), m);
		if (old != null)
		{
			// an edit or delete: replace the source and recalculate from the earlier of both times
			Src prev = sources.src(m.ref());
			Set<Book> bs = new LinkedHashSet<>();
			OKey from = OKey.MIN;
			if (prev != null)
			{
				bs.add(prev.book);
				from = prev.key;
				prev.usable = false;
				lots.removeSrc(prev);
			}
			Src next = m.isDeleted() ? null : sources.movementSrc(m, arrivedAt);
			if (next != null)
			{
				registerSrc(next);
				bs.add(next.book);
				from = prev == null ? next.key : OKey.min(from, next.key);
			}
			state.cmdWhy = "delete";
			if (!bs.isEmpty())
			{
				rematcher.rematch(bs, from);
			}
			return;
		}
		if (m.isDeleted())
		{
			return;
		}
		stats.facts++;
		addFact(sources.movementSrc(m, arrivedAt));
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
		if (lateness <= state.autoRematchWindowMs)
		{
			stats.lateAuto++;
			state.cmdWhy = "late";
			rematcher.rematch(Collections.singleton(b), s.key);
			return;
		}
		stats.lateLocked++;
		b.lateFrom = b.lateFrom == null ? s.key : OKey.min(b.lateFrom, s.key);
		b.lateAnchors.add(s.id);
		if (s.inflow)
		{
			matcher.onInflow(s);
			matcher.fillGaps(b, s.key);
		}
		else
		{
			matcher.onOutflow(s);
		}
	}

	private void process(Src s)
	{
		if (s.inflow)
		{
			matcher.onInflow(s);
		}
		else
		{
			matcher.onOutflow(s);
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
			state.lastNewOutflows.add(s);
		}
		state.srcs.put(s.ref, s);
		Book b = sources.book(state.scopeOf(s.account), s.item);
		s.book = b;
		b.srcs.add(s);
		if (s.inflow)
		{
			s.basePool = policies.resolvePool(s);
		}
		Seg seg = new Seg(s, 0, s.qty, s.inflow ? s.basePool : null, s.orderTime);
		s.segs.add(seg);
		lots.index(seg);
		legacy.applyClaims(s);
	}

	// ------------------------------------------------------------------ lot index

	// ------------------------------------------------------------------ events

	// ------------------------------------------------------------------ outflow decisions

	// ------------------------------------------------------------------ recipes

	// ------------------------------------------------------------------ decision events (at the decision time)

	// ------------------------------------------------------------------ late lots: fund missing buys after them

	// ------------------------------------------------------------------ transactions

	// ================================================================== recalculation

	// ------------------------------------------------------------------ regroup

	// ------------------------------------------------------------------ choices

	private void onPolicy(PolicyRecord p)
	{
		PolicyRecord old = state.policies.remove(p.getId());
		if (!p.isDeleted())
		{
			state.policies.put(p.getId(), p);
		}
		state.cmdWhy = "decision";
		state.cmdBy = p.getId();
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
			rematcher.rematch(bs, from);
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
		String scope = account == null ? null : state.scopeOf(account);
		for (Book b : state.books.values())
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
		state.strictRecipe = d.isActive() && !c.revert && d.getOp() == DecisionOp.RECIPE ? d.getId() : null;
		try
		{
			rematcher.rematch(c.bs, c.from);
		}
		catch (LedgerException e)
		{
			state.strictRecipe = null;
			restore(c.prev, d, c.bs, c.from);
			throw e;
		}
		finally
		{
			state.strictRecipe = null;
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

	/**
	 * Everything {@link #onDecision} does before its recalculation: validates, stores and returns what to recalculate,
	 * or null when nothing is (an unchanged line, a dismissal, a choice without books). Throws {@link LedgerException}
	 * before anything changed.
	 */
	private Change prepare(DecisionRecord d)
	{
		DecisionRecord prev = state.decisions.get(d.getId());
		if (Reconciler.same(prev, d))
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
		state.cmdWhy = revert ? "revert" : d.getOp() == DecisionOp.REMATCH ? "rematch" : "decision";
		state.cmdBy = d.getId();
		Set<Book> bs = new LinkedHashSet<>();
		OKey[] from = {null};
		if (prev != null && decisionIndex.effective(prev))
		{
			scope(prev, bs, from);
		}
		store(d);
		if (d.getOp() == DecisionOp.REMATCH && d.isActive())
		{
			// unpinned decisions in its scope are dropped and their suggestions re-evaluated
			List<Integer> items = d.getItemId() == null ? null : Collections.singletonList(d.getItemId());
			Set<String> mine = new HashSet<>();
			for (DecisionRecord x : state.decisions.values())
			{
				if (x != d && !x.isPinned() && x.isActive() && x.getRef() != null && x.getOp() != DecisionOp.REMATCH)
				{
					Src s = sources.src(x.getRef());
					if (s != null && (d.getAccount() == null || s.book.scope.equals(state.scopeOf(d.getAccount())))
						&& (items == null || items.contains(s.item)) && (d.getSince() == null || s.orderTime >= d.getSince()))
					{
						mine.add(x.getId());
					}
				}
			}
			state.droppedBy.put(d.getId(), mine);
			recomputeDropped();
		}
		else if (d.getOp() == DecisionOp.REMATCH && state.droppedBy.remove(d.getId()) != null)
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
			for (Src s : sources.fillsOf(d.getTradeId()))
			{
				s.usable = policies.tradeUsable(d.getTradeId()) && !state.frozen(s);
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
		rematcher.clearReservations();
		state.replaying = false;
		state.lateLots.clear();
		decisionIndex.decisionChanged(prev == null ? state.decisions.remove(d.getId()) : state.decisions.put(d.getId(), prev), prev);
		rematcher.rematch(bs, from);
		List<LedgerRecord> diverged = txs.commit();
		if (!diverged.isEmpty())
		{
			// the books were not a time-ordered replay before (stub or late-locked data): what the restore re-derived
			// is kept, the caller's journal doesn't list it
			stats.restoreDivergences += diverged.size();
		}
	}

	private void recomputeDropped()
	{
		state.dropped.clear();
		for (Set<String> ids : state.droppedBy.values())
		{
			state.dropped.addAll(ids);
		}
		decisionIndex.decisionsChanged();
	}

	private void store(DecisionRecord d)
	{
		state.decisionOrder.putIfAbsent(d.getId(), state.decisionOrder.size());
		decisionIndex.decisionChanged(state.decisions.put(d.getId(), d), d);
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
				for (Src s : sources.fillsOf(d.getTradeId()))
				{
					bs.add(s.book);
					lower(from, s.key);
				}
				return;
			}
			default:
				break;
		}
		Src s = d.getRef() == null ? null : sources.src(d.getRef());
		if (s == null)
		{
			return;
		}
		bs.addAll(rematcher.decisionBooks(d));
		lower(from, DecisionIndex.isEventOp(d.getOp()) ? DecisionIndex.decisionKey(d) : s.key);
		if (!DecisionIndex.isEventOp(d.getOp()))
		{
			for (String r : d.getRefs())
			{
				Src x = sources.src(r);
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
			if (!state.trades.containsKey(d.getTradeId()) && sources.fillsOf(d.getTradeId()).isEmpty())
			{
				throw new LedgerException("unknown trade " + d.getTradeId());
			}
			return;
		}
		Src s = sources.src(d.getRef());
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
					Src x = sources.src(r);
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
						for (Seg g : sources.src(r).segs)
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

	// ================================================================== commit

	// ================================================================== queries

	/** Active transactions as records, in no particular order. */
	public List<TransactionRecord> transactions()
	{
		List<TransactionRecord> out = new ArrayList<>(state.active.size());
		for (Tx t : state.active.values())
		{
			out.add(t.toRecord());
		}
		return out;
	}

	public int transactionCount()
	{
		return state.active.size();
	}

	/** Σ known profit of the active transactions. */
	public long profit()
	{
		long sum = 0;
		for (Tx t : state.active.values())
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
		if (sources.stubRows > 0)
		{
			for (Book b : state.books.values())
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
		for (Src s : state.srcs.values())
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
		if (sources.stubRows > 0)
		{
			for (Book b : state.books.values())
			{
				if (b.stubs == null || (items != null && !items.contains(b.item)))
				{
					continue;
				}
				if (state.groupOfScope(b.scope) == null)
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
		/**
		 * Entries made by {@link #get}, kept softly: the sidebar reads every position's lots after each publish, and
		 * each entry costs an object and its ref string (a UUID formatted). Softly, so the memory a compact book saves
		 * comes back under pressure. Racy on purpose: {@link OpenUnits} is immutable (final fields), so a reader sees a
		 * whole entry or null and makes it again.
		 */
		private volatile java.lang.ref.SoftReference<OpenUnits[]> made;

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
			java.lang.ref.SoftReference<OpenUnits[]> r = made;
			OpenUnits[] c = r == null ? null : r.get();
			if (c == null)
			{
				c = new OpenUnits[size];
				made = new java.lang.ref.SoftReference<>(c);
			}
			OpenUnits u = c[index];
			if (u == null)
			{
				u = make(index);
				c[index] = u;
			}
			return u;
		}

		/** Entry {@code index}, made now (not kept): the engine's one pass over every compact book when it publishes. */
		OpenUnits make(int index)
		{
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
		for (Src s : state.srcs.values())
		{
			if (s.inflow || !s.usable || s.engineMade())
			{
				continue;
			}
			for (long[] r : matcher.uncoveredRanges(s))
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
		for (Src s : state.srcs.values())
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
		for (Book b : state.books.values())
		{
			if (b.lateFrom == null || b.lateAnchors.isEmpty())
			{
				continue;
			}
			String acct = state.groupOfScope(b.scope) == null ? b.scope : null;
			List<String> anchors = new ArrayList<>(b.lateAnchors);
			DecisionRecord guess = DecisionRecord.builder().type(DecisionType.ANSWER).op(DecisionOp.REMATCH)
				.account(acct).itemId(b.item).since(b.lateFrom.time).pinned(true)
				.key(SuggestionRecord.key("rematch", b.item, anchors)).build();
			out.add(SuggestionRecord.builder().key(SuggestionRecord.key("rematch", b.item, anchors)).detector("rematch")
				.itemId(b.item).account(acct).anchors(anchors).confidence(com.flippingutilities.v2.model.Confidence.SURE)
				.origin(Origin.LIVE).createdAt(state.now).guess(guess).build());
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
		return LedgerInvariants.check(this);
	}

	// ================================================================== hybrid: frozen v1 results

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
		for (Src s : state.srcs.values())
		{
			if (!s.inflow && now.getId().equals(s.account) && !s.engineMade())
			{
				boolean usable = (s.fill ? policies.tradeUsable(s.id) : !(s.movement != null && s.movement.isDeleted())) && !state.frozen(s);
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
			state.cmdWhy = "rematch";
			rematcher.rematch(bs, from);
		}
	}

	List<Tx> lastLegacy()
	{
		return state.lastLegacy;
	}


	// ================================================================== hot state: stub books, restore, reconcile

	/** Seeds open lots from derived state as stub sources ({@link Sources#seedLots}). */
	void seedLots(Collection<DerivedState.OpenLot> lots)
	{
		sources.seedLots(lots);
	}

	/** Restores an open short of a stub book ({@link Sources#seedShort}). */
	void seedShort(TransactionRecord x, String saleRef, String account, int item, long qty, Long total, long tax,
		long orderTime, long tieCreated)
	{
		sources.seedShort(x, saleRef, account, item, qty, total, tax, orderTime, tieCreated);
	}

	/** Restores a book's watermarks from derived state ({@link Sources#seedBook}). */
	void seedBook(String scope, int item, OKey lastOutflow, OKey lateFrom, Collection<String> anchors)
	{
		sources.seedBook(scope, item, lastOutflow, lateFrom, anchors);
	}

	/** Rows still in compact form (tests). */
	int compactRows()
	{
		return sources.compactRows();
	}

	/** Every compact stub as sources (tests). */
	void hydrateAll()
	{
		sources.hydrateAll();
	}

	/** Claims the units of legacy results a component replay will apply ({@link LegacyFreeze#claimLegacy}). */
	void claimLegacy(Collection<TransactionRecord> legacy)
	{
		this.legacy.claimLegacy(legacy);
	}

	/** Drops claims of legacy results never applied ({@link LegacyFreeze#releaseClaims}). */
	void releaseClaims()
	{
		legacy.releaseClaims();
	}

	void seedMerchProgress(String policyId, long units)
	{
		state.merchProgress.put(policyId, units);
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
			state.policies.remove(p.getId());
			if (!p.isDeleted())
			{
				state.policies.put(p.getId(), p);
			}
		}
		else if (r instanceof AccountRecord)
		{
			AccountRecord old = state.accounts.get(((AccountRecord) r).getId());
			if (!LegacyFreeze.stale((AccountRecord) r, old))
			{
				state.accounts.put(((AccountRecord) r).getId(), LegacyFreeze.withFreeze((AccountRecord) r, old));
			}
		}
		else if (r instanceof GroupRecord)
		{
			GroupRecord g = (GroupRecord) r;
			if (g.isDeleted())
			{
				state.groups.remove(g.getId());
			}
			else
			{
				state.groups.put(g.getId(), g);
			}
			state.scopeOfAccount.clear();
			for (GroupRecord x : state.groups.values())
			{
				for (String m : x.getMembers())
				{
					state.scopeOfAccount.putIfAbsent(m, "g:" + x.getId());
				}
			}
		}
		else if (r instanceof TradeRecord)
		{
			state.trades.put(((TradeRecord) r).getId(), (TradeRecord) r);
		}
		else if (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE)
		{
			state.movements.put(((MovementRecord) r).getId(), (MovementRecord) r);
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
			if (sources.hasSrc(f.ref()))
			{
				return false;
			}
			TradeRecord t = state.trades.get(f.getTradeId());
			if (t != null && (t.isExcluded() || t.isDeleted()))
			{
				return false;
			}
			long created = t != null ? t.getCreatedAt() : f.getAtMin();
			OKey key = new OKey(f.orderTime(), f.isBuy() ? OKey.INFLOW : OKey.OUTFLOW, created, f.getTradeId(), f.getSeq());
			Book b = state.books.get(Book.key(state.scopeOf(f.getAccount()), f.getItemId()));
			return b != null && key.compareTo(b.lastOutflow) <= 0;
		}
		if (r instanceof TradeRecord)
		{
			TradeRecord t = (TradeRecord) r;
			TradeRecord old = state.trades.get(t.getId());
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
			if (state.movements.containsKey(m.getId()) || m.isDeleted())
			{
				return true;
			}
			OKey key = new OKey(m.getAt(), m.isInflow() ? OKey.INFLOW : OKey.OUTFLOW, m.getAt(), m.getId(), 0);
			Book b = state.books.get(Book.key(state.scopeOf(m.getAccount()), m.getItemId()));
			return b != null && key.compareTo(b.lastOutflow) <= 0;
		}
		return true;
	}

	/** Maps this ledger's transactions onto stored ones by content ({@link Reconciler#adoptStoredIds}). */
	Reconciler.Reconcile adoptStoredIds(Collection<TransactionRecord> stored)
	{
		return reconciler.adoptStoredIds(stored);
	}

	/** The content key of a transaction ({@link Reconciler#signature}). */
	static TransactionRecord signature(TransactionRecord x)
	{
		return Reconciler.signature(x);
	}

	// ------------------------------------------------------------------ derived state out

	/** Open lots of the given books (all when null), for {@code lots.json}: by account, item, source and unit. */
	List<DerivedState.OpenLot> exportLots(Set<String> bookKeys)
	{
		List<DerivedState.OpenLot> out = new ArrayList<>();
		if (sources.stubRows > 0)
		{
			for (Book b : state.books.values())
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
		for (Src s : state.srcs.values())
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
		for (Tx t : state.active.values())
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
		for (Book b : state.books.values())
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
		return state.merchProgress;
	}

	/** Drops every source, transaction and watermark of the given books (before re-seeding them). */
	void dropBooks(Set<String> bookKeys)
	{
		for (String k : bookKeys)
		{
			Book b = state.books.remove(k);
			if (b == null)
			{
				continue;
			}
			if (b.stubs != null)
			{
				// its index entries are skipped from now on (book.stubs is no longer the indexed instance)
				sources.stubRows -= b.stubs.rows();
				b.stubs = null;
			}
			for (Tx t : new ArrayList<>(b.txs))
			{
				if (t.id != null)
				{
					state.active.remove(t.id);
				}
				t.active = false;
				for (Tx.L l : Transactions.legs(t))
				{
					l.src.book.removeTx(t);
				}
			}
			for (Src s : b.srcs)
			{
				state.srcs.remove(s.ref);
				for (Seg g : s.segs)
				{
					g.indexed = false;
				}
			}
		}
	}

	// ------------------------------------------------------------------ per-command results for the engine
	/** Transactions the last command wrote (new ids only). */
	List<Tx> lastAdded()
	{
		return state.lastAdded;
	}

	/** Transactions the last command voided. */
	List<Tx> lastRemoved()
	{
		return state.lastRemoved;
	}

	/** Outflow sources the last command registered. */
	List<Src> lastNewOutflows()
	{
		return state.lastNewOutflows;
	}

	// ================================================================== accessors for the engine

	Map<String, Book> books()
	{
		return state.books;
	}

	Src source(String ref)
	{
		return sources.src(ref);
	}

	/** Sources as objects: compact stubs (open lots, never outflows) are not among them. */
	Collection<Src> sources()
	{
		return state.srcs.values();
	}

	Tx activeTx(String id)
	{
		return state.active.get(id);
	}

	Collection<Tx> activeTxs()
	{
		return state.active.values();
	}

	Collection<DecisionRecord> decisions()
	{
		return state.decisions.values();
	}

	Collection<PolicyRecord> policies()
	{
		return state.policies.values();
	}

	String scopeFor(String account)
	{
		return state.scopeOf(account);
	}

	Map<String, TradeRecord> trades()
	{
		return state.trades;
	}

	Map<String, GroupRecord> groups()
	{
		return state.groups;
	}

	Map<String, AccountRecord> accounts()
	{
		return state.accounts;
	}

}
