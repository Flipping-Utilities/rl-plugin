package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.ledger.ComponentBuilder.Comp;
import com.flippingutilities.v2.ledger.ComponentBuilder.Gathered;
import com.flippingutilities.v2.ledger.ComponentBuilder.JournalLine;
import com.flippingutilities.v2.ledger.ComponentBuilder.State;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.UnknownRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import lombok.Builder;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

/**
 * The ledger engine: one ledger thread is the single writer of a profile's journals; readers get immutable
 * {@link LedgerSnapshot}s (docs/v2/records.md §15).
 *
 * <h3>Memory: hot ledger + component ledgers</h3>
 * <ul>
 *   <li>The <b>hot ledger</b> holds only what continuing in order needs: open lots and open shorts (seeded from
 *   {@code lots.json}), book watermarks, running trades, every choice, and the hot window's transactions as records.
 *   In-order facts (the normal live case) take its fast path and are journaled with their transactions.</li>
 *   <li>Anything that needs a recalculation (late data, a decision, a policy, a trade's flags, a movement edit) runs
 *   on a <b>component ledger</b>: a fresh {@link Ledger} replaying the full history of the affected items (closed under
 *   the decisions that tie items together, across the accounts of a group), loaded with
 *   {@link LedgerStore#loadItem}. Its rebuilt transactions adopt the stored ids by content, the command is applied, and
 *   the hot ledger's books for those items are re-seeded from it. Previews do the same on a ledger that is thrown
 *   away, so a preview is exactly what an apply journals.</li>
 *   <li>A full rebuild (no or stale derived state) goes one component at a time, so the peak is one item's history,
 *   not the account's.</li>
 * </ul>
 *
 * <h3>Threading</h3>
 * Every command returns a future completed on the ledger thread; listeners are called on it after each publish and
 * must hand UI work elsewhere. {@link #snapshot()} is safe from any thread.
 */
@Slf4j
public final class LedgerEngine implements AutoCloseable
{
	/** Bump when derived state written by an older engine must be rebuilt. */
	public static final int ENGINE_VERSION = 1;

	private static final String STUB_RECALC = "recalculation on a book seeded";

	@Value
	@Builder
	public static class Options
	{
		@Builder.Default
		long autoRematchWindowMs = Ledger.DAY_MS;
		/** Arrival months kept in memory: the current one and the previous ones (transactions list, trades). */
		@Builder.Default
		int hotMonths = 2;
		@Builder.Default
		IdSource ids = IdSource.random();
		@Builder.Default
		PriceSource prices = PriceSource.NONE;
		@Builder.Default
		LongSupplier clock = System::currentTimeMillis;
		/** Run commands on the caller's thread (tests) instead of the ledger thread. */
		@Builder.Default
		boolean inline = false;
	}

	/** Counters for tests and the debug panel. */
	/**
	 * Counters written by the ledger thread only (so {@code ++} is safe) and read from any thread (tests, diagnostics):
	 * volatile for visibility.
	 */
	public static final class Stats
	{
		public volatile long hotCommands;
		public volatile long componentBuilds;
		public volatile long componentLines;
		public volatile long repairs;
		public volatile long rebuiltAccounts;
		public volatile long skippedChoices;
		public volatile long wideCommands;
		/** Legacy results a rebuild no longer derived, kept instead of voided. */
		public volatile long keptLegacy;
	}
	/** Shared by the parts below; see {@link EngineState} for which thread owns what. */
	final EngineState state;
	private final ComponentGraph graph;
	private final SyncRoles sync;
	private final SnapshotPublisher publisher;
	private final PeriodReports reports;
	private final Journal journal;
	private final ComponentBuilder builder;
	private final RebuildAnswers answers;
	private final Rebuilds rebuilds;
	private final RemoteSettler settler;
	public final Stats stats;
	/**
	 * Asked on the ledger thread before a command journals while the engine is read-only: returns once this client may
	 * write (after {@link #setReadOnly}{@code (false)}), or throws why it can't.
	 */
	public interface WriteGate
	{
		void acquire() throws IOException;
	}

	public LedgerEngine(LedgerStore store, Options options)
	{
		state = new EngineState(store, options);
		stats = state.stats;
		graph = new ComponentGraph(state);
		sync = new SyncRoles(state);
		publisher = new SnapshotPublisher(state);
		reports = new PeriodReports(state, publisher);
		journal = new Journal(state, sync, graph, publisher);
		builder = new ComponentBuilder(state, sync, graph, publisher, journal);
		answers = new RebuildAnswers(state, builder, publisher, journal);
		rebuilds = new Rebuilds(state, graph, builder, journal, publisher, answers);
		settler = new RemoteSettler(state, sync, graph, publisher, journal, builder, answers, rebuilds);
	}

	// ================================================================== public API

	public LedgerSnapshot snapshot()
	{
		return state.snapshot;
	}

	/** See {@link #readOnly}. Ledger thread, or before the engine opens. */
	public void setReadOnly(boolean readOnly)
	{
		assert onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		state.readOnly = readOnly;
		publisher.bumpAll();
	}

	public boolean isReadOnly()
	{
		return state.readOnly;
	}

	public void setWriteGate(WriteGate gate)
	{
		state.gate = gate;
	}

	/** Recalculations that found stored transactions to repair while read-only (status, tests). */
	public long readOnlyDivergences()
	{
		return state.readOnlyDivergences;
	}

	// ================================================================== sync v2: writer and follower accounts
	/**
	 * Turns follower mode on or off for every account (see {@link SyncRoles#syncFollow}). Before {@link #open}, or on the ledger
	 * thread. Off (the default): every account is a writer, as without sync.
	 */
	public void setSyncFollow(boolean on)
	{
		sync.syncFollow = on;
	}

	public boolean isSyncFollow()
	{
		return sync.syncFollow;
	}

	/** Whether this engine journals automatic results for {@code account}. */
	public boolean writes(String account)
	{
		return sync.writes(account);
	}

	/**
	 * Makes an account a writer of its automatic results (sync v2 holds its lease and has pulled what the previous
	 * holder wrote), or a follower again. Becoming a writer recalculates and repairs what waited for one, and returns
	 * the lines that journaled (to push).
	 */
	public CompletableFuture<List<StoredRecord>> setSyncWriter(String account, boolean writer)
	{
		return run(() -> {
			settler.settled(account);
			if (!writer)
			{
				sync.syncWriters.remove(account);
				return Collections.<StoredRecord>emptyList();
			}
			sync.syncWriters.add(account);
			List<StoredRecord> out = settleWaiting(account);
			publisher.publish();
			return out;
		});
	}

	/** Every account is a writer (tests: see {@link #setSyncWriterAll(boolean, Collection)}). */
	public CompletableFuture<List<StoredRecord>> setSyncWriterAll(boolean writer)
	{
		return setSyncWriterAll(writer, null);
	}

	/**
	 * Local mode (sync can't reach the site for long: this PC writes on its own, see docs/v2/sync.md): the accounts this
	 * PC plays ({@code played}: logged in here, or offers recorded here; null: every account) write their results. The
	 * others stay followers: their history came from the site or another device, whose writer (or the site matcher)
	 * writes their results; what this PC derives of them only shows. One that gets an offer recorded here meanwhile writes
	 * from then on ({@link #journal}). Off: every account follows again.
	 */
	public CompletableFuture<List<StoredRecord>> setSyncWriterAll(boolean writer, Collection<String> played)
	{
		return run(() -> {
			settler.settledAll();
			List<StoredRecord> out = new ArrayList<>();
			if (!writer)
			{
				sync.localWriters = false;
				sync.syncWriters.clear();
				return out;
			}
			sync.localWriters = true;
			for (String a : state.accounts)
			{
				if (played == null || played.contains(a))
				{
					sync.syncWriters.add(a);
				}
			}
			Set<String> waiting = new TreeSet<>(sync.waitingItems.keySet());
			waiting.addAll(sync.waitingWide);
			for (String a : waiting)
			{
				if (sync.syncWriters.contains(a))
				{
					out.addAll(settleWaiting(a));
				}
			}
			publisher.publish();
			return out;
		});
	}

	/** Follower accounts whose automatic work waits for a writer (sync v2 asks for their lease). Any thread. */
	public Set<String> waitingForWriter()
	{
		return new TreeSet<>(sync.waitingAccounts);
	}

