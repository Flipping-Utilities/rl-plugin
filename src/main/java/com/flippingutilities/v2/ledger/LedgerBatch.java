package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@link Ledger#applyAll}: a batch of lines applied with the result of one {@link Ledger#apply} each, but with one
 * recalculation per run of decisions whose recalculations can be shared.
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
 *   <li><b>Recipe</b>: the recipes of one sale recorded in parts (an answer makes one decision for each part). The parts
 *   share batches, and until a later part's own decision is there it follows the earlier ones
 *   ({@link DecisionIndex#followed}): one by one, each line would make the later parts again.</li>
 *   <li><b>Neutral</b>: dismissals and lines in force neither before nor after; stored, they join any run.</li>
 *   <li>Everything else (facts, recipes, swaps, produced, trade pool / delete / include, rematch decisions, edits of a
 *   decision in force, lines naming engine-made lots or units another decision targets, a line the run's state
 *   refuses) is applied alone, after the run so far.</li>
 * </ul>
 */
final class LedgerBatch
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final Ledger ledger;
	private final LedgerState state;
	private final DecisionIndex decisionIndex;
	private final Transactions txs;
	private final Rematcher rematcher;
	private final Choices choices;

	LedgerBatch(Ledger ledger, LedgerState state, DecisionIndex decisionIndex, Transactions txs, Rematcher rematcher,
		Choices choices)
	{
		this.ledger = ledger;
		this.state = state;
		this.decisionIndex = decisionIndex;
		this.txs = txs;
		this.rematcher = rematcher;
		this.choices = choices;
	}

	/** How a decision of a batch is applied. */
	private enum Mode
	{
		/** On its own, after the run so far is recalculated. */
		ALONE,
		/** Stored only (a dismissal, an answer marker): joins any run. */
		NEUTRAL,
		/** A new write-off, transfer or move, or the undo of one: one recalculation for the run, verified. */
		EVENT,
		/** A recipe of a part of a sale: one recalculation for the parts of the same order. */
		RECIPE
	}

	/** {@link Ledger#applyAll}. */
	List<LedgerRecord> applyAll(String journalAccount, List<? extends LedgerRecord> rs, long arrivedAt,
		java.util.function.BiConsumer<LedgerRecord, LedgerException> refused)
	{
		state.now = arrivedAt; // the arrival of every choice stored here, also before its recalculation begins
		Batch b = new Batch(journalAccount, arrivedAt, refused);
		for (LedgerRecord r : rs)
		{
			if (!(r instanceof DecisionRecord))
			{
				b.flush();
				b.alone(r);
				continue;
			}
			DecisionRecord d = Ledger.withAccount((DecisionRecord) r, journalAccount);
			DecisionRecord prev = state.decisions.get(d.getId());
			if (Reconciler.same(prev, d))
			{
				continue; // unchanged: nothing to do, as apply
			}
			Mode m = mode(d, prev);
			if (b.run != null && (m == Mode.ALONE || !b.run.takes(m, d) || (m == Mode.EVENT && !b.run.fits(d, prev))))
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
			Choices.Change c;
			long prevArrived = state.arrivalOf(d.getId());
			try
			{
				c = choices.prepare(d);
			}
			catch (LedgerException e)
			{
				// checked against the state before the run: only the state after it is authoritative
				b.flush();
				b.alone(d);
				continue;
			}
			b.add(m, prev, prevArrived, d, c);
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
			return d.getRef() != null && Refs.isFill(d.getRef()) && RecipeBatch.of(d) != null
				&& (prev == null || prev.getRef().equals(d.getRef())) ? Mode.RECIPE : Mode.ALONE;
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
		/** The arrival each previous version's line carries. */
		final List<Long> arrived = new ArrayList<>();
		/** Ids of {@link #lines}' decisions. */
		final Set<String> ids = new HashSet<>();
		final List<Choices.Change> changes = new ArrayList<>();
		/** Event runs: target units by source ref. */
		final Map<String, List<long[]>> units = new HashMap<>();
		/** Where the run's one recalculation starts: the earliest key of its lines. */
		OKey from;
		/** Recipe runs: the sale whose parts they are. */
		String trade;
		/** Each book the run recalculates → the earliest key a line of the run touches it at. */
		final Map<Book, OKey> books = new LinkedHashMap<>();

		/** Whether a line of this kind belongs with the ones the run has. */
		boolean takes(Mode m, DecisionRecord d)
		{
			return m == Mode.NEUTRAL || mode == Mode.NEUTRAL
				|| m == mode && (m != Mode.RECIPE || trade.equals(Refs.id(d.getRef())) && !ids.contains(d.getId()));
		}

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
				choices.scope(prev, bs, k);
			}
			choices.scope(d, bs, k);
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

		void note(Choices.Change c)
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
		final java.util.function.BiConsumer<LedgerRecord, LedgerException> refused;
		final List<LedgerRecord> out = new ArrayList<>();
		final List<Tx> added = new ArrayList<>();
		final List<Tx> removed = new ArrayList<>();
		Run run;

		Batch(String account, long at, java.util.function.BiConsumer<LedgerRecord, LedgerException> refused)
		{
			this.account = account;
			this.at = at;
			this.refused = refused;
		}

		void add(Mode m, DecisionRecord prev, long prevArrived, DecisionRecord d, Choices.Change c)
		{
			if (run == null)
			{
				run = new Run();
			}
			if (m != Mode.NEUTRAL)
			{
				run.mode = m;
				run.trade = m == Mode.RECIPE ? Refs.id(d.getRef()) : null;
			}
			run.lines.add(new DecisionRecord[]{prev, d});
			run.arrived.add(prevArrived);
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
				take(ledger.apply(account, r, at));
			}
			catch (LedgerException e)
			{
				if (refused == null)
				{
					throw e;
				}
				refused.accept(r, e);
			}
			finally
			{
				if (r instanceof DecisionRecord)
				{
					state.arrivalOf.remove(((DecisionRecord) r).getId()); // (refused before it was stored)
				}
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
			for (Choices.Change c : x.changes)
			{
				bs.addAll(c.bs);
				from = from == null ? c.from : OKey.min(from, c.from);
				allReverts &= c.revert;
				choices.strict(c);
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
				ok = x.mode == Mode.RECIPE || onlyOwnEffects(x) && samePoolEvents(x, before);
			}
			catch (LedgerException e)
			{
				ok = false;
			}
			finally
			{
				state.undo = null;
				state.strictRecipes.clear();
			}
			if (ok)
			{
				state.stats.sharedRecalculations++;
				take(txs.commit());
				return;
			}
			// put the ledger back as it was before the run, then apply its lines one by one
			state.stats.runFallbacks++;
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
			long arrived = state.arrivalOf(d.getId());
			choices.putBack(prev, x.arrived.get(i), d);
			state.arrivalOf.put(d.getId(), arrived); // applied again right after this: the arrival its line carries is still that one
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
}
