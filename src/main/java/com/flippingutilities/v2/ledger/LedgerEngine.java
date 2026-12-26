package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.ledger.ComponentBuilder.Comp;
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
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Refs;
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
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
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
 *   {@code lots.json.gz}), book watermarks, running trades, every choice, and the hot window's transactions as records.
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
 *
 * <h3>Parts</h3>
 * This class is the facade: the public API, the ledger thread ({@link #submit}) and the blocking halves of
 * {@link #prepare} / {@link #commit}. The work is done by its parts (package-private, ledger thread):
 * {@link EngineState} (shared state), {@link ItemTags} (items of a record), {@link ComponentGraph} (ties, clusters,
 * components), {@link SyncRoles} (sync v2 writer and follower accounts), {@link SnapshotPublisher} (snapshots and the
 * hot window), {@link PeriodReports} ({@link #totals}), {@link Journal} (journal writes), {@link ComponentBuilder}
 * (gather, replay, repair, reseed), {@link RebuildAnswers} ({@link #answerOnRebuild}), {@link Rebuilds} (whole-cluster
 * rebuilds), {@link RemoteSettler} ({@link #settleRemote}), {@link EngineCommands} (appends and component commands),
 * {@link PreparedGroups} (W4 bulk answers) and {@link EngineLoader} (open, flush, follow).
 */
@Slf4j
public final class LedgerEngine implements AutoCloseable
{
	/** Bump when derived state written by an older engine must be rebuilt. 2: repairs write the lots recipes make. 4: the months count each sale once.
	 * 5: results depend on the last version of every record. 7: the stock of an account whose file was copied to another one. 8: a recipe that
	 * makes some units of a sale only takes the purchases of those. */
	public static final int ENGINE_VERSION = 8;

	static final String STUB_RECALC = "recalculation on a book seeded";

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

	/**
	 * Asked on the ledger thread before a command journals while the engine is read-only: returns once this client may
	 * write (after {@link #setReadOnly}{@code (false)}), or throws why it can't.
	 */
	public interface WriteGate
	{
		void acquire() throws IOException;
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
	final RemoteSettler settler;
	private final EngineCommands commands;
	private final PreparedGroups prepared;
	private final EngineLoader loader;
	public final Stats stats;

	public LedgerEngine(LedgerStore store, Options options)
	{
		state = new EngineState(store, options);
		stats = state.stats;
		graph = new ComponentGraph(state);
		sync = new SyncRoles(state, graph);
		publisher = new SnapshotPublisher(state);
		reports = new PeriodReports(state, graph, publisher);
		journal = new Journal(state, sync, graph, publisher);
		builder = new ComponentBuilder(state, sync, graph, publisher, journal);
		answers = new RebuildAnswers(state, builder, publisher, journal);
		rebuilds = new Rebuilds(state, graph, builder, journal, publisher, answers);
		settler = new RemoteSettler(state, sync, graph, publisher, journal, builder, answers, rebuilds);
		commands = new EngineCommands(state, graph, builder, journal, publisher, rebuilds, settler);
		prepared = new PreparedGroups(state, graph, builder, journal, publisher, commands);
		loader = new EngineLoader(state, graph, builder, journal, publisher, rebuilds, settler, sync);
	}

	// ================================================================== public API

	public LedgerSnapshot snapshot()
	{
		return state.snapshot;
	}

	/** The account's orders by GE slot as last journaled, whoever recorded them: finished ones too, of the months in memory. */
	public List<TradeRecord> slotTrades(String account)
	{
		List<TradeRecord> out = new ArrayList<>();
		for (TradeRecord t : state.hot.trades().values())
		{
			if (!t.isDeleted() && t.getSlot() != null && t.getSlot() >= 0 && account.equals(t.getAccount()))
			{
				out.add(t);
			}
		}
		return out;
	}

	/** {@link #slotTrades}, with what was deleted since. Ledger thread. */
	public List<TradeRecord> everInSlots(String account)
	{
		List<TradeRecord> out = new ArrayList<>();
		for (TradeRecord t : state.hot.trades().values())
		{
			if (t.getSlot() != null && t.getSlot() >= 0 && account.equals(t.getAccount()))
			{
				out.add(t);
			}
		}
		return out;
	}

	/** The orders seen in a slot of an account at some time, as journaled then. */
	public CompletableFuture<List<TradeRecord>> inSlot(String account, int slot, long from, long to)
	{
		return run(() ->
		{
			if (from >= state.hotStart)
			{
				return everInSlots(account).stream().filter(t -> t.getSlot() == slot).collect(java.util.stream.Collectors.toList());
			}
			List<TradeRecord> out = new ArrayList<>();
			state.store.loadMonths(account, YearMonth.from(Instant.ofEpochMilli(from).atOffset(ZoneOffset.UTC)),
				YearMonth.from(Instant.ofEpochMilli(to).atOffset(ZoneOffset.UTC)), s ->
				{
					TradeRecord t = s.getRecord() instanceof TradeRecord ? (TradeRecord) s.getRecord() : null;
					if (t != null && t.getSlot() != null && t.getSlot() == slot)
					{
						out.add(t);
					}
				});
			return out;
		});
	}

	/** A trade as last journaled, or null: none, or it closed before {@link #hotStart}. Ledger thread. */
	public TradeRecord hotTrade(String id)
	{
		return state.hot.trades().get(id);
	}

	/** The items with trades that are copies ({@link TradeRecord#copyOf}), or are said to be one in answer to a question. Ledger thread. */
	public Set<Integer> itemsWithCopies(String account)
	{
		Set<Integer> out = new TreeSet<>();
		for (TradeRecord t : state.hot.trades().values())
		{
			if (t.copyOf() != null && account.equals(t.getAccount()))
			{
				out.add(t.getItemId());
			}
		}
		for (EngineState.Held h : state.latestChoices.values())
		{
			DecisionRecord d = h.line.getRecord() instanceof DecisionRecord ? (DecisionRecord) h.line.getRecord() : null;
			if (d != null && d.getOp() == DecisionOp.DELETE_TRADE && d.getKey() != null && d.getItemId() != null && account.equals(d.getAccount()))
			{
				out.add(d.getItemId());
			}
		}
		return out;
	}

	/** What the player said to have still of an account's old stock ({@link Edits#isStillHeld}), each note as it was changed last. Ledger thread. */
	public List<LedgerRecord> stillHeld(String account)
	{
		List<LedgerRecord> out = new ArrayList<>();
		for (EngineState.Held h : state.latestChoices.values())
		{
			if (account.equals(h.account) && Edits.isStillHeld(h.line.getRecord()))
			{
				out.add(h.line.getRecord());
			}
		}
		return out;
	}

	/** From when on trades and transactions are in memory (the start of last month, at the last open). Ledger thread. */
	public long hotStart()
	{
		return state.hotStart;
	}

	/** See {@link EngineState#readOnly}. Ledger thread, or before the engine opens. */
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

	/**
	 * {@link #setSyncWriter} on, but what waited for a writer is left to the next {@link #settleRemote}, which works in slices: a
	 * first sign-in can have a whole history waiting.
	 */
	public CompletableFuture<Void> startSyncWriter(String account)
	{
		return run(() -> {
			settler.settled(account);
			sync.syncWriters.add(account);
			Set<String> accts = graph.cluster(Collections.singleton(account));
			if (state.readOnly || !state.accounts.contains(account))
			{
				return null;
			}
			accts.removeIf(a -> !sync.writesResults(a));
			for (String a : accts)
			{
				if (sync.waitingWide.remove(a))
				{
					sync.remoteWide.add(a);
				}
				Set<Integer> items = sync.waitingItems.remove(a);
				if (items != null)
				{
					sync.remoteTail.computeIfAbsent(a, k -> new TreeSet<>()).addAll(items);
				}
				sync.waitingAccounts.remove(a);
			}
			return null;
		});
	}

	/** {@link #reloadItems}, left to the next {@link #settleRemote}, which works in slices. */
	public CompletableFuture<Void> reloadLater(String account, Collection<Integer> items, boolean wide)
	{
		return run(() -> {
			settler.settled(account);
			if (wide)
			{
				sync.remoteWide.add(account);
			}
			else
			{
				sync.remoteTail.computeIfAbsent(account, k -> new TreeSet<>()).addAll(items);
			}
			return null;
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
	 * from then on ({@link Journal#journal}). Off: every account follows again.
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

	/** Which of two lines of the same lot the engine goes by: whether the second ({@link ComponentBuilder#newerLot}). Any thread. */
	public static boolean newerLot(long aArrived, long aPosition, long bArrived, long bPosition)
	{
		return ComponentBuilder.newerLot(aArrived, aPosition, bArrived, bPosition);
	}

	/** Which of these choices were taken back. */
	public CompletableFuture<Set<String>> undone(Set<String> ids)
	{
		return run(() -> {
			Set<String> out = new HashSet<>();
			for (String id : ids)
			{
				EngineState.Held h = state.latestChoices.get(id);
				if (h != null && h.line.getRecord() instanceof DecisionRecord && !((DecisionRecord) h.line.getRecord()).isActive())
				{
					out.add(id);
				}
			}
			return out;
		});
	}

	/** Results of an account made here that aren't in its journal: they wait for its writer, or for this PC to become it. */
	public CompletableFuture<Void> waitForWriter(String account, int[] items)
	{
		return run(() -> {
			sync.resultsWait(account, items);
			return null;
		});
	}

	/** Follower accounts whose automatic work waits for a writer (sync v2 asks for their lease). Any thread. */
	public Set<String> waitingForWriter()
	{
		return new TreeSet<>(sync.waitingAccounts);
	}

	/**
	 * What waits for a writer of this account is this PC's own, not only what the site sent: its history was made anew here, with
	 * trades and choices the site may not have yet. This PC asks for the lease, also when nobody plays the account; what the site
	 * has too stops waiting once it is pulled.
	 */
	public CompletableFuture<Void> askForWriter(String account)
	{
		return run(() -> {
			settler.settled(account);
			if (!sync.writes(account))
			{
				if (!sync.waitingItems.containsKey(account))
				{
					// it has no result: perhaps because the player deleted what the site's results are about
					sync.waitingWide.add(account);
				}
				sync.waitingAccounts.add(account);
			}
			return null;
		});
	}

	/**
	 * Whether results of the account that end are written by this PC. If not, these items wait for the leases that miss: its own, or that of
	 * an account it shares units with. Ledger thread.
	 */
	public boolean writesResults(String account, int[] items)
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		boolean writes = sync.writesResults(account);
		if (!writes)
		{
			sync.resultsWait(account, items, true);
		}
		return writes;
	}

	/** Recalculates and repairs what waited for a writer in the account's cluster, of the accounts whose results this PC writes. */
	private List<StoredRecord> settleWaiting(String account) throws IOException
	{
		if (state.readOnly || !state.accounts.contains(account))
		{
			return Collections.emptyList();
		}
		Set<String> accts = graph.cluster(Collections.singleton(account));
		Set<String> written = new TreeSet<>(accts);
		written.removeIf(a -> !sync.writesResults(a));
		boolean wide = false;
		Set<Integer> items = new TreeSet<>();
		for (String a : written)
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
			for (String a : written)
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
			loader.doFollow(account, lines);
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
					loader.doFollow(e.getKey(), e.getValue());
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
					state.hot.restoreChoice(g, s.getArrivedAt());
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
			return commands.doAppend(account, records, arrivals);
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
		return run(loader::doOpen);
	}

	/**
	 * Journals facts (and choices) of an account in order and applies them. Returns the journaled lines (each input
	 * followed by what the engine derived from it).
	 */
	public CompletableFuture<List<StoredRecord>> append(String account, List<? extends LedgerRecord> records)
	{
		return run(() -> {
			state.ensureWritable();
			return commands.doAppend(account, records, null);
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

	/**
	 * What the player chose in a history of the account that was made anew since: journaled as it was, each line with its time and its
	 * items, and applied by one recalculation of those. The order of the choices, and so their results, stays the same.
	 *
	 * @return the choices that don't fit the new history: id -> why. They stay in the journal, without effect
	 */
	public CompletableFuture<Map<String, String>> carryChoices(String account, List<StoredRecord> choices)
	{
		return run(() -> {
			settler.settledAll();
			state.refused = new LinkedHashMap<>();
			try
			{
				join(append(account, choices, false));
				join(settleRemote());
				Set<Integer> items = new HashSet<>();
				choices.forEach(c -> java.util.Arrays.stream(c.getItems()).forEach(items::add));
				sync.askForWriter(account, items);
				return state.refused;
			}
			finally
			{
				state.refused = null;
			}
		});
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
					state.hot.restoreChoice(r, s.getArrivedAt());
					// account records (freeze cutover) and choices on no item concern the whole account
					if (r instanceof AccountRecord || s.getItems().length == 0)
					{
						sync.remoteWide.add(account);
					}
				}
				else if (r instanceof TradeRecord || (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE))
				{
					state.hot.restoreChoice(r, s.getArrivedAt());
				}
				else if (ItemTags.isLegacy(r) && ItemTags.legless((TransactionRecord) r))
				{
					// a numbers-only v1 result: reports only, no lot is touched
					state.index.add((TransactionRecord) r, 0, +1);
				}
				graph.noteTie(r, s.getItems());
				boolean fact = remote && !SyncRoles.derived(r) && !(r instanceof TransactionRecord);
				for (int i : s.getItems())
				{
					tail.add(i);
					if (fact)
					{
						sync.pulledFacts.add(i);
					}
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
		return run(() -> commands.doCommand(account, choice, state.now(), false, items));
	}

	/** Applies and journals a choice; the returned preview is what it did. Fails with {@link LedgerException}. */
	public CompletableFuture<Preview> apply(String account, LedgerRecord choice, int... items)
	{
		return run(() -> {
			state.ensureWritable();
			Preview p = commands.doCommand(account, choice, state.now(), true, items);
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
		return run(() -> commands.doBatch(account, choices, state.now(), false, items));
	}

	/**
	 * {@link #previewAll} for a caller that can wait: the journal is read a month per step of the ledger thread, and the
	 * recalculation, seconds for an item with a very long history, runs on the caller's thread. So live trades go first. When
	 * one changes the same items meanwhile it starts over, and after three times it is done in one step.
	 * Blocking: call it from a worker thread, not the ledger thread, the client thread or Swing's.
	 */
	public Preview previewInSteps(String account, List<? extends LedgerRecord> choices, int... items)
	{
		for (int round = 0; round < 3; round++)
		{
			Group g = new Group(account, choices, items);
			List<PreparedGroups.ReadStep> steps = run(() -> {
				settler.settled(account);
				return prepared.readSteps(g);
			}).join();
			if (steps == null)
			{
				break; // on no item: every component of the account
			}
			List<ComponentBuilder.JournalLine> lines = new ArrayList<>();
			boolean same = true;
			for (int i = 0; same && i < steps.size(); i++)
			{
				PreparedGroups.ReadStep s = steps.get(i);
				same = run(() -> prepared.read(g, s, lines)).join();
			}
			ComponentBuilder.Gathered all = same ? run(() -> prepared.gathered(g, lines)).join() : null;
			if (all == null)
			{
				continue;
			}
			prepared.prepareOne(g, all, false);
			if (g.error != null)
			{
				throw new CompletionException(g.error);
			}
			return g.preview;
		}
		return previewAll(account, choices, items).join();
	}

	/**
	 * Applies several choices of one account in one recalculation and one journal batch (all or nothing for choices
	 * on known items). Keep batches to items that belong together: the component ledger holds all of their history.
	 */
	public CompletableFuture<Preview> applyAll(String account, List<? extends LedgerRecord> choices, int... items)
	{
		return run(() -> {
			state.ensureWritable();
			Preview p = commands.doBatch(account, choices, state.now(), true, items);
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
			loader.doFlush();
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
				loader.openAccount(account, YearMonth.from(Instant.ofEpochMilli(state.hotStart).atOffset(ZoneOffset.UTC)), rebuild, refresh);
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

	/** Upper bound for period totals (2200-01-01): later {@code toMs} values mean "all time". */
	public static final long MAX_TOTALS_MS = 7_258_118_400_000L;

	/** Totals of {@code [fromMs, toMs)} for the given accounts (null = all), from saved transactions only. */
	public CompletableFuture<PeriodTotals> totals(long fromMs, long toMs, Set<String> accts)
	{
		return totals(Collections.singletonList(new TimeSpan(fromMs, toMs)), accts).thenApply(t -> t.get(0));
	}

	/**
	 * The totals of several spans, in their order, as of one moment: old months cut by any of them are read from disk
	 * once for all (a range and the bars of its chart).
	 */
	public CompletableFuture<List<PeriodTotals>> totals(List<TimeSpan> spans, Set<String> accts)
	{
		// "all time" callers pass Long.MAX_VALUE: clamp to a date the month math can hold (year 2200)
		List<TimeSpan> clamped = new ArrayList<>(spans.size());
		for (TimeSpan s : spans)
		{
			long from = Math.max(0, s.getFromMs());
			clamped.add(new TimeSpan(from, Math.max(from, Math.min(s.getToMs(), MAX_TOTALS_MS))));
		}
		return run(() -> {
			if (state.settle != null && !state.inSettle)
			{
				// an account being settled is left out until it is whole (its index is being rebuilt)
				Set<String> use = new TreeSet<>(accts == null ? state.accounts : accts);
				use.removeAll(state.settling);
				return reports.totals(clamped, use);
			}
			return reports.totals(clamped, accts);
		});
	}

	/**
	 * The account's sales closed from {@code fromMs} up to the hot window. Reads the month {@code fromMs} falls in from disk:
	 * keep the answer while its version is the snapshot's. Null while the account is being settled.
	 */
	public CompletableFuture<OldSales> oldSales(String account, long fromMs)
	{
		return run(() -> {
			if (state.settle != null && state.settling.contains(account))
			{
				return null;
			}
			long version = state.index.version(account, IndexMath.epochMonth(state.hotStart));
			long from = Math.max(0, fromMs);
			if (from >= state.hotStart)
			{
				return new OldSales(0, 0, 0, version, Collections.emptySet());
			}
			PeriodTotals old = reports.totals(Collections.singletonList(new TimeSpan(from, state.hotStart)),
				Collections.singleton(account)).get(0);
			PeriodTotals.Row t = old.getTotal();
			return new OldSales(t.flips(), t.getProfit(), t.getUnknownCount(), version, old.getAcross().keySet());
		});
	}

	/** {@link #salesMissingBuys}: some, all or part of them from before the hot window, where only their items are known. */
	public static final int SOME = -1;

	/** The account's record as its journal has it, or null. */
	public CompletableFuture<AccountRecord> account(String account)
	{
		return run(() -> state.hot.accounts().get(account));
	}

	/** Until when the account's sales are kept as 1.x had them, never matched and never asked about; null: it was recalculated. */
	public CompletableFuture<Long> frozenBefore(String account)
	{
		return run(() -> cutover(account));
	}

	/**
	 * How many of the account's sales since {@code fromMs} sold units without a known buy: they have no transaction for those,
	 * so no profit counts them. {@link #SOME} when there are any from before the hot window, where only the month is known: in
	 * the one {@code fromMs} falls in, they can be from just before it. From memory.
	 */
	public CompletableFuture<Integer> salesMissingBuys(String account, long fromMs)
	{
		return salesMissingBuys(account, fromMs, Long.MAX_VALUE);
	}

	/** Those from {@code fromMs} up to {@code toMs}. */
	public CompletableFuture<Integer> salesMissingBuys(String account, long fromMs, long toMs)
	{
		return salesMissingBuys(account, fromMs, toMs, (item, at) -> false);
	}

	/** @param except by item and time: sales that aren't counted */
	public CompletableFuture<Integer> salesMissingBuys(String account, long fromMs, long toMs, java.util.function.BiPredicate<Integer, Long> except)
	{
		return run(() -> {
			int first = IndexMath.epochMonth(Math.max(0, fromMs));
			int last = IndexMath.epochMonth(Math.max(0, Math.min(toMs, MAX_TOTALS_MS) - 1));
			int hot = IndexMath.epochMonth(state.hotStart);
			Set<Integer> items = new HashSet<>();
			for (Map.Entry<Long, long[]> e : state.index.rows.entrySet())
			{
				int month = IndexMath.Acc.monthOf(e.getKey());
				if (month < first || month > last || e.getValue()[IndexMath.MISSING_QTY] <= 0 || !account.equals(state.index.accountOf(e.getKey())))
				{
					continue;
				}
				if (month < hot)
				{
					return SOME;
				}
				items.add(IndexMath.Acc.itemOf(e.getKey()));
			}
			if (items.isEmpty())
			{
				return 0;
			}
			Map<String, Long> matched = new HashMap<>();
			for (TransactionRecord x : state.hotTx.values())
			{
				for (Leg out : x.getOutputs())
				{
					if (Refs.isFill(out.getRef()))
					{
						matched.merge(Refs.id(out.getRef()), out.qty(), Long::sum);
					}
				}
			}
			// older sales can be in memory too, without the transactions that pay for them
			long from = Math.max(fromMs, state.hotStart);
			int n = 0;
			for (TradeRecord t : state.hot.trades().values())
			{
				if (t.isBuy() || t.getUpdatedAt() < from || t.getUpdatedAt() >= toMs || !account.equals(t.getAccount())
					|| !items.contains(t.getItemId()) || !LastPrices.counts(t))
				{
					continue;
				}
				long paid = matched.getOrDefault(t.getId(), 0L);
				// an offer that was open when the hot window began has its first part's transactions on disk
				if ((t.getCreatedAt() < state.hotStart ? paid == 0 : paid < t.getFilledQty()) && !except.test(t.getItemId(), t.getUpdatedAt()))
				{
					n++;
				}
			}
			return n;
		});
	}

	/** Every journal line concerning an item of an account (its group), plus its active transactions. */
	public CompletableFuture<ItemHistory> itemHistory(String account, int itemId)
	{
		return run(() -> {
			settler.settled(account);
			Set<String> accounts = graph.cluster(Collections.singleton(account));
			return ItemHistories.read(state.store, accounts, graph.everLinked(accounts), itemId, this::cutover);
		});
	}

	/**
	 * The accounts whose journals may hold transactions of this one, or voids of them, itself included
	 * ({@link ComponentGraph#everLinked}). Ledger thread.
	 */
	public Set<String> journalsOf(String account)
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		return graph.everLinked(Collections.singleton(account));
	}

	/** The accounts that share their lots with this one (its group), itself included. */
	public CompletableFuture<Set<String>> sharing(String account)
	{
		return run(() -> graph.group(account));
	}

	/**
	 * The histories of several items, each what {@link #itemHistory} gives, reading every month once for all of them: for
	 * whoever goes through a whole account. It takes the first items that fit in memory together (at least one), and a month
	 * per step of the ledger thread, so live trades wait for one month at most. Waits for the result: never call it on the
	 * ledger thread's behalf or from the client thread.
	 *
	 * @return nothing when the ledger changed meanwhile, or the items turned out too large: read them one by one then
	 */
	public Map<Integer, ItemHistory> itemHistories(String account, Collection<Integer> items)
	{
		LedgerSnapshot[] at = new LedgerSnapshot[1];
		List<ItemHistories.Step> steps = new ArrayList<>();
		ItemHistories read = run(() -> {
			settler.settled(account);
			at[0] = snapshot();
			Set<String> accounts = graph.cluster(Collections.singleton(account));
			Set<String> journals = graph.everLinked(accounts);
			ItemHistories h = ItemHistories.together(state.store, accounts, journals, items);
			steps.addAll(h.steps(journals));
			return h;
		}).join();
		for (ItemHistories.Step s : steps)
		{
			// every change publishes a new snapshot: the months read so far and the next ones are of the same ledger
			boolean went = run(() -> {
				settler.settled(account);
				return snapshot() == at[0] && read.read(s);
			}).join();
			if (!went)
			{
				return Collections.emptyMap();
			}
		}
		return run(() -> read.all(this::cutover)).join();
	}

	private Long cutover(String account)
	{
		AccountRecord a = account == null ? null : state.hot.accounts().get(account);
		return a == null ? null : a.getFrozenBefore();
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
		/** The refs of the sales that stay as 1.x had them ({@link KeptSales}): without a known purchase, they aren't asked about. */
		Set<String> keptSales;
		/** All results of 1.x, also those that ended. */
		List<StoredRecord> of1x;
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
	/**
	 * Choices of one account on some items, previewed by {@link #prepare} and written by {@link #commit}. One bulk answer
	 * is many groups, one per engine component (items recalculated together), so groups never change each other's
	 * result. A prepared group keeps its recalculated component until it is committed or {@link #release}d: a commit
	 * then writes exactly that result, without recalculating, while nothing touched the component since.
	 */
	public static final class Group
	{
		@lombok.Getter
		final String account;
		@lombok.Getter
		List<LedgerRecord> records;
		final int[] hint;
		/** What the group does (null until prepared, or when the ledger refused it). */
		@lombok.Getter
		Preview preview;
		/** Why the group can't be written (the ledger refused a choice, or it changed since it was checked). */
		@lombok.Getter
		RuntimeException error;
		@lombok.Getter
		boolean committed;
		/** How many times the group was recalculated (a commit that adopts the prepared result adds none). */
		@lombok.Getter
		int recalculations;
		// prepared state: what a commit writes while the component is unchanged since seqAt
		long at;
		long seqAt;
		Set<String> accts;
		Set<Integer> comp;
		int[] tag;
		boolean wide;
		/** The component before the group's choices, and with them. */
		Comp was;
		Comp c;
		State before;
		State after;
		List<LedgerRecord> out;
		Map<String, int[]> voided;
		long skipped;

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

		int lines;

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
	 * The ledger thread only reads each group's journal lines, a slice of groups at a time ({@link PreparedGroups#SLICE_NANOS}), so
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
			List<PreparedGroups.GroupLines> slice = join(run(() -> prepared.gatherSlice(groups, from)));
			i += slice.size();
			for (PreparedGroups.GroupLines o : slice)
			{
				Group g = o.group;
				if (o.lines != null)
				{
					boolean keep = kept + g.lines <= keepLines;
					prepared.prepareOne(g, o.lines, keep);
					kept += keep && g.isKept() ? g.lines : 0;
				}
				else if (g.wide && g.error == null)
				{
					// a choice on no item: the account-wide path (every component of the cluster), on the ledger thread
					try
					{
						g.preview = join(run(() -> commands.doBatch(g.account, g.records, state.now(), false, g.hint)));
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
						prepared.commitNow(g, verify ? checked.getOrDefault(g, g.preview) : null);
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
				i += join(run(() -> prepared.commitSlice(list, from, stale, published)));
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