	/** Recalculates and repairs what waited for a writer in the account's cluster, once every member writes. */
	private List<StoredRecord> settleWaiting(String account) throws IOException
	{
		if (state.readOnly || !state.accounts.contains(account))
		{
			return Collections.emptyList();
		}
		Set<String> accts = graph.cluster(Collections.singleton(account));
		if (!sync.writesAll(accts))
		{
			return Collections.emptyList();
		}
		boolean wide = false;
		Set<Integer> items = new TreeSet<>();
		for (String a : accts)
		{
			wide |= sync.waitingWide.contains(a);
			items.addAll(sync.waitingItems.getOrDefault(a, Collections.emptySet()));
		}
		List<StoredRecord> before = sync.journaledSince;
		sync.journaledSince = new ArrayList<>();
		try
		{
			if (wide)
			{
				rebuilds.rebuildCluster(accts);
			}
			else if (!items.isEmpty())
			{
				for (Set<Integer> comp : graph.components(accts, items))
				{
					Comp c = builder.buildComponent(accts, comp);
					builder.repair(c);
					builder.reseed(c);
				}
			}
			for (String a : accts)
			{
				sync.waitingWide.remove(a);
				sync.waitingItems.remove(a);
				sync.waitingAccounts.remove(a);
			}
			return sync.journaledSince;
		}
		finally
		{
			sync.journaledSince = before;
		}
	}

	/**
	 * Lines another client journaled in an account (read by {@code AccountStore.poll}), applied without journaling
	 * anything: choices and trades are restored, transactions taken as stored, and the books of the items they concern
	 * recalculated from the journal (the open path's refresh, so the result equals a fresh open). An account this
	 * engine doesn't know yet (just upgraded by the writer) is read whole.
	 */
	public CompletableFuture<LedgerSnapshot> follow(String account, List<StoredRecord> lines)
	{
		return run(() -> {
			doFollow(account, lines);
			return publisher.publish();
		});
	}

	/**
	 * {@link #follow} for every account of one poll round, in one go: a void read in one account's lines and its
	 * transaction in another's are matched whatever the order.
	 */
	public CompletableFuture<LedgerSnapshot> followAll(Map<String, List<StoredRecord>> lines)
	{
		return run(() -> {
			settler.settledAll();
			if (journal.followVoids.size() > 50_000)
			{
				journal.followVoids.clear(); // voids of transactions older than the hot window: never read
			}
			journal.earlyVoids = journal.followVoids;
			try
			{
				for (Map.Entry<String, List<StoredRecord>> e : lines.entrySet())
				{
					doFollow(e.getKey(), e.getValue());
				}
			}
			finally
			{
				journal.earlyVoids = null;
			}
			return publisher.publish();
		});
	}

	/** Group records another client journaled in the profile journal (see {@link #follow}). */
	public CompletableFuture<LedgerSnapshot> followProfile(List<StoredRecord> lines)
	{
		return run(() -> {
			settler.settledAll();
			Set<String> affected = new LinkedHashSet<>();
			for (StoredRecord s : lines)
			{
				if (s.getRecord() instanceof GroupRecord)
				{
					GroupRecord g = (GroupRecord) s.getRecord();
					affected.addAll(g.getMembers());
					affected.addAll(graph.cluster(g.getMembers()));
					graph.noteGroup(g);
					state.hot.restoreChoice(g);
					affected.addAll(graph.cluster(affected));
				}
			}
			affected.retainAll(state.accounts);
			if (!affected.isEmpty())
			{
				rebuilds.rebuildCluster(affected);
			}
			return publisher.publish();
		});
	}

	/**
	 * Journals facts that were recorded elsewhere with their own arrival times (an account's inbox: the player client
	 * recorded them, this client writes the journal), in order, and applies them like {@link #append}.
	 */
	public CompletableFuture<List<StoredRecord>> appendAt(String account, List<? extends LedgerRecord> records,
		List<Long> arrivals)
	{
		return run(() -> {
			state.ensureWritable();
			return doAppend(account, records, arrivals);
		});
	}

	public void addListener(Consumer<LedgerSnapshot> l)
	{
		state.listeners.add(l);
	}

	public void removeListener(Consumer<LedgerSnapshot> l)
	{
		state.listeners.remove(l);
	}

	/**
	 * Loads the profile: derived state (open lots, index, engine state) plus the hot window, then refreshes the items
	 * touched by lines journaled after the derived state was saved (a crash, or another device's lines). Accounts
	 * without usable derived state are rebuilt one component at a time.
	 */
	public CompletableFuture<LedgerSnapshot> open()
	{
		return run(this::doOpen);
	}

	/**
	 * Journals facts (and choices) of an account in order and applies them. Returns the journaled lines (each input
	 * followed by what the engine derived from it).
	 */
	public CompletableFuture<List<StoredRecord>> append(String account, List<? extends LedgerRecord> records)
	{
		return run(() -> {
			state.ensureWritable();
			return doAppend(account, records, null);
		});
	}

	/**
	 * Lines pulled from osrs.cloud (sync v2), written by other devices or the site: journaled verbatim (with their
	 * original arrival time and items, marked as pulled so they are never pushed back), transactions, voids and legacy
	 * results included (review L2). Nothing is derived yet: {@link #settleRemote} recalculates the items they touch
	 * like a {@link #follow} does, so the result equals a fresh open of the journal. A pull of many pages journals
	 * each page here and settles once at the end.
	 */
	public CompletableFuture<List<StoredRecord>> appendRemote(String account, List<StoredRecord> lines)
	{
		return append(account, lines, true);
	}

	/**
	 * Lines this PC wrote itself, rewritten outside the engine (sync v2 reconcile: a 1.x result moved onto free units),
	 * journaled like {@link #appendRemote} but as local lines, so they go up. {@link #settleRemote} takes them in.
	 */
	public CompletableFuture<List<StoredRecord>> appendImported(String account, List<StoredRecord> lines)
	{
		return append(account, lines, false);
	}

	private CompletableFuture<List<StoredRecord>> append(String account, List<StoredRecord> lines, boolean remote)
	{
		return run(() -> {
			settler.settled(account);
			state.ensureWritable();
			if (!state.accounts.contains(account))
			{
				state.accounts.add(account);
				sync.remoteWide.add(account);
			}
			List<StoredRecord> batch = new ArrayList<>(lines.size());
			for (StoredRecord s : lines)
			{
				LedgerRecord r = s.getRecord();
				if (r instanceof UnknownRecord || r instanceof HeaderRecord || r instanceof GroupRecord)
				{
					continue; // groups are profile records (not synced yet); unknown kinds aren't stored
				}
				batch.add(s);
			}
			if (batch.isEmpty())
			{
				return Collections.<StoredRecord>emptyList();
			}
			List<StoredRecord> done = new ArrayList<>(batch.size());
			sync.journalingRemote = remote;
			try
			{
				// each line in its arrival month, as on the PC that wrote it (a batch goes to one month): a pull page spans
				// months, and reads that start at a month must find every line arrived since
				Map<YearMonth, List<StoredRecord>> byMonth = new LinkedHashMap<>();
				for (StoredRecord s : batch)
				{
					byMonth.computeIfAbsent(monthOf(s.getArrivedAt()), k -> new ArrayList<>()).add(s);
				}
				for (List<StoredRecord> part : byMonth.values())
				{
					done.addAll(journal.journal(account, part));
				}
			}
			finally
			{
				sync.journalingRemote = false;
			}
			Set<Integer> tail = sync.remoteTail.computeIfAbsent(account, k -> new TreeSet<>());
			for (StoredRecord s : done)
			{
				LedgerRecord r = s.getRecord();
				if (r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof AccountRecord)
				{
					state.hot.restoreChoice(r);
					// account records (freeze cutover) and choices on no item concern the whole account
					if (r instanceof AccountRecord || s.getItems().length == 0)
					{
						sync.remoteWide.add(account);
					}
				}
				else if (r instanceof TradeRecord || (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE))
				{
					state.hot.restoreChoice(r);
				}
				else if (ItemTags.isLegacy(r) && ItemTags.legless((TransactionRecord) r))
				{
					// a numbers-only v1 result: reports only, no lot is touched
					state.index.add((TransactionRecord) r, 0, +1);
				}
				graph.noteTie(r, s.getItems());
				for (int i : s.getItems())
				{
					tail.add(i);
				}
			}
			return done;
		});
	}

	/**
	 * Recalculates what pulled lines ({@link #appendRemote}) touched: each component of their items is rebuilt from the
	 * journal, repaired when this PC writes the account (sync v2 lease), and taken in. Returns what the repair journaled.
	 */
	public CompletableFuture<List<StoredRecord>> settleRemote()
	{
		if (state.thread == null || Thread.currentThread() == state.ledgerThread)
		{
			// inline (an upgrade's merge, tests): all at once
			return run(() -> {
				settler.settledAll();
				RemoteSettler.SettleJob j = settler.startSettle();
				if (j == null)
				{
					return Collections.<StoredRecord>emptyList();
				}
				settler.finishSettle();
				return j.done.join();
			});
		}
		CompletableFuture<RemoteSettler.SettleJob> started = run(() -> {
			settler.settledAll();
			RemoteSettler.SettleJob j = settler.startSettle();
			if (j != null)
			{
				state.thread.execute(() -> settler.settleSlice(j));
			}
			return j;
		});
		return started.thenCompose(j -> j == null ? CompletableFuture.completedFuture(Collections.<StoredRecord>emptyList())
			: j.done);
	}

