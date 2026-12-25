package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.ledger.ComponentBuilder.Comp;
import com.flippingutilities.v2.ledger.ComponentBuilder.Gathered;
import com.flippingutilities.v2.ledger.ComponentBuilder.JournalLine;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.io.IOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;

/**
 * Settles pulled lines ({@link LedgerEngine#settleRemote}) in slices: a {@link SettleJob} runs as a chain of short
 * ledger-thread tasks (scan, index, batch, load, gather, replay off the thread, take in), and any command or read of
 * one of its accounts finishes it first ({@link #settled}).
 */
// logs under the engine's name, as before the split
@Slf4j(topic = "com.flippingutilities.v2.ledger.LedgerEngine")
final class RemoteSettler
{
	// Ledger thread, except settleWorker (volatile: close shuts it down) and settledHooks (added from any thread).
	private final EngineState state;
	private final SyncRoles sync;
	private final ComponentGraph graph;
	private final SnapshotPublisher publisher;
	private final Journal journal;
	private final ComponentBuilder builder;
	private final RebuildAnswers answers;
	private final Rebuilds rebuilds;

	/** Longest stretch of one settle slice on the ledger thread: a trade waits at most about this long. */
	static final long SETTLE_SLICE_NS = 40_000_000L;
	/** Lines a sliced rebuild reads per batch (sealed months: only these items' lines are read). */
	static final long SLICE_BATCH_LINES = 25_000;
	/** Components of single items from here on are read in batches: one by one, each would read every month again. */
	private static final int TAIL_BATCH_FROM = 8;
	private static final int TAIL_BATCH = 32;
	private static final int P_NEXT_WIDE = 0, P_SCAN = 1, P_INDEX = 2, P_BATCH = 3, P_NEXT_TAIL = 4, P_TAIL = 5, P_DONE = 6,
		P_LOAD = 7, P_GATHER = 8, P_WAIT = 9, P_TAKE = 10;
	/** {@link #settleStep}: the job is done, has more to do now, or waits for its replays (they queue the next slice). */
	private static final int S_DONE = 0, S_MORE = 1, S_WAIT = 2;
	/** Replays settle batches off the ledger thread (created on first use). */
	volatile java.util.concurrent.ExecutorService settleWorker;
	/** Called on the ledger thread when a settle ends (the runtime replays the trades it parked). */
	final List<Runnable> settledHooks = new CopyOnWriteArrayList<>();

	RemoteSettler(EngineState state, SyncRoles sync, ComponentGraph graph, SnapshotPublisher publisher, Journal journal,
		ComponentBuilder builder, RebuildAnswers answers, Rebuilds rebuilds)
	{
		this.state = state;
		this.sync = sync;
		this.graph = graph;
		this.publisher = publisher;
		this.journal = journal;
		this.builder = builder;
		this.answers = answers;
		this.rebuilds = rebuilds;
	}

	/**
	 * A settle of pulled lines ({@link LedgerEngine#settleRemote}) run as a chain of short ledger-thread tasks, so the live game
	 * path never waits for a whole account's recalculation (a fresh PC's pull of a large history: about 16 s in one
	 * task before). While it runs:
	 * <ul>
	 * <li>its accounts are {@link LedgerEngine#isSettling settling}: the runtime parks their trades and replays them at the end
	 * ({@link LedgerEngine#onSettled}), as during an upgrade;</li>
	 * <li>any other command or read of one of its accounts finishes it first, inline; other accounts' work runs between
	 * the slices;</li>
	 * <li>no snapshot is published (the previous one stays: no half-built book is shown) and the derived state of its
	 * accounts isn't saved; totals leave its accounts out.</li>
	 * </ul>
	 * A rebuild reads each month once to find the items and choices, indexes each month by item (so each batch of
	 * items reads only its own lines), then rebuilds the components a batch at a time: its lines read a month per
	 * slice, replayed on a worker thread ({@link ComponentBuilder#replay} reads no engine state; the ledger thread runs on meanwhile),
	 * then taken in a component per slice.
	 */
	final class SettleJob
	{
		final CompletableFuture<List<StoredRecord>> done = new CompletableFuture<>();
		final List<StoredRecord> journaled = new ArrayList<>();
		final Set<String> earlyVoids = new HashSet<>();
		final Map<Integer, Integer> counts = new HashMap<>();
		final java.util.ArrayDeque<String> wide;
		final Map<String, Set<Integer>> tail;
		final Set<String> done_ = new HashSet<>();
		/** Items with pulled trades or choices ({@link SyncRoles#changedElsewhere}). */
		final Set<Integer> facts;
		int phase;
		// a whole-cluster rebuild
		Set<String> accts;
		List<String> todo;
		int todoIdx;
		List<YearMonth> months;
		int monthIdx = -1;
		Rebuilds.ScanState scan;
		Set<Integer> items;
		List<StoredRecord> foreign;
		List<AccountMonth> index;
		List<List<Set<Integer>>> batches;
		int batchIdx;
		// the batch being rebuilt: read a month per step, replayed off the ledger thread, taken in a component per step
		List<Set<Integer>> comps;
		Set<Integer> union;
		Map<Integer, Integer> compOf;
		List<List<JournalLine>> lines;
		List<AccountMonth> loads;
		int loadIdx;
		int gatherIdx;
		List<Gathered> gathered;
		CompletableFuture<List<Comp>> replays;
		List<Comp> built;
		int takeIdx;
		final long[] skipped = {0};
		// pulled lines of single items
		java.util.Iterator<Map.Entry<String, Set<Integer>>> tailIt;
		Set<String> tailAccts;
		List<Set<Integer>> tailComps;
		int compIdx;
		/** The batches are {@link #tailComps}, not a whole cluster. */
		boolean batchedTail;

