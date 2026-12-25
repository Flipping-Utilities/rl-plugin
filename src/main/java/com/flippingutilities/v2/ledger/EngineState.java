package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.TransactionRecord;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * The state of one {@link LedgerEngine} that its parts share: the store and options, the ledger thread, the hot
 * ledger and its index, every choice, the hot window's transactions, and the change counters of prepared groups.
 *
 * <p>Everything here belongs to the ledger thread (the single writer) except what is marked volatile, which readers
 * on other threads see through the engine's getters. The parts change these fields directly; keeping them in one
 * place keeps the parts from holding back-references to each other's fields.</p>
 */
final class EngineState
{
	// ------------------------------------------------------------------ engine, thread, readers

	final LedgerStore store;
	final LedgerEngine.Options opt;
	final ExecutorService thread;
	/** The ledger thread itself: commands issued from it run inline (W3 runs storage work there and calls back in). */
	volatile Thread ledgerThread;
	final List<Consumer<LedgerSnapshot>> listeners = new CopyOnWriteArrayList<>();
	volatile LedgerSnapshot snapshot = LedgerSnapshot.EMPTY;
	/**
	 * Read-only: another RuneLite client writes this profile's journals (docs/v2/multi-client.md). The engine then
	 * journals nothing and saves no derived state: it follows the writer's lines ({@link LedgerEngine#follow}) and derives what it
	 * shows from them. Commands that journal ask the {@link LedgerEngine.WriteGate} first, which may make this client the writer.
	 */
	volatile boolean readOnly;
	volatile LedgerEngine.WriteGate gate;
	/** Recalculations that found a divergence while read-only (lines the writer hasn't journaled yet, or a crash). */
	volatile long readOnlyDivergences;
	final LedgerEngine.Stats stats = new LedgerEngine.Stats();

	// ------------------------------------------------------------------ ledger-thread state

	Ledger hot;
	IndexMath.Acc index;
	/** Every choice (d, pol, acct) with its journal account, in arrival order. */
	final List<Held> choices = new ArrayList<>();
	/** Id -> why, of the choices the components taken in don't let apply; null unless {@link LedgerEngine#carryChoices} asks. */
	Map<String, String> refused;
	/**
	 * The {@link #choices} that tie accounts (a transfer) or items (a line of several items), in the same order: what
	 * {@link ComponentGraph#cluster} and {@link ComponentGraph#components} look at, without a pass over every choice of the profile per command.
	 */
	final List<Held> tying = new ArrayList<>();
	/** The {@link #choices} by item tag, and those with none (or an account record): what {@link ComponentBuilder#gather} reads. */
	final Map<Integer, List<Held>> choicesByItem = new HashMap<>();
	final List<Held> itemless = new ArrayList<>();
	/** The {@link #choices} (without account records) by id: the last version of each. */
	final Map<String, Held> latestChoices = new HashMap<>();
	/** Choices that can't apply now, by id: the player sees them ({@link LedgerSnapshot#getNotApplied}). */
	final Map<String, NotApplied> notApplied = new java.util.TreeMap<>();
	/** {@link #answers()} folded over the first {@code answersSeen} choices (reset when choices are dropped). */
	final Map<String, DecisionRecord> latestAnswers = new LinkedHashMap<>();
	int answersSeen;
	/** Active transactions closed in the hot window, by id. */
	final Map<String, TransactionRecord> hotTx = new HashMap<>();
	/**
	 * {@link #hotTx} in snapshot order ({@link #HOT_ORDER}), null when a bulk change needs a fresh sort. A trade's own
	 * transactions are placed one by one, so a publish after each command does not sort the whole hot window again.
	 */
	List<TransactionRecord> hotSorted;
	static final Comparator<TransactionRecord> HOT_ORDER =
		Comparator.comparingLong(TransactionRecord::getClosedAt).thenComparing(TransactionRecord::getId);
	/**
	 * Item of each {@link #hotTx} transaction, taken when it entered (from the journal line's item tags or the ledger
	 * that made it): after a reopen the hot ledger has no source for a closed sale (review M16).
	 */
	final Map<String, Integer> hotItem = new HashMap<>();
	/** {@link #hotItem} the other way round: a recalculation finds its items' hot transactions without a full scan. */
	final Map<Integer, Set<String>> hotByItem = new HashMap<>();
	final Map<String, Long> lastPosition = new HashMap<>();
	final Set<String> dirty = new HashSet<>();
	final List<String> accounts = new ArrayList<>();
	long hotStart;
	long sessionStart;
	long generation;
	/**
	 * Change counters for prepared groups ({@link LedgerEngine#prepare}): every journaled or followed line bumps its items, every
	 * recalculation its component's items, and anything wider (an open, a rebuild, a choice on no item) the epoch. A
	 * group prepared at {@code seq} s is still what a commit would do while neither its items nor the epoch moved past s.
	 */
	long seq;
	long epochSeq;
	final Map<Integer, Long> itemSeq = new HashMap<>();