	// ------------------------------------------------------------------ settling pulled lines in slices
	/** Whether {@code account} is being settled now: its trades are parked until {@link #onSettled}. Any thread. */
	public boolean isSettling(String account)
	{
		return state.settling.contains(account);
	}

	/** Runs {@code r} on the ledger thread each time a settle ends. */
	public void onSettled(Runnable r)
	{
		settler.settledHooks.add(r);
	}

	/**
	 * Lines of an account that just became invisible to reads (sync v2 marked them dead in the store): the items they
	 * concerned are recalculated from what is left (repaired when this PC writes the account).
	 */
	public CompletableFuture<List<StoredRecord>> reloadItems(String account, Collection<Integer> items, boolean wide)
	{
		return run(() -> {
			settler.settled(account);
			List<StoredRecord> before = sync.journaledSince;
			sync.journaledSince = new ArrayList<>();
			try
			{
				Set<String> accts = graph.cluster(Collections.singleton(account));
				if (wide)
				{
					rebuilds.rebuildCluster(accts);
				}
				else if (!items.isEmpty())
				{
					for (Set<Integer> comp : graph.components(accts, new TreeSet<>(items)))
					{
						Comp c = builder.buildComponent(accts, comp);
						builder.repair(c);
						builder.reseed(c);
					}
				}
				publisher.publish();
				return sync.journaledSince;
			}
			finally
			{
				sync.journaledSince = before;
			}
		});
	}

	/** What a choice would do, without journaling it. {@code items}: items the choice concerns (UI knows them). */
	public CompletableFuture<Preview> preview(String account, LedgerRecord choice, int... items)
	{
		return run(() -> doCommand(account, choice, state.now(), false, items));
	}

	/** Applies and journals a choice; the returned preview is what it did. Fails with {@link LedgerException}. */
	public CompletableFuture<Preview> apply(String account, LedgerRecord choice, int... items)
	{
		return run(() -> {
			state.ensureWritable();
			Preview p = doCommand(account, choice, state.now(), true, items);
			publisher.publish();
			return p;
		});
	}

	/**
	 * What several choices of one account would do together (W4: "Accept N sure guesses", bulk answers), without
	 * journaling them. {@code items}: the items they concern.
	 */
	public CompletableFuture<Preview> previewAll(String account, List<? extends LedgerRecord> choices, int... items)
	{
		return run(() -> doBatch(account, choices, state.now(), false, items));
	}

	/**
	 * Applies several choices of one account in one recalculation and one journal batch (all or nothing for choices
	 * on known items). Keep batches to items that belong together: the component ledger holds all of their history.
	 */
	public CompletableFuture<Preview> applyAll(String account, List<? extends LedgerRecord> choices, int... items)
	{
		return run(() -> {
			state.ensureWritable();
			Preview p = doBatch(account, choices, state.now(), true, items);
			publisher.publish();
			return p;
		});
	}

	/** Saves derived state of the accounts changed since the last flush. */
	/**
	 * The engine components (items recalculated together, closed over the choices that tie items) of some items of an
	 * account's cluster. Choices on items of different components never change each other's result, so each component
	 * can be previewed and applied on its own and the results add up.
	 */
	public CompletableFuture<List<Set<Integer>>> components(String account, Collection<Integer> items)
	{
		return run(() -> {
			settler.settled(account);
			return graph.components(graph.cluster(Collections.singleton(account)), new TreeSet<>(items));
		});
	}

	public CompletableFuture<Void> flush()
	{
		return run(() -> {
			// a settle's accounts stay dirty: their state is saved once it is whole
			doFlush();
			return null;
		});
	}

	/** Recomputes an account's (cluster's) whole state from its journal, one component at a time. */
	/**
	 * Takes in an account that just got a journal of its own (an upgrade) from the derived state saved with it, as an
	 * open does: its open lots and totals are seeded, lines after the state's position are refreshed. Without usable
	 * derived state, or when the account shares books with others (a group, a transfer), it is {@link #rebuild}t from
	 * its journal. The upgrade saves its first derivation's state (Migrator), so the account isn't derived twice.
	 */
	public CompletableFuture<Void> load(String account)
	{
		return run(() -> {
			settler.settled(account);
			Set<String> cl = graph.cluster(Collections.singleton(account));
			Optional<DerivedState> d = cl.size() == 1 && !state.hot.scopeFor(account).startsWith("g:") ? state.store.loadDerived(account)
				: Optional.empty();
			if (!d.isPresent() || d.get().getEngineVersion() != ENGINE_VERSION)
			{
				rebuilds.rebuildCluster(cl);
				publisher.publish();
				return null;
			}
			boolean mine = journal.earlyVoids == null;
			if (mine)
			{
				journal.earlyVoids = new HashSet<>();
			}
			try
			{
				rebuilds.dropAccountState(cl);
				state.lastPosition.remove(account);
				if (!state.accounts.contains(account))
				{
					state.accounts.add(account);
				}
				Set<String> rebuild = new LinkedHashSet<>();
				Map<String, Set<Integer>> refresh = new LinkedHashMap<>();
				openAccount(account, YearMonth.from(Instant.ofEpochMilli(state.hotStart).atOffset(ZoneOffset.UTC)), rebuild, refresh);
				if (!rebuild.isEmpty())
				{
					rebuilds.rebuildCluster(graph.cluster(rebuild));
				}
				else if (refresh.containsKey(account))
				{
					for (Set<Integer> comp : graph.components(cl, refresh.get(account)))
					{
						Comp c = builder.buildComponent(cl, comp);
						builder.repair(c);
						builder.reseed(c);
					}
					state.dirty.add(account);
				}
			}
			finally
			{
				if (mine)
				{
					journal.earlyVoids = null;
				}
			}
			publisher.publish();
			return null;
		});
	}

	public CompletableFuture<Void> rebuild(String account)
	{
		return run(() -> {
			settler.settled(account);
			rebuilds.rebuildCluster(graph.cluster(Collections.singleton(account)));
			publisher.publish();
			return null;
		});
	}

	/** Totals of {@code [fromMs, toMs)} for the given accounts (null = all), from saved transactions only. */
	/** Upper bound for period totals (2200-01-01): later {@code toMs} values mean "all time". */
	public static final long MAX_TOTALS_MS = 7_258_118_400_000L;

	public CompletableFuture<PeriodTotals> totals(long fromMs, long toMs, Set<String> accts)
	{
		// "all time" callers pass Long.MAX_VALUE: clamp to a date the month math can hold (year 2200)
		long from = Math.max(0, fromMs), to = Math.min(toMs, MAX_TOTALS_MS);
		return run(() -> {
			if (state.settle != null && !state.inSettle)
			{
				// an account being settled is left out until it is whole (its index is being rebuilt)
				Set<String> use = new TreeSet<>(accts == null ? state.accounts : accts);
				use.removeAll(state.settling);
				return reports.doTotals(from, Math.max(from, to), use);
			}
			return reports.doTotals(from, Math.max(from, to), accts);
		});
	}

	/** Every journal line concerning an item of an account (its group), plus its active transactions. */
	public CompletableFuture<ItemHistory> itemHistory(String account, int itemId)
	{
		return run(() -> {
			settler.settled(account);
			List<StoredRecord> lines = new ArrayList<>();
			Map<String, TransactionRecord> tx = new LinkedHashMap<>();
			for (String a : graph.cluster(Collections.singleton(account)))
			{
				state.store.loadItem(a, itemId, line -> {
					StoredRecord s = withAccount(line, a);
					LedgerRecord r = s.getRecord();
					if (r instanceof TransactionRecord)
					{
						tx.put(((TransactionRecord) r).getId(), (TransactionRecord) r);
					}
					else if (r instanceof VoidRecord)
					{
						tx.remove(((VoidRecord) r).getTransactionId());
					}
					else
					{
						lines.add(s);
					}
				});
			}
			return new ItemHistory(lines, new ArrayList<>(tx.values()));
		});
	}

	/**
	 * A journal line with its account filled in: converted v1 history doesn't repeat the account on every trade, fill
	 * and movement (the journal is the account's), while readers of {@link #itemHistory} compare accounts.
	 */
	static StoredRecord withAccount(StoredRecord s, String account)
	{
		LedgerRecord r = s.getRecord();
		LedgerRecord out = r;
		if (r instanceof FillRecord && ((FillRecord) r).getAccount() == null)
		{
			out = ((FillRecord) r).toBuilder().account(account).build();
		}
		else if (r instanceof TradeRecord && ((TradeRecord) r).getAccount() == null)
		{
			out = ((TradeRecord) r).toBuilder().account(account).build();
		}
		else if (r instanceof MovementRecord && ((MovementRecord) r).getAccount() == null)
		{
			out = ((MovementRecord) r).toBuilder().account(account).build();
		}
		else if (r instanceof TransactionRecord && ((TransactionRecord) r).getAccount() == null)
		{
			out = ((TransactionRecord) r).toBuilder().account(account).build();
		}
		return out == r ? s : new StoredRecord(s.getPosition(), s.getArrivedAt(), s.getItems(), out);
	}