		SettleJob(Collection<String> wide, Map<String, Set<Integer>> tail, Set<Integer> facts)
		{
			this.facts = facts;
			this.wide = new java.util.ArrayDeque<>(wide);
			this.tail = tail;
		}
	}

	/** Whether lines of the account are journaled that its books don't know yet. Ledger thread. */
	boolean isWaiting(String account)
	{
		return sync.remoteWide.contains(account) || sync.remoteTail.containsKey(account);
	}

	/** Takes the pulled lines waiting to be settled into a new job, or null when there are none. Ledger thread. */
	SettleJob startSettle()
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		if (sync.remoteTail.isEmpty() && sync.remoteWide.isEmpty())
		{
			return null;
		}
		SettleJob j = new SettleJob(sync.remoteWide, new LinkedHashMap<>(sync.remoteTail), new HashSet<>(sync.pulledFacts));
		sync.pulledFacts.clear();
		sync.remoteTail.clear();
		sync.remoteWide.clear();
		for (String a : j.wide)
		{
			state.settling.addAll(graph.cluster(Collections.singleton(a)));
		}
		for (Map.Entry<String, Set<Integer>> en : j.tail.entrySet())
		{
			if (!en.getValue().isEmpty())
			{
				state.settling.addAll(graph.cluster(Collections.singleton(en.getKey())));
			}
		}
		state.settle = j;
		return j;
	}

	/** One slice of the job, then the next one is queued behind what waits (ledger thread). */
	void settleSlice(SettleJob j)
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		if (state.settle != j)
		{
			return; // finished inline meanwhile
		}
		int status;
		try
		{
			status = runSettle(j, System.nanoTime() + SETTLE_SLICE_NS);
		}
		catch (Throwable e)
		{
			endSettle(j, e);
			return;
		}
		if (status == S_MORE)
		{
			state.thread.execute(() -> settleSlice(j));
		}
		else if (status == S_DONE)
		{
			endSettle(j, null);
		}
		// S_WAIT: the replays queue the next slice when they end
	}

	/** Replays a batch's components off the ledger thread; the next slice is queued when they end. Ledger thread. */
	private void replayOff(SettleJob j, List<Gathered> gs)
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		long[] skipped = j.skipped;
		j.replays = CompletableFuture.supplyAsync(() -> replayAll(gs, state.opt, skipped), settleWorker());
		j.replays.whenComplete((r, e) -> {
			try
			{
				state.thread.execute(() -> settleSlice(j));
			}
			catch (java.util.concurrent.RejectedExecutionException closed)
			{
				j.done.completeExceptionally(closed); // the engine closed meanwhile
			}
		});
	}

	/** Replays gathered components (any thread: {@link ComponentBuilder#replay} reads no engine state). */
	private static List<Comp> replayAll(List<Gathered> gs, LedgerEngine.Options opt, long[] skipped)
	{
		List<Comp> out = new ArrayList<>(gs.size());
		for (int i = 0; i < gs.size(); i++)
		{
			out.add(ComponentBuilder.replay(gs.get(i), opt, skipped));
			gs.set(i, null);
		}
		return out;
	}

	/** Runs the replays of settles; its thread ends when idle. Ledger thread. */
	java.util.concurrent.ExecutorService settleWorker()
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		if (settleWorker == null)
		{
			java.util.concurrent.ThreadPoolExecutor w = new java.util.concurrent.ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
				new java.util.concurrent.LinkedBlockingQueue<>(), r -> {
				Thread t = new Thread(r, "flipping-settle");
				t.setDaemon(true);
				return t;
			});
			w.allowCoreThreadTimeOut(true);
			settleWorker = w;
		}
		return settleWorker;
	}

	/** Finishes the running settle now, inline (a command or read of one of its accounts). Ledger thread. */
	void finishSettle() throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		SettleJob j = state.settle;
		if (j == null)
		{
			return;
		}
		try
		{
			runSettle(j, Long.MAX_VALUE);
		}
		catch (IOException | RuntimeException | Error e)
		{
			endSettle(j, e);
			throw e;
		}
		endSettle(j, null);
	}

	/** Before work on {@code account}: a settle of its cluster finishes first. Ledger thread. */
	void settled(String account) throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		if (state.settle != null && !state.inSettle && (account == null || state.settling.contains(account)))
		{
			finishSettle();
		}
	}

	void settledAll() throws IOException
	{
		if (state.settle != null && !state.inSettle)
		{
			finishSettle();
		}
	}

	private int runSettle(SettleJob j, long deadline) throws IOException
	{
		Set<String> early = journal.earlyVoids;
		Map<Integer, Integer> counts = rebuilds.scanCounts;
		List<StoredRecord> journaled = sync.journaledSince;
		journal.earlyVoids = j.earlyVoids;
		rebuilds.scanCounts = j.counts;
		sync.journaledSince = j.journaled;
		state.inSettle = true;
		try
		{
			return settleStep(j, deadline);
		}
		finally
		{
			journal.earlyVoids = early;
			rebuilds.scanCounts = counts;
			sync.journaledSince = journaled;
			state.inSettle = false;
		}
	}

	private void endSettle(SettleJob j, Throwable e)
	{
		if (state.settle == j)
		{
			state.settle = null;
		}
		if (notWritten(e))
		{
			// the disk was full, say, while its accounts were half calculated: the next settle calculates them whole
			sync.remoteWide.addAll(state.settling);
			sync.pulledFacts.addAll(j.facts);
		}
		state.settling.clear();
		try
		{
			publisher.publish();
		}
		catch (Throwable pe)
		{
			log.warn("publish after a settle failed", pe);
		}
		for (Runnable r : settledHooks)
		{
			try
			{
				r.run();
			}
			catch (Throwable he)
			{
				log.warn("after a settle", he);
			}
		}
		if (e != null)
		{
			j.done.completeExceptionally(e);
		}
		else
		{
			j.done.complete(j.journaled);
		}
	}

	private static boolean notWritten(Throwable e)
	{
		for (Throwable c = e; c != null; c = c.getCause())
		{
			if (c instanceof IOException)
			{
				return true;
			}
		}
		return false;
	}

	/** Advances the job until the deadline; false when it is done. Ledger thread. */
	private int settleStep(SettleJob j, long deadline) throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		do
		{
			switch (j.phase)
			{
				case P_NEXT_WIDE:
				{
					String seed = j.wide.poll();
					if (seed == null)
					{
						j.tailIt = j.tail.entrySet().iterator();
						j.phase = P_NEXT_TAIL;
						break;
					}
					if (j.done_.contains(seed))
					{
						break;
					}
					publisher.invalidatePositions();
					j.accts = new LinkedHashSet<>();
					j.todo = new ArrayList<>(graph.cluster(Collections.singleton(seed)));
					j.todoIdx = 0;
					j.monthIdx = -1;
					j.items = new TreeSet<>();
					j.foreign = new ArrayList<>();
					j.counts.clear();
					rebuilds.dropAccountState(new LinkedHashSet<>(j.todo));
					j.phase = P_SCAN;
					break;
				}
				case P_SCAN:
					scanStep(j);
					break;
				case P_INDEX:
				{
					if (j.index.isEmpty())
					{
						j.phase = P_BATCH;
						break;
					}
					AccountMonth am = j.index.remove(j.index.size() - 1);
					state.store.indexMonth(am.account, am.month);
					break;
				}
				case P_BATCH:
				{
					if (j.batchIdx >= j.batches.size())
					{
						j.counts.clear();
						j.phase = j.batchedTail ? P_NEXT_TAIL : P_NEXT_WIDE;
						break;
					}
					startBatch(j, j.batches.get(j.batchIdx++));
					j.phase = P_LOAD;
					break;
				}
				case P_LOAD:
				{
					if (j.loadIdx >= j.loads.size())
					{
						j.gathered = new ArrayList<>();
						j.gatherIdx = 0;
						j.phase = P_GATHER;
						break;
					}
					loadStep(j, j.loads.get(j.loadIdx++));
					break;
				}
				case P_GATHER:
				{
					if (j.gatherIdx < j.comps.size())
					{
						int c = j.gatherIdx++;
						List<JournalLine> mine = j.lines.get(c);
						j.lines.set(c, null);
						j.gathered.add(builder.gather(j.accts, j.comps.get(c), mine));
						break;
					}
					List<Gathered> gs = j.gathered;
					j.gathered = null;
					j.lines = null;
					j.takeIdx = 0;
					if (state.thread == null || deadline == Long.MAX_VALUE)
					{
						j.built = replayAll(gs, state.opt, j.skipped);
						j.phase = P_TAKE;
						break;
					}
					replayOff(j, gs);
					j.phase = P_WAIT;
					return S_WAIT;
				}
				case P_WAIT:
				{
					j.built = LedgerEngine.join(j.replays); // done (its completion queued this slice), or a finish inline waits here
					j.replays = null;
					j.phase = P_TAKE;
					break;
				}
				case P_TAKE:
				{
					if (j.takeIdx >= j.built.size())
					{
						state.stats.skippedChoices += j.skipped[0];
						j.skipped[0] = 0;
						j.built = null;
						j.phase = P_BATCH;
						break;
					}
					Comp b = j.built.get(j.takeIdx);
					j.built.set(j.takeIdx++, null);
					builder.repair(b);
					if (j.batchedTail)
					{
						builder.reseed(b);
					}
					else
					{
						answers.takeInRebuilt(b);
					}
					break;
				}
				case P_NEXT_TAIL:
				{
					if (!j.tailIt.hasNext())
					{
						j.phase = P_DONE;
						break;
					}
					Map.Entry<String, Set<Integer>> en = j.tailIt.next();
					if (j.done_.contains(en.getKey()) || en.getValue().isEmpty())
					{
						break;
					}
					j.tailAccts = graph.cluster(Collections.singleton(en.getKey()));
					j.tailComps = graph.components(j.tailAccts, en.getValue());
					j.compIdx = 0;
					if (j.tailComps.size() < TAIL_BATCH_FROM)
					{
						j.phase = P_TAIL;
						break;
					}
					j.batchedTail = true;
					j.accts = j.tailAccts;
					j.batches = com.google.common.collect.Lists.partition(j.tailComps, TAIL_BATCH);
					j.batchIdx = 0;
					indexMonths(j);
					j.phase = P_INDEX;
					break;
				}
				case P_TAIL:
				{
					if (j.compIdx >= j.tailComps.size())
					{
						j.phase = P_NEXT_TAIL;
						break;
					}
					Comp c = builder.buildComponent(j.tailAccts, j.tailComps.get(j.compIdx++));
					builder.repair(c);
					builder.reseed(c);
					break;
				}
				default:
					return S_DONE;
			}
		}
		while (j.phase != P_DONE && System.nanoTime() < deadline);
		return j.phase != P_DONE ? S_MORE : S_DONE;
	}

	/** Sets up the rebuild of a batch of components: which months of which accounts to read. Ledger thread. */
	private void startBatch(SettleJob j, List<Set<Integer>> comps) throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		j.comps = comps;
		j.compOf = new HashMap<>();
		j.lines = new ArrayList<>();
		for (int c = 0; c < comps.size(); c++)
		{
			for (int i : comps.get(c))
			{
				j.compOf.put(i, c);
			}
			j.lines.add(new ArrayList<>());
		}
		j.union = new HashSet<>(j.compOf.keySet());
		j.loads = new ArrayList<>();
		j.loadIdx = 0;
		List<String> order = new ArrayList<>(new TreeSet<>(j.accts));
		for (int ai = 0; ai < order.size(); ai++)
		{
			List<YearMonth> months = state.store.months(order.get(ai));
			if (months == null)
			{
				j.loads.add(new AccountMonth(order.get(ai), ai, null));
				continue;
			}
			for (YearMonth m : months)
			{
				j.loads.add(new AccountMonth(order.get(ai), ai, m));
			}
		}
	}

	/** One month of one account (null: all of it, the store lists no months), with the account's cluster order. */
	private static final class AccountMonth
	{
		final String account;
		final int order;
		final YearMonth month;

		AccountMonth(String account, int order, YearMonth month)
		{
			this.account = account;
			this.order = order;
			this.month = month;
		}
	}

	/** One month of one account's lines on the batch's items (all of them when the store lists no months). */
	private void loadStep(SettleJob j, AccountMonth load) throws IOException
	{
		String a = load.account;
		int idx = load.order;
		LedgerStore.RecordSink sink = s -> {
			if (s.getRecord() instanceof HeaderRecord)
			{
				return;
			}
			int last = -1;
			for (int i : s.getItems())
			{
				Integer c = j.compOf.get(i);
				if (c != null && c != last)
				{
					j.lines.get(c).add(new JournalLine(a, idx, s));
					last = c;
				}
			}
		};
		if (load.month == null)
		{
			state.store.loadItems(a, j.union, sink);
		}
		else
		{
			state.store.loadItemsMonth(a, load.month, j.union, sink);
		}
	}

	/** One month of one account read for a whole-cluster rebuild (as {@link Rebuilds#rebuildClusterScan}). Ledger thread. */
	private void scanStep(SettleJob j) throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		if (j.todoIdx >= j.todo.size())
		{
			j.accts.addAll(j.todo);
			// choices just loaded may link more accounts (transfers)
			Set<String> more = graph.cluster(j.accts);
			more.removeAll(j.accts);
			if (!more.isEmpty())
			{
				state.settling.addAll(more);
				rebuilds.dropAccountState(more);
				j.todo = new ArrayList<>(more);
				j.todoIdx = 0;
				j.monthIdx = -1;
				return;
			}
			for (StoredRecord s : j.foreign)
			{
				if (j.accts.contains(((TransactionRecord) s.getRecord()).getAccount()))
				{
					journal.noteJournaled(s.getRecord(), s.getItems());
				}
			}
			state.stats.rebuiltAccounts += j.accts.size();
			j.done_.addAll(j.accts);
			j.batches = batches(graph.components(j.accts, j.items), j.counts, SLICE_BATCH_LINES);
			j.batchIdx = 0;
			indexMonths(j);
			j.phase = P_INDEX;
			return;
		}
		String a = j.todo.get(j.todoIdx);
		if (j.monthIdx < 0)
		{
			j.scan = new Rebuilds.ScanState(a, state.lastPosition.getOrDefault(a, 0L));
			j.months = state.store.months(a);
			j.monthIdx = 0;
			if (j.months == null)
			{
				state.store.loadAll(a, s -> rebuilds.scanLine(j.scan, s, j.items, j.foreign));
				j.months = Collections.emptyList();
			}
			return;
		}
		if (j.monthIdx >= j.months.size())
		{
			rebuilds.finishScan(j.scan);
			j.todoIdx++;
			j.monthIdx = -1;
			return;
		}
		YearMonth m = j.months.get(j.monthIdx++);
		state.store.loadMonths(a, m, m, s -> rebuilds.scanLine(j.scan, s, j.items, j.foreign));
	}

	/** Every month of the job's accounts, to be indexed by item before the batches read them. */
	private void indexMonths(SettleJob j) throws IOException
	{
		j.index = new ArrayList<>();
		for (String a : j.accts)
		{
			List<YearMonth> months = state.store.months(a);
			for (YearMonth m : months == null ? Collections.<YearMonth>emptyList() : months)
			{
				j.index.add(new AccountMonth(a, -1, m));
			}
		}
	}

	/** Components in batches of about {@code budget} journal lines (from the scan's counts per item). */
	private static List<List<Set<Integer>>> batches(List<Set<Integer>> comps, Map<Integer, Integer> counts, long budget)
	{
		List<List<Set<Integer>>> out = new ArrayList<>();
		List<Set<Integer>> batch = new ArrayList<>();
		long lines = 0;
		for (Set<Integer> comp : comps)
		{
			batch.add(comp);
			for (int i : comp)
			{
				lines += counts.getOrDefault(i, 0);
			}
			if (lines >= budget)
			{
				out.add(batch);
				batch = new ArrayList<>();
				lines = 0;
			}
		}
		if (!batch.isEmpty())
		{
			out.add(batch);
		}
		return out;
	}
}