	// ------------------------------------------------------------------ the settle of pulled lines
	// The settler runs it; commands, the publisher and the flush check it.

	/** Ledger thread: the settle running now, or null. */
	RemoteSettler.SettleJob settle;

	/** Ledger thread: a settle slice is running (its own guards don't apply). */
	boolean inSettle;

	/** Accounts of the settle running now (any thread reads it). */
	final Set<String> settling = java.util.concurrent.ConcurrentHashMap.newKeySet();

	/** Message of the asserts on methods that only the ledger thread (the single writer) may run. */
	static final String LEDGER_THREAD_ONLY = "ledger thread only";

	EngineState(LedgerStore store, LedgerEngine.Options options)
	{
		this.store = store;
		this.opt = options;
		this.thread = options.isInline() ? null : Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "flipping-ledger");
			t.setDaemon(true);
			ledgerThread = t;
			return t;
		});
	}

	/** A choice that can't apply now. */
	static final class NotApplied
	{
		/** What it is about (0: no item). */
		final int item;
		/** When it was made, as a replay takes it: a fact from before then can make it possible. */
		final long at;

		NotApplied(int item, long at)
		{
			this.item = item;
			this.at = at;
		}
	}

	/** A choice with the account whose journal it came from. */
	static final class Held
	{
		final String account;
		final StoredRecord line;

		Held(String account, StoredRecord line)
		{
			this.account = account;
			this.line = line;
		}
	}

	/** True on the ledger thread (or always, for an inline engine). */
	boolean onLedgerThread()
	{
		return thread == null || Thread.currentThread() == ledgerThread;
	}

	long now()
	{
		return opt.getClock().getAsLong();
	}

	Ledger newLedger()
	{
		return newLedger(opt);
	}

	static Ledger newLedger(LedgerEngine.Options opt)
	{
		return new Ledger(opt.getAutoRematchWindowMs(), opt.getIds(), opt.getPrices());
	}

	/** Latest version of every answer, dismissal and rule decision, active ones only, in arrival order. */
	List<DecisionRecord> answers()
	{
		// choices are appended in arrival order (and only dropped wholesale): fold in the new ones only, a publish after
		// every command scanned the whole journal's choices
		if (answersSeen > choices.size())
		{
			dropAnswers();
		}
		Map<String, DecisionRecord> latest = latestAnswers;
		for (int i = answersSeen; i < choices.size(); i++)
		{
			Held h = choices.get(i);
			if (h.line.getRecord() instanceof DecisionRecord)
			{
				DecisionRecord d = (DecisionRecord) h.line.getRecord();
				if (d.getType() == DecisionType.ANSWER || d.getType() == DecisionType.DISMISS || d.getType() == DecisionType.RULE)
				{
					DecisionRecord old = latest.get(d.getId());
					if (old == null || Edits.changedAt(old) <= Edits.changedAt(d))
					{
						latest.remove(d.getId());
						latest.put(d.getId(), d);
					}
				}
			}
		}
		answersSeen = choices.size();
		List<DecisionRecord> out = new ArrayList<>(latest.size());
		for (DecisionRecord d : latest.values())
		{
			if (d.isActive())
			{
				out.add(d);
			}
		}
		return Collections.unmodifiableList(out);
	}

	void dropAnswers()
	{
		latestAnswers.clear();
		answersSeen = 0;
	}

	/**
	 * Before a choice of an account: one that was deleted meanwhile (an answer taken back later) gets no folder for it, or its
	 * history couldn't come back.
	 */
	void requireHere(String account)
	{
		if (!store.takesChoices(account))
		{
			throw new LedgerException(store.isAway(account) ? "the history of its account is being made again, try again in a moment"
				: "its account isn't here any more, bring it back first");
		}
	}

	/** Before a command that journals: a read-only engine asks the gate (which may make this client the writer). */
	void ensureWritable() throws IOException
	{
		if (!readOnly)
		{
			return;
		}
		LedgerEngine.WriteGate g = gate;
		if (g != null)
		{
			g.acquire();
		}
		if (readOnly)
		{
			throw new IllegalStateException("another RuneLite client writes this profile's history; try again in a moment");
		}
	}
}