	static TransactionRecord withAccount(TransactionRecord x, String account)
	{
		return x.getAccount() != null || account == null ? x : x.toBuilder().account(account).build();
	}

	@Value
	public static class ItemHistory
	{
		List<StoredRecord> facts;
		List<TransactionRecord> transactions;
	}

	@Override
	public void close()
	{
		try
		{
			flush().get(60, TimeUnit.SECONDS);
		}
		catch (Exception e)
		{
			log.warn("ledger flush on close failed", e);
		}
		if (state.thread != null)
		{
			state.thread.shutdown();
		}
		if (settler.settleWorker != null)
		{
			settler.settleWorker.shutdown();
		}
	}

	/**
	 * A killed process: the ledger thread stops now, nothing is saved. Named for tests, but production calls it too:
	 * V2Runtime's crash hook uses it to drop the engine without the flush a {@link #close} would do.
	 */
	public void abandonForTest()
	{
		if (state.thread != null)
		{
			state.thread.shutdownNow();
		}
	}

	/**
	 * Runs any work on the ledger thread (the single writer of the profile's journals, records.md §15): W3 runs its
	 * storage calls (fill coalescing, v1 dual-write, migration) here. Engine commands called from inside run inline.
	 */
	public <T> CompletableFuture<T> submit(Callable<T> c)
	{
		return run(c);
	}

	/** True on the ledger thread (or always, for an inline engine). */
	public boolean onLedgerThread()
	{
		return state.onLedgerThread();
	}

	private <T> CompletableFuture<T> run(Callable<T> c)
	{
		if (state.thread == null || Thread.currentThread() == state.ledgerThread)
		{
			CompletableFuture<T> f = new CompletableFuture<>();
			try
			{
				f.complete(c.call());
			}
			catch (Throwable e)
			{
				f.completeExceptionally(e);
			}
			return f;
		}
		return CompletableFuture.supplyAsync(() -> {
			try
			{
				return c.call();
			}
			catch (RuntimeException e)
			{
				throw e;
			}
			catch (IOException e)
			{
				throw new UncheckedIOException(e);
			}
			catch (Exception e)
			{
				throw new IllegalStateException(e);
			}
		}, state.thread);
	}

	// ================================================================== open / flush / rebuild

	private LedgerSnapshot doOpen() throws IOException
	{
		assert onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		settler.settledAll();
		journal.followVoids.clear(); // an open reads every journal
		boolean mine = journal.earlyVoids == null;
		if (mine)
		{
			journal.earlyVoids = new HashSet<>();
		}
		try
		{
			return doOpenAccounts();
		}
		finally
		{
			if (mine)
			{
				journal.earlyVoids = null;
			}
		}
	}

	private LedgerSnapshot doOpenAccounts() throws IOException
	{
		publisher.invalidatePositions();
		state.hot = state.newLedger();
		state.index = new IndexMath.Acc();
		state.choices.clear();
		state.tying.clear();
		state.choicesByItem.clear();
		state.itemless.clear();
		state.dropAnswers();
		state.hotTx.clear();
		state.hotSorted = null;
		state.hotItem.clear();
		state.hotByItem.clear();
		state.lastPosition.clear();
		state.dirty.clear();
		state.accounts.clear();
		long now = state.now();
		state.sessionStart = now;
		YearMonth hotMonth = YearMonth.from(Instant.ofEpochMilli(now).atOffset(ZoneOffset.UTC)).minusMonths(state.opt.getHotMonths() - 1);
		state.hotStart = hotMonth.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
		graph.groupedOnce.clear();
		state.store.loadProfile(s -> {
			if (s.getRecord() instanceof GroupRecord)
			{
				graph.noteGroup((GroupRecord) s.getRecord());
				state.hot.restoreChoice(s.getRecord());
			}
		});
		state.accounts.addAll(state.store.accounts());
		Set<String> rebuild = new LinkedHashSet<>();
		Map<String, Set<Integer>> refresh = new LinkedHashMap<>();
		Set<String> opened = new LinkedHashSet<>();
		List<String> todo = new ArrayList<>(state.accounts);
		while (!todo.isEmpty())
		{
			for (String a : todo)
			{
				if (opened.add(a))
				{
					openAccount(a, hotMonth, rebuild, refresh);
				}
			}
			// accounts without a journal of their own (a transfer's target, a group member) still have derived state
			todo = new ArrayList<>(graph.cluster(opened));
			todo.removeAll(opened);
			for (String a : todo)
			{
				if (!state.accounts.contains(a))
				{
					state.accounts.add(a);
				}
			}
		}
		if (!rebuild.isEmpty())
		{
			rebuilds.rebuildCluster(graph.cluster(rebuild));
		}
		for (Map.Entry<String, Set<Integer>> e : refresh.entrySet())
		{
			if (!rebuild.contains(e.getKey()))
			{
				Set<String> accts = graph.cluster(Collections.singleton(e.getKey()));
				for (Set<Integer> comp : graph.components(accts, e.getValue()))
				{
					Comp c = builder.buildComponent(accts, comp);
					builder.repair(c);
					builder.reseed(c);
				}
				state.dirty.add(e.getKey());
			}
		}
		return publisher.publish();
	}

	private void openAccount(String a, YearMonth hotMonth, Set<String> rebuild, Map<String, Set<Integer>> refresh)
		throws IOException
	{
		Optional<DerivedState> od = state.store.loadDerived(a);
		if (!od.isPresent() || od.get().getEngineVersion() != ENGINE_VERSION)
		{
			rebuild.add(a);
			return;
		}
		DerivedState d = od.get();
		try
		{
			state.hot.seedLots(d.getLots());
			for (int[] t : EngineStateCodec.seed(state.hot, d.getEngineState()))
			{
				graph.addTie(t);
			}
		}
		catch (RuntimeException e)
		{
			log.warn("unreadable derived state, rebuilding", e);
			rebuild.add(a);
			return;
		}
		state.index.addRows(d.getIndex());
		long[] maxPos = {d.getPosition()};
		Set<Integer> tail = new HashSet<>();
		boolean[] wide = {false};
		state.store.loadHot(a, hotMonth, s -> {
			LedgerRecord r = s.getRecord();
			boolean isTail = s.getPosition() > d.getPosition();
			if (r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof AccountRecord)
			{
				graph.addChoice(new EngineState.Held(a, s));
				state.hot.restoreChoice(r);
			}
			else if (r instanceof TradeRecord || (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE))
			{
				state.hot.restoreChoice(r);
			}
			journal.noteJournaled(r, s.getItems());
			if (isTail)
			{
				if (s.getItems().length == 0 && (r instanceof DecisionRecord || r instanceof PolicyRecord))
				{
					wide[0] = true;
				}
				for (int i : s.getItems())
				{
					tail.add(i);
				}
			}
			maxPos[0] = Math.max(maxPos[0], s.getPosition());
		});
		state.lastPosition.put(a, maxPos[0]);
		if (wide[0])
		{
			rebuild.add(a);
		}
		else if (!tail.isEmpty())
		{
			refresh.put(a, tail);
		}
	}

	private void doFlush() throws IOException
	{
		assert onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		if (state.readOnly)
		{
			// the writer client saves derived state; this one rebuilds its view from the journal on open
			state.dirty.clear();
			return;
		}
		// a group shares its books: a member's sale (journaled in the seller's account only) consumes another member's
		// lots, so every account of a dirty account's scope saves its lots again, or a fresh open seeds units sold since
		Set<String> scopes = new HashSet<>();
		for (String a : state.dirty)
		{
			scopes.add(state.hot.scopeFor(a));
		}
		for (String a : state.accounts)
		{
			if (scopes.contains(state.hot.scopeFor(a)))
			{
				state.dirty.add(a);
			}
		}
		for (String a : new ArrayList<>(state.dirty))
		{
			if (state.settle != null && state.settling.contains(a))
			{
				continue; // half rebuilt: saved once its settle ends
			}
			String scope = state.hot.scopeFor(a);
			Set<String> keys = new HashSet<>();
			for (Book b : state.hot.books().values())
			{
				if (b.scope.equals(scope))
				{
					keys.add(b.key());
				}
			}
			List<DerivedState.OpenLot> lots = new ArrayList<>();
			for (DerivedState.OpenLot l : state.hot.exportLots(keys))
			{
				if (l.getAccount().equals(a))
				{
					lots.add(l);
				}
			}
			DerivedState d = DerivedState.builder().engineVersion(ENGINE_VERSION)
				.position(state.lastPosition.getOrDefault(a, 0L)).savedAt(state.now()).lots(lots).index(state.index.build(a))
				.engineState(EngineStateCodec.encode(state.hot, keys, a, graph.ties)).build();
			state.store.saveDerived(a, d);
			state.dirty.remove(a);
		}
	}

	private void doFollow(String a, List<StoredRecord> lines) throws IOException
	{
		settler.settledAll();
		if (!state.accounts.contains(a))
		{
			// an account the writer just created (an upgrade): read it whole
			state.accounts.add(a);
			rebuilds.rebuildCluster(graph.cluster(Collections.singleton(a)));
			return;
		}
		Set<Integer> tail = new TreeSet<>();
		boolean wide = false;
		long maxPos = state.lastPosition.getOrDefault(a, 0L);
		Set<Long> held = null;
		for (StoredRecord s : lines)
		{
			LedgerRecord r = s.getRecord();
			if (r instanceof HeaderRecord || r instanceof UnknownRecord)
			{
				continue;
			}
			if (r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof AccountRecord)
			{
				if (held == null)
				{
					held = new HashSet<>();
					for (EngineState.Held h : state.choices)
					{
						if (h.account.equals(a))
						{
							held.add(h.line.getPosition());
						}
					}
				}
				// a group change followed first may have rebuilt the account from disk, this line included
				if (held.add(s.getPosition()))
				{
					graph.addChoice(new EngineState.Held(a, s));
				}
				state.hot.restoreChoice(r);
				// account records (freeze cutover) and choices on no item concern the whole account
				wide |= r instanceof AccountRecord || s.getItems().length == 0;
			}
			else if (r instanceof TradeRecord || (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE))
			{
				state.hot.restoreChoice(r);
			}
			graph.noteTie(r, s.getItems());
			journal.noteJournaled(r, s.getItems());
			publisher.bumpItems(s.getItems());
			for (int i : s.getItems())
			{
				tail.add(i);
			}
			maxPos = Math.max(maxPos, s.getPosition());
		}
		state.lastPosition.put(a, maxPos);
		Set<String> accts = graph.cluster(Collections.singleton(a));
		if (wide)
		{
			rebuilds.rebuildCluster(accts);
			return;
		}
		if (tail.isEmpty())
		{
			return;
		}
		for (Set<Integer> comp : graph.components(accts, tail))
		{
			Comp c = builder.buildComponent(accts, comp);
			builder.repair(c);
			builder.reseed(c);
		}
	}

	// ------------------------------------------------------------------ legacy results (hybrid migration)
	// ================================================================== append

	private List<StoredRecord> doAppend(String account, List<? extends LedgerRecord> records, List<Long> arrivals)
		throws IOException
	{
		assert onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		settler.settled(account);
		if (!state.accounts.contains(account))
		{
			state.accounts.add(account);
		}
		List<StoredRecord> journaled = new ArrayList<>();
		List<StoredRecord> pending = new ArrayList<>();
		for (int i = 0; i < records.size(); i++)
		{
			LedgerRecord r = records.get(i);
			long at = arrivals == null ? state.now() : arrivals.get(i);
			if (ItemTags.isLegacy(r) && ItemTags.legless((TransactionRecord) r))
			{
				// a numbers-only v1 result: reports only, no lot is touched
				pending.add(StoredRecord.of(at, new int[0], r));
				state.index.add((TransactionRecord) r, 0, +1);
				continue;
			}
			if ((r instanceof TransactionRecord && !ItemTags.isLegacy(r)) || r instanceof VoidRecord)
			{
				throw new IllegalArgumentException("transactions and voids are the engine's output (except legacy results)");
			}
			if (r instanceof UnknownRecord || r instanceof HeaderRecord)
			{
				continue;
			}
			if (r instanceof SuggestionRecord)
			{
				pending.add(StoredRecord.of(at, new int[]{((SuggestionRecord) r).getItemId()}, r));
				continue;
			}
			if (r instanceof GroupRecord)
			{
				journaled.addAll(journal.flushPending(account, pending));
				journaled.addAll(state.store.appendProfile(Collections.singletonList(StoredRecord.of(at, new int[0], r))));
				Set<String> affected = graph.cluster(Collections.singleton(account));
				affected.addAll(((GroupRecord) r).getMembers());
				Set<String> before = graph.cluster(affected);
				graph.noteGroup((GroupRecord) r);
				state.hot.restoreChoice(r);
				before.addAll(graph.cluster(affected));
				rebuilds.rebuildCluster(before);
				continue;
			}
			if (r instanceof AccountRecord)
			{
				AccountRecord old = state.hot.accounts().get(((AccountRecord) r).getId());
				Long before = old == null ? null : old.getFrozenBefore();
				state.hot.restoreChoice(r);
				pending.add(StoredRecord.of(at, new int[0], r));
				AccountRecord now = state.hot.accounts().get(((AccountRecord) r).getId());
				if (!java.util.Objects.equals(before, now == null ? null : now.getFrozenBefore()))
				{
					// a new freeze cutover changes which outflows the engine matches: recalculate the accounts
					journaled.addAll(journal.flushPending(account, pending));
					rebuilds.rebuildCluster(graph.cluster(Collections.singleton(account)));
				}
				continue;
			}
			boolean recalc = r instanceof DecisionRecord || r instanceof PolicyRecord || state.hot.needsRecalculation(account, r);
			if (!recalc)
			{
				try
				{
					List<LedgerRecord> out = state.hot.apply(account, r, at);
					stats.hotCommands++;
					IndexMath.addLastCommand(state.index, state.hot);
					int[] tags = ItemTags.itemsOf(r, state.hot, null);
					pending.add(StoredRecord.of(at, tags, r));
					graph.noteTie(r, tags);
					publisher.touched(tags);
					Map<String, int[]> voided = ItemTags.voidedItems(state.hot);
					for (LedgerRecord o : out)
					{
						int[] oi = ItemTags.itemsOf(o, state.hot, voided);
						publisher.touched(oi);
						pending.add(StoredRecord.of(at, oi, o));
					}
					continue;
				}
				catch (IllegalStateException e)
				{
					if (e.getMessage() == null || !e.getMessage().startsWith(STUB_RECALC))
					{
						throw e;
					}
					// the hot path needed a recalculation after all: the component path re-seeds the touched books
				}
			}
			journaled.addAll(journal.flushPending(account, pending));
			doCommand(account, r, at, true, null);
			journaled.addAll(journal.lastJournaled);
		}
		journaled.addAll(journal.flushPending(account, pending));
		publisher.publish();
		return journaled;
	}

	// ================================================================== component path

	/**
	 * Runs one command on component ledgers. Facts and item-scoped choices run on one component; choices that concern
	 * no item (account-wide policies and rules) run on every component of the cluster.
	 */
	private Preview doCommand(String account, LedgerRecord r, long at, boolean commit, int[] hint) throws IOException
	{
		settler.settled(account);
		return doCommands(account, Collections.singletonList(r), at, commit, hint);
	}

	/**
	 * Several choices of one account applied together, in order, on each component ledger they concern: one load and
	 * replay per component, so a preview of the batch is exactly what applying it does (review M17). All or nothing
	 * (see {@link #doCommands}).
	 */
	private Preview doBatch(String account, List<? extends LedgerRecord> rs, long at, boolean commit, int[] hint)
		throws IOException
	{
		settler.settled(account);
		return doCommands(account, rs, at, commit, hint);
	}

	// ================================================================== choices made during a rebuild (W4 upgrade answer)

	/**
	 * Choices made on a rebuild's components as they are derived (the upgrade's old-stock answer, W4): asked once per
	 * rebuilt component and account, with that account's positions on the component's items (open lots and last fact,
	 * as a snapshot lists them). The choices are applied on the component's ledger right after its replay, so they cost
	 * no second read or replay of the journal. {@link #finishRebuildAnswer} journals them, or takes them back.
	 */
	public interface RebuildAnswer
	{
		/** The choices for these positions (empty for none). Ledger thread. */
		List<LedgerRecord> answer(String account, List<LedgerPosition> positions);
	}

	/**
	 * Sets the choices the next rebuilds make on their components ({@link RebuildAnswer}); end with {@link
	 * #finishRebuildAnswer}. Meant for a throwaway engine deriving an account for the first time (an upgrade). Each
	 * component's choices arrive at the time it was derived, as a commit of them then would have them.
	 */
	public CompletableFuture<Void> answerOnRebuild(RebuildAnswer a)
	{
		return run(() -> {
			settler.settledAll();
			answers.start(a);
			return null;
		});
	}

	/**
	 * Ends {@link #answerOnRebuild}. {@code keep}: journals every component's choices and what they derived (the lines a
	 * commit of the same choices on that component writes). Otherwise the components they changed are derived again from
	 * the journal, which doesn't hold them. Returns the choices journaled.
	 */
	public CompletableFuture<List<LedgerRecord>> finishRebuildAnswer(boolean keep)
	{
		return run(() -> {
			settler.settledAll();
			return answers.finish(keep);
		});
	}

	static YearMonth monthOf(long t)
	{
		return YearMonth.from(Instant.ofEpochMilli(t).atOffset(ZoneOffset.UTC));
	}

	/** Time spent on the rebuild answer since {@link #answerOnRebuild}, in ms. */
	public long rebuildAnswerMillis()
	{
		return answers.millis();
	}

	// ================================================================== prepared groups (W4 bulk answers)

	/** Longest a prepare or commit holds the ledger thread at a time before letting queued work (a trade) run. */
	static final long SLICE_NANOS = 40_000_000L;
	/** Snapshots published while a long commit runs, at least this far apart (it always publishes at its end). */
	static final long PUBLISH_EVERY_NANOS = 500_000_000L;

	/**
	 * Choices of one account on some items, previewed by {@link #prepare} and written by {@link #commit}. One bulk answer
	 * is many groups, one per engine component (items recalculated together), so groups never change each other's
	 * result. A prepared group keeps its recalculated component until it is committed or {@link #release}d: a commit
	 * then writes exactly that result, without recalculating, while nothing touched the component since.
	 */
	public static final class Group
	{
		@lombok.Getter
		private final String account;
		@lombok.Getter
		private final List<LedgerRecord> records;
		private final int[] hint;
		/** What the group does (null until prepared, or when the ledger refused it). */
		@lombok.Getter
		private Preview preview;
		/** Why the group can't be written (the ledger refused a choice, or it changed since it was checked). */
		@lombok.Getter
		private RuntimeException error;
		@lombok.Getter
		private boolean committed;
		/** How many times the group was recalculated (a commit that adopts the prepared result adds none). */
		@lombok.Getter
		private int recalculations;
		// prepared state: what a commit writes while the component is unchanged since seqAt
		private long at;
		private long seqAt;
		private Set<String> accts;
		private Set<Integer> comp;
		private int[] tag;
		private boolean wide;
		private Comp c;
		private State before;
		private State after;
		private List<LedgerRecord> out;
		private Map<String, int[]> voided;
		private long skipped;

		public Group(String account, List<? extends LedgerRecord> records, int... items)
		{
			this.account = account;
			this.records = Collections.unmodifiableList(new ArrayList<>(records));
			this.hint = items == null ? new int[0] : items.clone();
		}

		/**
		 * Only dismissals ({@code dismiss}, or op {@code none} naming no units): stored, they change nothing a ledger
		 * derives ("neutral" in {@link Ledger#applyAll}), so they are journaled without a recalculation.
		 */
		boolean neutral()
		{
			if (records.isEmpty())
			{
				return false;
			}
			for (LedgerRecord r : records)
			{
				if (!(r instanceof DecisionRecord))
				{
					return false;
				}
				DecisionRecord d = (DecisionRecord) r;
				if (!(d.getType() == DecisionType.DISMISS || d.getOp() == DecisionOp.NONE) || d.getRef() != null
					|| !d.getRefs().isEmpty())
				{
					return false;
				}
			}
			return true;
		}

		/** True while the group holds a prepared result a commit can adopt. */
		public boolean isKept()
		{
			return c != null;
		}

		/** Journal lines its component held when it was prepared (a size for batching). */
		public int lines()
		{
			return lines;
		}

		private int lines;

		/** Drops the prepared component (memory); a commit then recalculates it and checks it first. */
		public void release()
		{
			c = null;
			before = null;
			after = null;
			out = null;
			voided = null;
		}
	}

	/**
	 * Previews groups of choices (W4 bulk answers) without journaling them, each exactly as {@link #previewAll} would.
	 * The ledger thread only reads each group's journal lines, a slice of groups at a time ({@link #SLICE_NANOS}), so
	 * live trades keep their pace; the replay and the choices run on the caller's thread (inline for an inline engine).
	 * {@code keepLines}: groups keep their recalculated component for {@link #commit} (which then adopts it instead of
	 * recalculating) while the components kept hold at most that many journal lines in all (memory); 0 keeps none.
	 * Blocking: call it from a worker thread, not the ledger thread.
	 */
	public void prepare(List<Group> all, long keepLines)
	{
		// dismissals change no ledger state: nothing to recalculate (written as they are by commit)
		List<Group> groups = new ArrayList<>();
		for (Group g : all)
		{
			if (g.neutral())
			{
				g.release();
				g.error = null;
				g.preview = new Preview(new ArrayList<>(g.records), Collections.emptyList(), Collections.emptyList(), 0, 0, 0,
					Collections.emptyList(), Collections.emptyList(), Collections.singletonList(g.account), 0, 0, 0);
			}
			else
			{
				groups.add(g);
			}
		}
		long kept = 0;
		int i = 0;
		while (i < groups.size())
		{
			int from = i;
			List<GroupLines> slice = join(run(() -> gatherSlice(groups, from)));
			i += slice.size();
			for (GroupLines o : slice)
			{
				Group g = o.group;
				if (o.lines != null)
				{
					boolean keep = kept + g.lines <= keepLines;
					prepareOne(g, o.lines, keep);
					kept += keep && g.isKept() ? g.lines : 0;
				}
				else if (g.wide && g.error == null)
				{
					// a choice on no item: the account-wide path (every component of the cluster), on the ledger thread
					try
					{
						g.preview = join(run(() -> doBatch(g.account, g.records, state.now(), false, g.hint)));
						g.recalculations++;
					}
					catch (RuntimeException e)
					{
						g.error = e;
					}
				}
			}
		}
	}

	/** A group and its gathered lines (null when it has none to replay: wide, or failed). */
	private static final class GroupLines
	{
		final Group group;
		final Gathered lines;

		GroupLines(Group group, Gathered lines)
		{
			this.group = group;
			this.lines = lines;
		}
	}

	/** Ledger thread: reads the journal lines of the next groups, for about {@link #SLICE_NANOS} (at least one group). */
	private List<GroupLines> gatherSlice(List<Group> groups, int from)
	{
		assert onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		long t0 = System.nanoTime();
		List<GroupLines> out = new ArrayList<>();
		int k = from;
		while (k < groups.size() && (out.isEmpty() || System.nanoTime() - t0 < SLICE_NANOS))
		{
			List<Group> batch = new ArrayList<>();
			for (; k < groups.size() && batch.size() < GATHER_BATCH; k++)
			{
				Group g = groups.get(k);
				g.release();
				g.preview = null;
				g.error = null;
				batch.add(g);
			}
			Map<Group, List<JournalLine>> read = readTogether(batch);
			for (Group g : batch)
			{
				try
				{
					Gathered ga = g.error == null && (read.containsKey(g) || setUp(g)) ? builder.gather(g.accts, g.comp, read.get(g)) : null;
					g.lines = ga == null ? 0 : ga.lines.size();
					out.add(new GroupLines(g, ga));
				}
				catch (IOException | RuntimeException e)
				{
					g.error = e instanceof RuntimeException ? (RuntimeException) e : new UncheckedIOException((IOException) e);
					out.add(new GroupLines(g, null));
				}
			}
		}
		return out;
	}

	/** Groups whose journal lines are read in one pass over the months ({@link #readTogether}). */
	static final int GATHER_BATCH = 16;

	/**
	 * Ledger thread: the journal lines of several groups' items read together, one pass over each account's months for
	 * the whole batch (as a rebuild reads them, {@link Rebuilds#rebuildBatch}) instead of one per item: a month without an item
	 * index (the current ones) is scanned once per batch, not once per item. The groups set up here (not wide, on the
	 * same accounts as the first) map to their lines, exactly what {@link ComponentBuilder#gather} would read for each; the others are
	 * left to read their own.
	 */
	private Map<Group, List<JournalLine>> readTogether(List<Group> batch)
	{
		assert onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		Map<Group, List<JournalLine>> out = new LinkedHashMap<>();
		Set<String> accts = null;
		Map<Integer, List<Group>> byItem = new HashMap<>();
		for (Group g : batch)
		{
			try
			{
				if (!setUp(g) || (accts != null && !accts.equals(g.accts)))
				{
					continue;
				}
			}
			catch (RuntimeException e)
			{
				g.error = e;
				continue;
			}
			accts = g.accts;
			out.put(g, new ArrayList<>());
			for (int i : g.comp)
			{
				byItem.computeIfAbsent(i, x -> new ArrayList<>()).add(g);
			}
		}
		if (out.size() < 2)
		{
			// one group: nothing to share; it reads its own lines
			return Collections.emptyMap();
		}
		List<String> order = new ArrayList<>(new TreeSet<>(accts));
		try
		{
			for (int ai = 0; ai < order.size(); ai++)
			{
				String a = order.get(ai);
				int idx = ai;
				state.store.loadItems(a, byItem.keySet(), s -> {
					if (s.getRecord() instanceof HeaderRecord)
					{
						return;
					}
					Group last = null;
					for (int i : s.getItems())
					{
						for (Group g : byItem.getOrDefault(i, Collections.emptyList()))
						{
							List<JournalLine> mine = out.get(g);
							// a line of several of a group's items once (a group dedups by position anyway)
							if (g != last && (mine.isEmpty() || mine.get(mine.size() - 1).line != s))
							{
								mine.add(new JournalLine(a, idx, s));
							}
							last = g;
						}
					}
				});
			}
		}
		catch (IOException | RuntimeException e)
		{
			// each group reads its own lines (and reports its own error)
			return Collections.emptyMap();
		}
		return out;
	}

	/** Ledger thread: a group's accounts, component and arrival, found as {@link #doCommands} does. False when wide. */
	private boolean setUp(Group g)
	{
		assert onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		Set<String> accts = accountsOf(g);
		Set<Integer> items = new TreeSet<>();
		boolean anyWide = false;
		for (LedgerRecord x : g.records)
		{
			int[] its = ItemTags.itemsOf(x, state.hot, null);
			anyWide |= its.length == 0;
			for (int i : its)
			{
				items.add(i);
			}
		}
		for (int i : g.hint)
		{
			items.add(i);
		}
		g.accts = accts;
		g.wide = items.isEmpty() || (anyWide && g.hint.length == 0 && g.records.size() > 1);
		if (g.wide)
		{
			return false;
		}
		Set<Integer> u = new TreeSet<>();
		for (Set<Integer> c : graph.components(accts, items))
		{
			u.addAll(c);
		}
		g.comp = u;
		g.tag = items.stream().mapToInt(Integer::intValue).toArray();
		g.at = state.now();
		g.seqAt = state.seq;
		return true;
	}

	/** Ledger thread: the accounts a group's component spans (its account's cluster, and where it transfers to). */
	private Set<String> accountsOf(Group g)
	{
		assert onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		Set<String> accts = graph.cluster(Collections.singleton(g.account));
		for (LedgerRecord x : g.records)
		{
			if (x instanceof DecisionRecord && ((DecisionRecord) x).getToAccount() != null)
			{
				accts.add(((DecisionRecord) x).getToAccount());
				accts = graph.cluster(accts);
			}
		}
		return accts;
	}

	/** Any thread: replays a group's component, applies its choices and sums the preview, as {@link #doCommands} does. */
	private void prepareOne(Group g, Gathered ga, boolean keep)
	{
		long[] skipped = {0};
		Comp c = ComponentBuilder.replay(ga, state.opt, skipped);
		g.recalculations++;
		long t0 = System.nanoTime();
		State before = State.of(c.l);
		List<LedgerRecord> out;
		try
		{
			out = c.l.applyAll(g.account, g.records, g.at, null);
		}
		catch (RuntimeException e)
		{
			g.error = e;
			return;
		}
		Map<String, int[]> voided = ItemTags.voidedItems(c.l);
		State after = State.of(c.l);
		List<LedgerRecord> records = new ArrayList<>(g.records);
		records.addAll(out);
		List<TransactionRecord> added = new ArrayList<>();
		List<TransactionRecord> removed = new ArrayList<>();
		Map<String, Preview.LotDelta> lots = new TreeMap<>();
		long[] sums = new long[3];
		ComponentBuilder.sumEffect(before, after, out, added, removed, lots, sums);
		g.preview = new Preview(records, added, removed, sums[0], sums[1], sums[2], new ArrayList<>(lots.values()),
			new ArrayList<>(g.comp), new ArrayList<>(new TreeSet<>(g.accts)), c.loadMicros, c.replayMicros,
			(System.nanoTime() - t0) / 1000);
		g.skipped = skipped[0];
		if (keep)
		{
			g.c = c;
			g.before = before;
			g.after = after;
			g.out = out;
			g.voided = voided;
		}
	}

	/**
	 * Writes prepared groups, each one exactly as previewed, a slice of groups per ledger-thread task. A group whose
	 * component nothing touched since it was prepared is adopted as is (no recalculation); otherwise (a live trade on its
	 * items, or it wasn't kept) it is prepared again and written only when its effect is still what was previewed
	 * ({@link Preview#sameEffect}), else it gets an error and nothing of it is written. {@code verify} false: written
	 * whatever its effect is now (an undo). Groups already committed or refused are skipped. Blocking, like
	 * {@link #prepare}.
	 */
	public void commit(List<Group> groups, boolean verify)
	{
		List<Group> todo = new ArrayList<>();
		for (Group g : groups)
		{
			if (!g.committed && g.error == null && (g.preview != null || !verify))
			{
				todo.add(g);
			}
		}
		Map<Group, Preview> checked = new HashMap<>();
		for (int round = 0; !todo.isEmpty(); round++)
		{
			if (round >= 3)
			{
				// trades kept touching these components: one ledger-thread task each (check, then write)
				for (Group g : todo)
				{
					join(run(() -> {
						commitNow(g, verify ? checked.getOrDefault(g, g.preview) : null);
						publisher.publish();
						return null;
					}));
				}
				return;
			}
			List<Group> stale = new ArrayList<>();
			int i = 0;
			long[] published = {System.nanoTime(), 0};
			while (i < todo.size())
			{
				int from = i;
				List<Group> list = todo;
				i += join(run(() -> commitSlice(list, from, stale, published)));
			}
			for (Group g : stale)
			{
				checked.putIfAbsent(g, g.preview);
			}
			prepare(stale, Long.MAX_VALUE);
			todo = new ArrayList<>();
			for (Group g : stale)
			{
				if (g.error != null)
				{
					continue;
				}
				Preview was = checked.get(g);
				if (verify && was != null && !was.sameEffect(g.preview))
				{
					g.release();
					g.error = new LedgerException("changed since it was checked");
					continue;
				}
				todo.add(g);
			}
		}
	}

	/** Ledger thread: commits the next groups for about {@link #SLICE_NANOS}; returns how many it went through. */
	private int commitSlice(List<Group> todo, int from, List<Group> stale, long[] published) throws IOException
	{
		assert onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		long t0 = System.nanoTime();
		int k = from;
		boolean any = false;
		while (k < todo.size() && (k == from || System.nanoTime() - t0 < SLICE_NANOS))
		{
			Group g = todo.get(k++);
			if (g.neutral())
			{
				state.ensureWritable();
				commitNeutral(g);
				any = true;
				continue;
			}
			// stale: its items changed, or an earlier group (a transfer) linked its account to another one
			if (g.c == null || g.wide || !publisher.unchangedSince(g.seqAt, g.comp) || !accountsOf(g).equals(g.accts))
			{
				g.release();
				stale.add(g);
				continue;
			}
			state.ensureWritable();
			commitPrepared(g);
			any = true;
		}
		// a snapshot costs the size of the profile: spaced so that it stays a small part of the commit
		long now = System.nanoTime();
		if (any && (k == todo.size() || now - published[0] >= Math.max(PUBLISH_EVERY_NANOS, 4 * published[1])))
		{
			publisher.publish();
			published[0] = System.nanoTime();
			published[1] = published[0] - now;
		}
		return k - from;
	}

	/** Ledger thread: journals a prepared group and takes its component in (the commit half of {@link #doCommands}). */
	private void commitPrepared(Group g) throws IOException
	{
		assert onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		Comp c = g.c;
		builder.repair(c);
		journal.journal(g.account, ComponentBuilder.runLines(c, g.before, g.out, g.voided, g.records, g.tag, g.at));
		builder.adopt(c, g.before, g.after);
		builder.restoreChoices(g.records);
		stats.skippedChoices += g.skipped;
		g.committed = true;
		g.release();
	}

	/** Ledger thread: journals a group of dismissals (no ledger state changes: nothing to recalculate or reseed). */
	private void commitNeutral(Group g) throws IOException
	{
		assert onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		long at = state.now();
		List<StoredRecord> lines = new ArrayList<>();
		for (LedgerRecord r : g.records)
		{
			int[] its = ItemTags.itemsOf(r, state.hot, null);
			lines.add(StoredRecord.of(at, its.length > 0 ? its : g.hint, r));
		}
		journal.journal(g.account, lines);
		builder.restoreChoices(g.records);
		g.committed = true;
	}

	/** Ledger thread: the last resort of {@link #commit}, a group checked and written in one task. */
	private void commitNow(Group g, Preview expected) throws IOException
	{
		assert onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		try
		{
			state.ensureWritable();
			if (expected != null)
			{
				Preview now = doBatch(g.account, g.records, state.now(), false, g.hint);
				g.recalculations++;
				if (!expected.sameEffect(now))
				{
					g.error = new LedgerException("changed since it was checked");
					return;
				}
			}
			g.preview = doBatch(g.account, g.records, state.now(), true, g.hint);
			g.recalculations++;
			g.committed = true;
		}
		catch (RuntimeException e)
		{
			g.error = e;
		}
	}

	/** {@link CompletableFuture#join} that rethrows the command's own runtime exception. */
	static <T> T join(CompletableFuture<T> f)
	{
		try
		{
			return f.join();
		}
		catch (java.util.concurrent.CompletionException e)
		{
			if (e.getCause() instanceof RuntimeException)
			{
				throw (RuntimeException) e.getCause();
			}
			throw e;
		}
	}

	/**
	 * Runs choices (or one fact) on component ledgers.
	 * <ul>
	 *   <li>Facts and item-scoped choices: one component ledger holding all their items; the choices and what they derive
	 *   are journaled in one batch after every choice applied.</li>
	 *   <li>Choices that concern no item (account-wide policies and rules): every component of the cluster, each choice
	 *   applied to every component (an item-scoped choice of the same batch to its own component only). What each
	 *   component derives is journaled as it goes and the choices themselves last, once every component applied; if one
	 *   fails, the components already done are rebuilt without the choices (their journal gets the repair) and nothing
	 *   of the batch stays in force (review B3).</li>
	 * </ul>
	 */
	private Preview doCommands(String account, List<? extends LedgerRecord> rs, long at, boolean commit, int[] hint)
		throws IOException
	{
		assert onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		Set<String> accts = graph.cluster(Collections.singleton(account));
		Set<Integer> items = new TreeSet<>();
		List<int[]> recItems = new ArrayList<>(rs.size());
		boolean anyWide = false;
		for (LedgerRecord x : rs)
		{
			if (x instanceof DecisionRecord && ((DecisionRecord) x).getToAccount() != null)
			{
				accts.add(((DecisionRecord) x).getToAccount());
				accts = graph.cluster(accts);
			}
			int[] its = ItemTags.itemsOf(x, state.hot, null);
			recItems.add(its);
			anyWide |= its.length == 0;
			for (int i : its)
			{
				items.add(i);
			}
		}
		boolean hinted = hint != null && hint.length > 0;
		if (hinted)
		{
			for (int i : hint)
			{
				items.add(i);
			}
		}
		// wide: no item known up front (or account-wide choices mixed with item choices, without a hint)
		boolean wide = items.isEmpty() || (anyWide && !hinted && rs.size() > 1);
		List<Set<Integer>> comps;
		if (wide)
		{
			// every component may change: the next snapshot rebuilds every open lot (an item command re-seeds only its own)
			publisher.invalidatePositions();
			stats.wideCommands++;
			Set<Integer> all = graph.scanItems(accts);
			all.addAll(items);
			comps = graph.components(accts, all);
			// an item-scoped choice of the batch may tie components together
			for (int[] its : recItems)
			{
				if (its.length > 1)
				{
					comps = mergeTouching(comps, its);
				}
			}
		}
		else
		{
			// one ledger: the choice itself may tie items that were separate so far
			Set<Integer> u = new TreeSet<>();
			for (Set<Integer> c : graph.components(accts, items))
			{
				u.addAll(c);
			}
			comps = Collections.singletonList(u);
		}
		int[] tag = wide ? new int[0] : items.stream().mapToInt(Integer::intValue).toArray();
		List<StoredRecord> journaled = new ArrayList<>();
		List<LedgerRecord> records = new ArrayList<>();
		List<TransactionRecord> added = new ArrayList<>();
		List<TransactionRecord> removed = new ArrayList<>();
		Map<String, Preview.LotDelta> lots = new TreeMap<>();
		long profit = 0, uq = 0, uv = 0, load = 0, replay = 0, apply = 0;
		Set<Integer> allItems = new TreeSet<>();
		// wide commit: the choice lines (tags known once a component resolved them), journaled after every component
		StoredRecord[] choiceLines = new StoredRecord[rs.size()];
		List<Set<Integer>> done = new ArrayList<>();
		Map<String, Long> merchStart = commit && wide ? new HashMap<>(state.hot.merchProgress()) : null;
		boolean[] listed = new boolean[rs.size()];
		try
		{
			for (Set<Integer> comp : comps)
			{
				allItems.addAll(comp);
				Comp c = builder.buildComponent(accts, comp);
				load += c.loadMicros;
				replay += c.replayMicros;
				if (commit)
				{
					builder.repair(c);
				}
				long t0 = System.nanoTime();
				State before = State.of(c.l);
				List<LedgerRecord> mine = new ArrayList<>(rs.size());
				for (int k = 0; k < rs.size(); k++)
				{
					if (wide && recItems.get(k).length > 0 && !intersects(comp, recItems.get(k)))
					{
						continue; // an item choice of a wide batch: its own component only
					}
					mine.add(rs.get(k));
				}
				// the batch's choices in order, as one command: decisions that can share a recalculation share it
				List<LedgerRecord> out = c.l.applyAll(account, mine, at, null);
				// items of every transaction the batch voided, including one an earlier record of the same batch created: a
				// void journaled without its items is invisible to per-item loads
				Map<String, int[]> voided = ItemTags.voidedItems(c.l);
				for (int k = 0; k < rs.size(); k++)
				{
					LedgerRecord x = rs.get(k);
					if (listed[k] || (wide && recItems.get(k).length > 0 && !intersects(comp, recItems.get(k))))
					{
						continue;
					}
					records.add(x);
					listed[k] = true;
					if (commit && wide)
					{
						choiceLines[k] = StoredRecord.of(at, recItems.get(k).length == 0 ? new int[0] : ItemTags.itemsOf(x, c.l, null), x);
					}
				}
				State after = State.of(c.l);
				apply += (System.nanoTime() - t0) / 1000;
				records.addAll(out);
				long[] sums = {profit, uq, uv};
				ComponentBuilder.sumEffect(before, after, out, added, removed, lots, sums);
				profit = sums[0];
				uq = sums[1];
				uv = sums[2];
				if (commit)
				{
					journaled.addAll(journal.journal(account, ComponentBuilder.runLines(c, before, out, voided, wide ? null : rs, tag, at)));
					builder.adopt(c, before, after);
					done.add(comp);
				}
			}
			if (commit && wide)
			{
				List<StoredRecord> lines = new ArrayList<>();
				for (int k = 0; k < rs.size(); k++)
				{
					lines.add(choiceLines[k] != null ? choiceLines[k]
						: StoredRecord.of(at, recItems.get(k).length == 0 ? new int[0] : recItems.get(k), rs.get(k)));
				}
				journaled.addAll(journal.journal(account, lines));
			}
		}
		catch (RuntimeException | IOException e)
		{
			if (commit && wide && !done.isEmpty())
			{
				rollback(accts, done, merchStart);
			}
			throw e;
		}
		if (commit)
		{
			builder.restoreChoices(rs);
			journal.lastJournaled = journaled;
		}
		return new Preview(records, added, removed, profit, uq, uv, new ArrayList<>(lots.values()),
			new ArrayList<>(allItems), new ArrayList<>(new TreeSet<>(accts)), load, replay, apply);
	}

	/**
	 * Undoes the components a failed wide command already journaled: the choices aren't journaled, so rebuilding those
	 * components from the journal re-derives what was in force before (the difference is journaled as a repair).
	 */
	private void rollback(Set<String> accts, List<Set<Integer>> done, Map<String, Long> merchStart)
	{
		for (Set<Integer> comp : done)
		{
			try
			{
				Comp c = builder.buildComponent(accts, comp);
				builder.repair(c);
				builder.reseed(c);
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("rolling back a failed account-wide choice failed for items {}; rebuild the account", comp, e);
			}
		}
		if (merchStart != null)
		{
			for (Map.Entry<String, Long> e : merchStart.entrySet())
			{
				state.hot.seedMerchProgress(e.getKey(), e.getValue());
			}
		}
	}

	private static boolean intersects(Set<Integer> comp, int[] its)
	{
		for (int i : its)
		{
			if (comp.contains(i))
			{
				return true;
			}
		}
		return false;
	}

	/** Components with the ones holding any of {@code its} merged into one. */
	private static List<Set<Integer>> mergeTouching(List<Set<Integer>> comps, int[] its)
	{
		List<Set<Integer>> out = new ArrayList<>();
		Set<Integer> merged = null;
		for (Set<Integer> c : comps)
		{
			if (intersects(c, its))
			{
				if (merged == null)
				{
					merged = new TreeSet<>(c);
					out.add(merged);
				}
				else
				{
					merged.addAll(c);
				}
			}
			else
			{
				out.add(c);
			}
		}
		return out;
	}

	// ================================================================== components

	// ================================================================== item tags

	// ================================================================== test hooks

	/** Hot ledger (tests: invariants, memory). Ledger thread only. */
	Ledger hotLedger()
	{
		return state.hot;
	}

	/** Index rows of an account (tests). */
	List<DerivedState.MonthItemTotals> indexRows(String account)
	{
		return state.index.build(account);
	}
}
