package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.PriceSource;
import com.flippingutilities.v2.ledger.Preview;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.Rule;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxState;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.AccountScope;
import java.io.IOException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.Getter;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

/**
 * Runs the Unresolved detectors over a {@link LedgerEngine} and applies the answers.
 * <ul>
 *   <li><b>Threading.</b> Detectors run on their own thread ({@code flipping-unresolved}), never on the ledger thread:
 *   they read the published snapshot and load one item's history at a time through {@link LedgerEngine#itemHistory}
 *   (a short task on the ledger thread, so live fills interleave between items). Readers get an immutable
 *   {@link View} (volatile swap). Answers are engine {@code apply} calls from the caller's thread (the sidebar worker).</li>
 *   <li><b>When.</b> One full pass after {@link #start} (every item with activity or holdings), then an incremental pass
 *   per published snapshot over the items whose index rows or open lots changed (coalesced).</li>
 *   <li><b>Stable keys.</b> Dismissals and answers are decisions carrying the suggestion key (records.md §12), read
 *   back from {@link LedgerSnapshot#getAnswers()}, so they survive recalculations, restarts and sync.</li>
 * </ul>
 */
@Slf4j
public final class UnresolvedService implements AutoCloseable
{
	@Value
	@Builder
	public static class Options
	{
		RecipeIndex recipes;
		@Builder.Default
		IntFunction<String> itemNames = String::valueOf;
		@Builder.Default
		Function<String, String> accountNames = a -> a;
		@Builder.Default
		PriceSource prices = PriceSource.NONE;
		/** GE buy limit per item (Investments hint), null when unknown. */
		@Builder.Default
		IntFunction<Integer> limits = i -> null;
		@Builder.Default
		ZoneId zone = ZoneId.systemDefault();
		@Builder.Default
		LongSupplier clock = System::currentTimeMillis;
		@Builder.Default
		Supplier<String> ids = () -> UUID.randomUUID().toString();
		/** When the Unresolved view was last opened (persisted by the host); the badge counts newer live suggestions. */
		@Builder.Default
		LongSupplier lastSeen = null;
		@Builder.Default
		LongConsumer saveLastSeen = null;
		/** Run scans on the caller's thread (tests, measurements). */
		@Builder.Default
		boolean inline = false;
		/** Bulk answers above this many suggestions run in the background. */
		@Builder.Default
		int backgroundBulk = 200;
		/** Where phase 1's results are kept between starts ({@link PassCache}); null: every start scans every item. */
		@Builder.Default
		PassCache.Store passCache = null;
		/** The detectors' version the pass cache is kept under ({@link Det#VERSION}; tests change it). */
		@Builder.Default
		int detectorVersion = Det.VERSION;
	}

	/** What the views read: active suggestions (dismissed ones filtered out) and how the last pass went. */
	@Value
	public static class View
	{
		public static final View EMPTY = new View(0, Collections.emptyList(), Collections.emptyMap(), false, 0, 0);
		long generation;
		/** Every open suggestion, most at stake first. */
		List<Suggestion> suggestions;
		Map<String, Suggestion> byKey;
		/** False until the first full pass has finished. */
		boolean complete;
		/** Duration of the last full pass and the items it loaded. */
		long lastFullPassMs;
		int lastFullPassItems;

		public Suggestion get(String key)
		{
			return byKey.get(key);
		}
	}

	/** What an answer wrote, for undo. */
	@Value
	public static class Applied
	{
		List<Batch> batches;
		long profitDelta;
		/** Suggestions answered (their records were written). */
		int suggestions;
		/** Suggestions the answer was asked for (bulk: some may be skipped or fail). */
		int asked;
		/** Suggestions whose answer the ledger refused at apply time (it changed since the check). */
		int failed;
		/** Suggestions the check before a bulk left out (they change each other, or would add unknown profit or a missing buy). */
		int needsLook;
		/** What the check previewed for what it kept (equals {@link #profitDelta} unless a group failed). */
		long previewed;

		public Applied(List<Batch> batches, long profitDelta, int suggestions)
		{
			this(batches, profitDelta, suggestions, suggestions, 0, 0, profitDelta);
		}

		public Applied(List<Batch> batches, long profitDelta, int suggestions, int asked, int failed, int needsLook, long previewed)
		{
			this.batches = batches;
			this.profitDelta = profitDelta;
			this.suggestions = suggestions;
			this.asked = asked;
			this.failed = failed;
			this.needsLook = needsLook;
			this.previewed = previewed;
		}

		@Value
		public static class Batch
		{
			String account;
			List<LedgerRecord> records;
			int[] items;
		}
	}

	/** Progress of a background bulk answer, for the Older view. */
	@Value
	public static class BulkProgress
	{
		String label;
		int done;
		int total;
	}

	private final LedgerEngine engine;
	private final Options opt;
	private final ExecutorService thread;
	private final ExecutorService bulkThread;
	/** Batch checks of sure guesses ahead of the click ({@link #sureBatch}): long on a large history, so off the detector thread. */
	private final ExecutorService checkThread;
	private volatile View view = View.EMPTY;
	/** The bulk answers running now, oldest first: each updates its own progress (one may run while another is checked). */
	private final List<AtomicReference<BulkProgress>> running = new java.util.concurrent.CopyOnWriteArrayList<>();
	private final AtomicLong lastSeenLocal = new AtomicLong();
	private final AtomicReference<LedgerSnapshot> pending = new AtomicReference<>();
	private final AtomicBoolean scheduled = new AtomicBoolean();
	private final java.util.function.Consumer<LedgerSnapshot> listener = this::onSnapshot;
	private final List<Runnable> viewListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
	/** Movements this session applied, for undo without reloading. */
	private final Map<String, MovementRecord> movements = new ConcurrentHashMap<>();

	// ------------------------------------------------------------------ detector-thread state
	private final Map<AccountItem, List<Suggestion>> phase1 = new HashMap<>();
	/**
	 * Items each phase-1 result read besides its own (a recipe's inputs, a potion's other doses), by account+item; no
	 * entry when unknown (a result kept in the pass cache). An incremental pass rescans the results that read a changed
	 * item ({@link #dependents}).
	 */
	private final Map<AccountItem, int[]> reads = new HashMap<>();
	/** Phase 2's long-held rows, one per account+item at most. */
	private final Map<AccountItem, Suggestion> phase2 = new TreeMap<>();
	/** When phase 2 last ran over every account+item (lots age into it, limits and prices change: see {@link #FULL_PHASE2_MS}). */
	private long phase2FullAt = Long.MIN_VALUE;
	/** Phase 1's claims, summed, as of the last phase 2 (any thread: {@link #full} rescans a stale suggestion with them). */
	private volatile Detectors.ClaimTotals lastClaims = new Detectors.ClaimTotals();
	/** Shares the strings of lean backlog rows. */
	private final Suggestion.Interner interner = new Suggestion.Interner();
	/** Full forms rebuilt lately (detail, preview, answer of a lean row), by key, valid for one ledger snapshot. */
	private final Map<String, Object[]> fullMemo = new LinkedHashMap<String, Object[]>(16, 0.75f, true)
	{
		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Object[]> e)
		{
			return size() > 16;
		}
	};
	/** How the last full pass went with the pass cache (measurements, logs). */
	@Getter
	private volatile PassStats passStats = PassStats.NONE;
	/** Items the last full pass scanned (not taken from the pass cache), on any account (tests). */
	final java.util.BitSet lastScanned = new java.util.BitSet();
	/** Shared with the Detectors built off the detector thread to get deferred records back ({@link #full}). */
	private final Map<String, Long> legacyUntil = new ConcurrentHashMap<>();
	/** Per account+item signatures as of the last pass (immutable once published: any thread may read it). */
	private volatile Map<AccountItem, Long> signatures = Collections.emptyMap();
	/** The snapshot of the last publish (a background check republishes with it). */
	private volatile LedgerSnapshot lastSnap;
	private boolean fullDone;
	/** Items a detector failed on (skipped), since start. */
	final AtomicLong scanErrors = new AtomicLong();
	/** Engine checks of sure guesses that kept them sure, and that demoted them to likely, since start. */
	final AtomicLong verifiedSure = new AtomicLong(), demotedSure = new AtomicLong();

	// ------------------------------------------------------------------ engine checks of sure guesses (lazy for the backlog)
	/** Engine checks by suggestion key; one is used while the ledger is unchanged for every item it depends on. */
	private final Map<String, Checked> checks = new ConcurrentHashMap<>();
	/** Broken-order removal previews by account, then {@link #removalId} ({@link #removal}); kept in the pass cache. */
	private final Map<String, Map<String, PassCache.Removal>> removalCache = new ConcurrentHashMap<>();
	/** Keys the background checker tried since the last pass (each unchecked guess is tried once per pass). */
	private final Set<String> tried = ConcurrentHashMap.newKeySet();
	private final AtomicBoolean checking = new AtomicBoolean();
	/** The background checker runs while a screen asked for checks in the last {@link #WATCH_NS}. */
	private volatile long watchedUntilNs;
	private volatile AccountScope watchScope = AccountScope.ALL;
	private volatile Boolean watchLive = Boolean.FALSE;
	/** Guesses checked per background task: each check is its own engine command, so live fills run in between. */
	static final int CHECK_CHUNK = 8;
	static final long WATCH_NS = 5_000_000_000L;
	private long fullMs;
	private int fullItems;
	/** Measurements: detector -> total ms, and loads. */
	final Map<String, Long> detectorCounts = new TreeMap<>();
	long producedSkipped;
	/** Item loads and their time: the detector thread, the sidebar worker, the bulk and check threads all load. */
	final LongAdder loads = new LongAdder();
	final LongAdder loadMicros = new LongAdder();
	/** Measurements: engine previews of broken-order removals (any of those threads). */
	final LongAdder removals = new LongAdder();
	final LongAdder removalMicros = new LongAdder();

	public UnresolvedService(LedgerEngine engine, Options options)
	{
		this.engine = engine;
		this.opt = options;
		this.thread = options.isInline() ? null : Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "flipping-unresolved");
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY);
			return t;
		});
		this.bulkThread = options.isInline() ? null : Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "flipping-unresolved-bulk");
			t.setDaemon(true);
			return t;
		});
		this.checkThread = options.isInline() ? null : Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "flipping-unresolved-check");
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY);
			return t;
		});
	}

	/** Starts listening to the engine and schedules the first full pass. */
	public void start()
	{
		engine.addListener(listener);
		submit(this::fullPass);
	}

	@Override
	public void close()
	{
		engine.removeListener(listener);
		if (thread != null)
		{
			thread.shutdownNow();
			bulkThread.shutdown();
			checkThread.shutdownNow();
		}
	}

	public View view()
	{
		return view;
	}

	/** Progress of the oldest bulk answer still running, or null when none is. */
	public BulkProgress getBulkProgress()
	{
		for (AtomicReference<BulkProgress> r : running)
		{
			BulkProgress p = r.get();
			if (p != null)
			{
				return p;
			}
		}
		return null;
	}

	/** A progress entry for one bulk answer (removed with {@code running.remove} when it ends). */
	private AtomicReference<BulkProgress> track(BulkProgress start)
	{
		AtomicReference<BulkProgress> r = new AtomicReference<>(start);
		running.add(r);
		return r;
	}

	/** True when a bulk answer over {@code n} suggestions runs in the background ({@link #bulkAsync}). */
	public boolean runsInBackground(int n)
	{
		return bulkThread != null && n > opt.getBackgroundBulk();
	}

	/** All-time profit per set of accounts, at a snapshot generation: {generation, profit}. */
	private final Map<Set<String>, long[]> allTime = new ConcurrentHashMap<>();

	/**
	 * All-time profit of these accounts (the yardstick of {@link Det#lossOutOfScale}), cached until the ledger changes.
	 * Reads the engine's index (tens of ms on the largest history); never call it on the ledger thread.
	 */
	public long allTimeProfit(Set<String> accounts)
	{
		long gen = engine.snapshot().getGeneration();
		long[] c = allTime.get(accounts);
		if (c != null && c[0] == gen)
		{
			return c[1];
		}
		long p = engine.totals(0, Long.MAX_VALUE, accounts).join().getTotal().getProfit();
		if (allTime.size() > 16)
		{
			allTime.clear();
		}
		allTime.put(new HashSet<>(accounts), new long[]{gen, p});
		return p;
	}

	/** Called (on the detector thread) whenever the view changes. */
	public void addViewListener(Runnable r)
	{
		viewListeners.add(r);
	}

	public long version()
	{
		return view.getGeneration() * 31 + engine.snapshot().getGeneration();
	}

	private void submit(Runnable r)
	{
		Runnable safe = () -> {
			try
			{
				r.run();
			}
			catch (RuntimeException e)
			{
				log.warn("unresolved detectors failed", e);
			}
		};
		if (thread == null)
		{
			safe.run();
		}
		else
		{
			thread.execute(safe);
		}
	}

	// ================================================================== scans

	/** How a full pass went: items, how many came from the pass cache, loads, time. */
	@Value
	public static class PassStats
	{
		public static final PassStats NONE = new PassStats(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, null);
		long ms;
		int items;
		/** Account+items whose phase-1 result came from the pass cache. */
		int cached;
		int scanned;
		long loads;
		long loadMs;
		/** Engine previews of broken-order removals (each rebuilds the item's component on the ledger thread). */
		long removals;
		long removalMs;
		/** Reading the cache files and the journal tails, and writing the cache. */
		long cacheReadMs;
		long cacheWriteMs;
		/** Why the cache wasn't used at all (null when it was, or when there is none). */
		String cacheMiss;
	}

	/** Runs a full pass now (on the caller's thread): every item with activity or holdings on every account. */
	public void fullPass()
	{
		long t0 = System.nanoTime();
		long loads0 = loads.sum(), loadMicros0 = loadMicros.sum(), removals0 = removals.sum(), removalMicros0 = removalMicros.sum();
		CacheRun run = opt.getPassCache() == null ? null : openCache(opt.getPassCache());
		long readNs = System.nanoTime() - t0;
		// with a cache, every line the journal tails counted as seen is in the snapshot the pass reads
		LedgerSnapshot snap = run == null ? engine.snapshot() : afterPending();
		Map<String, Set<Integer>> items = allItems(snap);
		PassCache.Lookups lookups = run == null ? null : new PassCache.Lookups();
		Detectors d = detectors(snap, lookups, run == null ? opt.getClock().getAsLong() : run.now);
		phase1.clear();
		reads.clear();
		interner.clear();
		synchronized (fullMemo)
		{
			fullMemo.clear();
		}
		int n = 0, cached = 0;
		lastScanned.clear();
		Map<String, List<PassCache.Entry>> keep = run == null ? null : new TreeMap<>();
		for (Map.Entry<String, Set<Integer>> e : items.entrySet())
		{
			String account = e.getKey();
			for (int item : e.getValue())
			{
				AccountItem ai = AccountItem.of(account, item);
				List<Suggestion> found = null;
				PassCache.Entry kept = run == null ? null : run.valid(account, item, snap);
				if (kept != null)
				{
					found = kept.rows;
					kept.legacy.forEach((a, t) -> legacyUntil.merge(a, t, Math::max));
					cached++;
				}
				else
				{
					if (lookups != null)
					{
						lookups.clear();
					}
					long errors = scanErrors.get();
					lastScanned.set(item);
					List<Suggestion> raw = scan(d, snap, account, item);
					found = compact(raw);
					if (errors == scanErrors.get())
					{
						reads.put(ai, d.reads(item));
					}
					if (run != null && errors == scanErrors.get() && cacheable(raw))
					{
						kept = new PassCache.Entry(item, run.signature(snap, item), lookups.copy(),
							lookups.digest(opt.getItemNames(), opt.getAccountNames(), splitPrices(), run.now), new TreeMap<>(d.scanLegacy), found);
					}
				}
				if (kept != null)
				{
					keep.computeIfAbsent(account, k -> new ArrayList<>()).add(kept);
				}
				phase1.put(ai, found);
				n++;
			}
		}
		Set<String> keys = new HashSet<>();
		phase1.values().forEach(l -> l.forEach(s -> keys.add(checkId(s))));
		checks.keySet().retainAll(keys);
		Set<String> removalIds = new HashSet<>();
		phase1.values().forEach(l -> l.forEach(s -> removalIds.add(removalId(s))));
		removalCache.values().forEach(m -> m.keySet().retainAll(removalIds));
		long writeNs = 0;
		if (run != null)
		{
			long w0 = System.nanoTime();
			run.write(keep, items.keySet());
			writeNs = System.nanoTime() - w0;
		}
		signatures = signatures(snap);
		phase2(d, null);
		fullDone = true;
		fullMs = (System.nanoTime() - t0) / 1_000_000;
		fullItems = n;
		passStats = new PassStats(fullMs, n, cached, n - cached, loads.sum() - loads0, (loadMicros.sum() - loadMicros0) / 1000,
			removals.sum() - removals0, (removalMicros.sum() - removalMicros0) / 1000, readNs / 1_000_000,
			writeNs / 1_000_000, run == null ? null : run.miss);
		if (run != null)
		{
			log.debug("unresolved first pass: {}", passStats);
		}
		collect(d);
		publish(snap);
	}

	/** The engine's snapshot once every command queued before this call has run (and published). */
	private LedgerSnapshot afterPending()
	{
		try
		{
			engine.submit(() -> null).join();
		}
		catch (CompletionException | IllegalStateException e)
		{
			// a closed engine: the snapshot as it is
		}
		return engine.snapshot();
	}

	/** True when an item's phase-1 result may be kept between starts: pre-2.0 rows only, and no broken-order row. */
	static boolean cacheable(List<Suggestion> raw)
	{
		for (Suggestion s : raw)
		{
			if (s.isLive() || Det.BROKEN.equals(s.getDetector()))
			{
				return false;
			}
		}
		return true;
	}

	// ================================================================== the pass cache

	/** One full pass's use of the {@link PassCache}: the files read, what arrived since, and the write after the pass. */
	private final class CacheRun
	{
		final PassCache.Store store;
		final List<String> accounts;
		final long global;
		final Map<String, Map<Integer, PassCache.Entry>> entries = new HashMap<>();
		final Map<String, Map<String, PassCache.Removal>> removals = new HashMap<>();
		final Map<String, PassCache.Check> checks = new HashMap<>();
		final long now = opt.getClock().getAsLong();
		PassCache.Changes changes;
		/** Why nothing kept was used (null when the files were used). */
		String miss;

		CacheRun(PassCache.Store store, List<String> accounts, long global)
		{
			this.store = store;
			this.accounts = accounts;
			this.global = global;
		}

		/** A kept result for this account+item still valid against {@code snap}, or null. */
		PassCache.Entry valid(String account, int item, LedgerSnapshot snap)
		{
			Map<Integer, PassCache.Entry> m = entries.get(account);
			PassCache.Entry e = m == null ? null : m.remove(item);
			if (e == null || changes.everything || changed(item) || e.signature != signature(snap, item))
			{
				return null;
			}
			return e.lookupDigest == e.lookups.digest(opt.getItemNames(), opt.getAccountNames(), splitPrices(), now) ? e : null;
		}

		private boolean changed(int item)
		{
			if (changes.items.contains(item))
			{
				return true;
			}
			if (opt.getRecipes() != null)
			{
				for (int in : opt.getRecipes().inputsOf(item))
				{
					if (changes.items.contains(in))
					{
						return true;
					}
				}
			}
			return false;
		}

		/** The item's state on every account in the snapshot, and its recipe inputs': what phase 1 read of it. */
		long signature(LedgerSnapshot snap, int item)
		{
			long h = itemSignature(snap, item, PassCache.mix(17, item));
			if (opt.getRecipes() != null)
			{
				List<Integer> ins = opt.getRecipes().inputsOf(item);
				Collections.sort(ins);
				for (int in : ins)
				{
					h = itemSignature(snap, in, PassCache.mix(h, in));
				}
			}
			return h;
		}

		private long itemSignature(LedgerSnapshot snap, int item, long h)
		{
			for (String a : accounts)
			{
				Long v = UnresolvedService.signature(snap, a, item);
				h = PassCache.mix(h, v == null ? 0x5bd1e995L : v);
			}
			return h;
		}

		/** The cached checks of the account's suggestions in phase 1. */
		private Map<String, PassCache.Check> checksOf(String account)
		{
			Map<String, PassCache.Check> out = new TreeMap<>();
			phase1.forEach((k, rows) ->
			{
				if (k.getAccount().equals(account))
				{
					for (Suggestion s : rows)
					{
						String id = checkId(s);
						Checked c = UnresolvedService.this.checks.get(id);
						if (c != null)
						{
							out.put(id, c.toCache());
						}
					}
				}
			});
			return out;
		}

		/** Writes every account's file (writer only), with the tails read before the pass. */
		void write(Map<String, List<PassCache.Entry>> keep, Set<String> scanned)
		{
			if (!store.writer() || changes == null || !accounts.containsAll(scanned))
			{
				return;
			}
			for (String a : accounts)
			{
				PassCache.Tail tail = changes.tails.get(a);
				if (tail == null)
				{
					continue;
				}
				try
				{
					store.write(a, PassCache.encode(global, tail, keep.getOrDefault(a, Collections.emptyList()),
						new TreeMap<>(removalCache.getOrDefault(a, Collections.emptyMap())), checksOf(a)));
				}
				catch (IOException | RuntimeException e)
				{
					log.debug("unresolved: couldn't save the pass cache of {}: {}", a, e.toString());
					return;
				}
			}
		}
	}

	/**
	 * Reads the pass cache files and what arrived in the journals since they were written, before the pass's snapshot.
	 * Every account needs its file under the same {@link #globalSignature}, or nothing kept is used (the tails of all
	 * accounts bound what changed since).
	 */
	private CacheRun openCache(PassCache.Store store)
	{
		LedgerSnapshot before = engine.snapshot();
		List<String> accounts = new ArrayList<>(allItems(before).keySet());
		CacheRun run;
		try
		{
			run = new CacheRun(store, accounts, globalSignature(accounts, PassCache.profileDigest(store.journal())));
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("unresolved: pass cache unusable: {}", e.toString());
			return null;
		}
		Map<String, PassCache.Tail> since = new HashMap<>();
		for (String a : accounts)
		{
			try
			{
				byte[] b = store.read(a);
				PassCache.Loaded l = b == null ? null : PassCache.decode(b, interner);
				if (l == null || l.global != run.global)
				{
					run.miss = b == null ? "no cache file for an account" : l == null ? "unreadable cache file" : "cache made under other settings";
					break;
				}
				since.put(a, l.tail);
				run.entries.put(a, l.entries);
				run.removals.put(a, l.removals);
				run.checks.putAll(l.checks);
			}
			catch (IOException | RuntimeException e)
			{
				run.miss = "unreadable cache file (" + e.getClass().getSimpleName() + ")";
				break;
			}
		}
		if (run.miss != null)
		{
			since.clear();
			run.entries.clear();
		}
		else
		{
			run.removals.forEach((a, m) -> removalCache.computeIfAbsent(a, k -> new ConcurrentHashMap<>()).putAll(m));
			run.checks.forEach((id, c) -> checks.putIfAbsent(id, new Checked(c)));
		}
		try
		{
			run.changes = PassCache.changes(store.journal(), accounts, since, run.now);
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("unresolved: couldn't read the journals' tails: {}", e.toString());
			return null;
		}
		if (run.changes.everything && run.miss == null)
		{
			run.miss = "a standing rule arrived";
		}
		return run;
	}

	/** What every kept result depends on: format, detector version, catalog, accounts, groups, time zone. */
	private long globalSignature(List<String> accounts, long profileDigest)
	{
		long h = PassCache.mix(PassCache.mix(17, PassCache.FORMAT), opt.getDetectorVersion());
		h = PassCache.mix(h, opt.getRecipes() == null ? -1 : opt.getRecipes().digest());
		h = PassCache.mix(h, opt.getZone().getId());
		for (String a : accounts)
		{
			h = PassCache.mix(h, a);
		}
		return PassCache.mix(h, profileDigest);
	}

	private void collect(Detectors d)
	{
		d.counts.forEach((k, v) -> detectorCounts.merge(k, v, Long::sum));
		producedSkipped += d.producedSkipped;
	}

	private void onSnapshot(LedgerSnapshot s)
	{
		pending.set(s);
		if (scheduled.compareAndSet(false, true))
		{
			submit(() -> {
				scheduled.set(false);
				LedgerSnapshot snap = pending.getAndSet(null);
				if (snap != null && fullDone)
				{
					incremental(snap);
				}
				else if (snap != null)
				{
					publish(snap); // answers changed before the first pass finished
				}
			});
		}
	}

	/**
	 * How long incremental passes run phase 2 on the changed account+items only. Long-held rows also change with time
	 * alone (lots age past {@link Det#STALE_AGE}, limits and prices are learned), so phase 2 runs over everything again
	 * at least this often.
	 */
	static final long FULL_PHASE2_MS = Det.HOUR;
	/** Items the last incremental pass rescanned (tests). */
	volatile Set<Integer> lastIncremental = Collections.emptySet();

	/**
	 * Rescans the items whose index rows or open lots changed since the last pass, and the items whose result read one
	 * of them ({@link #dependents}), then the long-held lots of the account+items that changed or whose claims did.
	 */
	public void incremental(LedgerSnapshot snap)
	{
		Map<AccountItem, Long> now = signatures(snap);
		Set<AccountItem> dirtyPairs = new TreeSet<>();
		for (Map.Entry<AccountItem, Long> e : now.entrySet())
		{
			if (!e.getValue().equals(signatures.get(e.getKey())))
			{
				dirtyPairs.add(e.getKey());
			}
		}
		for (AccountItem k : signatures.keySet())
		{
			if (!now.containsKey(k))
			{
				dirtyPairs.add(k);
			}
		}
		signatures = now;
		if (dirtyPairs.isEmpty())
		{
			publish(snap); // answers or rules may have changed
			return;
		}
		Set<Integer> dirtyItems = new TreeSet<>();
		dirtyPairs.forEach(k -> dirtyItems.add(k.getItem()));
		Set<Integer> items = new TreeSet<>(dirtyItems);
		items.addAll(dependents(dirtyItems));
		lastIncremental = Collections.unmodifiableSet(items);
		Detectors d = detectors(snap);
		rescan(d, snap, items);
		phase2(d, dirtyPairs);
		collect(d);
		publish(snap);
	}

	/**
	 * Items whose phase-1 result may change when {@code changed} items do, besides those items: a product's guesses read
	 * its inputs' buys and lots, so a product is rescanned when an input changed (review M20). Only the results that
	 * read a changed item are: one rune fill no longer rescans every product made with runes. A result whose reads
	 * aren't known (kept in the pass cache) is rescanned when it is a product of a changed item, as before.
	 */
	Set<Integer> dependents(Set<Integer> changed)
	{
		Set<Integer> out = new TreeSet<>();
		for (Map.Entry<AccountItem, int[]> e : reads.entrySet())
		{
			for (int i : e.getValue())
			{
				if (changed.contains(i))
				{
					out.add(e.getKey().getItem());
					break;
				}
			}
		}
		RecipeIndex recipes = opt.getRecipes();
		if (recipes != null)
		{
			Set<Integer> unknown = null;
			for (int x : changed)
			{
				for (int p : recipes.productsUsing(x))
				{
					if (out.contains(p))
					{
						continue;
					}
					if (unknown == null)
					{
						unknown = new HashSet<>();
						for (AccountItem k : phase1.keySet())
						{
							if (!reads.containsKey(k))
							{
								unknown.add(k.getItem());
							}
						}
					}
					if (unknown.contains(p))
					{
						out.add(p);
					}
				}
			}
		}
		out.removeAll(changed);
		return out;
	}

	/** Scans these items again on every account (another account's lots change its cross-account guesses). */
	private void rescan(Detectors d, LedgerSnapshot snap, Set<Integer> items)
	{
		Map<String, Set<Integer>> all = allItems(snap);
		for (int item : items)
		{
			for (Map.Entry<String, Set<Integer>> e : all.entrySet())
			{
				AccountItem k = AccountItem.of(e.getKey(), item);
				if (e.getValue().contains(item))
				{
					long errors = scanErrors.get();
					phase1.put(k, compact(scan(d, snap, e.getKey(), item)));
					if (errors == scanErrors.get())
					{
						reads.put(k, d.reads(item));
					}
					else
					{
						reads.remove(k);
					}
				}
				else
				{
					phase1.remove(k);
					reads.remove(k);
				}
			}
		}
	}

	/** Rescans everything (e.g. the recipe catalog changed). */
	public void rescan()
	{
		submit(() -> {
			checks.clear(); // the catalog changed: guesses and their checks may differ
			fullPass();
		});
	}

	/**
	 * Pre-2.0 backlog suggestions are listed and counted, rarely answered one by one: they are kept in their lean form
	 * ({@link Suggestion#lean}: the numbers, the short guess text, choice ids and profit changes; no texts, rules or
	 * records). A large history has thousands: W3 measured 34 MB with records and ~15 MB without on the largest corpus
	 * history. {@link #full} rescans the item when a detail, a preview or an answer needs the rest. Suggestions of the
	 * 2.0 era and broken-order rows (previewed during the scan) keep everything.
	 */
	List<Suggestion> compact(List<Suggestion> found)
	{
		List<Suggestion> out = null;
		for (int i = 0; i < found.size(); i++)
		{
			Suggestion s = found.get(i);
			if (s.isLive() || s.isLean() || Det.BROKEN.equals(s.getDetector()))
			{
				continue;
			}
			if (out == null)
			{
				out = new ArrayList<>(found);
			}
			out.set(i, Suggestion.lean(s, interner));
		}
		return out == null ? found : out;
	}

	/**
	 * The suggestion with the records of every choice: a lean backlog suggestion is found again by rescanning its item
	 * against the current ledger (the detector's output: no engine check applied). Null when the rescan no longer finds
	 * it (the ledger changed since the view). Kept for one ledger snapshot, so a detail, its preview and the answer
	 * rescan once.
	 */
	Suggestion full(Suggestion s)
	{
		if (s == null || s.getChoices().stream().noneMatch(Choice::isDeferred))
		{
			return s;
		}
		return s.isLean() ? rescanned(s) : full(s, detectors(engine.snapshot()), null, false);
	}

	/**
	 * {@link #full(Suggestion)} against one detector run. With a memo, each item is rescanned once however many of its
	 * suggestions are asked for (a bulk answer over thousands of rows of a few items).
	 */
	private Suggestion full(Suggestion s, Detectors d, Map<String, Map<String, Suggestion>> memo)
	{
		return full(s, d, memo, false);
	}

	/** {@link #full(Suggestion, Detectors, Map)}; {@code force}: rescan even when no choice lacks its records (the detail texts). */
	private Suggestion full(Suggestion s, Detectors d, Map<String, Map<String, Suggestion>> memo, boolean force)
	{
		if (s == null || !force && s.getChoices().stream().noneMatch(Choice::isDeferred))
		{
			return s;
		}
		boolean stale = Det.STALE.equals(s.getDetector());
		String scan = (stale ? "stale|" : "item|") + s.getAccount() + "|" + s.getItemId();
		Map<String, Suggestion> byKey = memo == null ? null : memo.get(scan);
		if (byKey == null)
		{
			List<Suggestion> again = stale ? d.stale(lastClaims, s.getAccount(), s.getItemId())
				: d.scanItem(s.getAccount(), s.getItemId());
			byKey = new HashMap<>();
			for (Suggestion x : again)
			{
				byKey.putIfAbsent(x.getKey(), x);
				if (detectorSure(x))
				{
					// one sale can get two suggestions under one key: a checked row is matched by its check id
					byKey.putIfAbsent(checkId(x), x);
				}
			}
			if (memo != null)
			{
				memo.put(scan, byKey);
			}
		}
		Suggestion f = s.getCheckId() == null ? null : byKey.get(s.getCheckId());
		return f != null ? f : byKey.get(s.getKey());
	}

	/**
	 * Phase 2 (long-held lots), over every account+item ({@code dirty} null, or at least every {@link #FULL_PHASE2_MS}),
	 * or over the account+items in {@code dirty} and those whose claims changed since the last run.
	 */
	private void phase2(Detectors d, Set<AccountItem> dirty)
	{
		Detectors.ClaimTotals claims = claims();
		Detectors.ClaimTotals before = lastClaims;
		lastClaims = claims;
		tried.clear();
		long now = opt.getClock().getAsLong();
		boolean everything = dirty == null || phase2FullAt == Long.MIN_VALUE || now - phase2FullAt >= FULL_PHASE2_MS
			|| now < phase2FullAt;
		try
		{
			if (everything)
			{
				phase2.clear();
				for (Suggestion s : compact(d.stale(claims, null, null)))
				{
					phase2.put(AccountItem.of(s.getAccount(), s.getItemId()), s);
				}
				phase2FullAt = now;
				return;
			}
			Set<AccountItem> redo = new TreeSet<>(dirty);
			redo.addAll(claims.changedSince(before));
			for (AccountItem k : redo)
			{
				phase2.remove(k);
			}
			for (Suggestion s : compact(d.stale(claims, redo)))
			{
				phase2.put(AccountItem.of(s.getAccount(), s.getItemId()), s);
			}
		}
		catch (RuntimeException e)
		{
			scanErrors.incrementAndGet();
			log.warn("unresolved: the long-held pass failed; skipped", e);
			phase2.clear();
			phase2FullAt = Long.MIN_VALUE;
		}
	}

	/** What phase 1's suggestions claim (units the stale detector leaves to them). */
	private Detectors.ClaimTotals claims()
	{
		Detectors.ClaimTotals claims = new Detectors.ClaimTotals();
		for (List<Suggestion> l : phase1.values())
		{
			for (Suggestion s : l)
			{
				s.getClaims().forEach(claims::add);
			}
		}
		return claims;
	}

	/**
	 * One item's suggestions, with the broken-order removals previewed and the live sure guesses checked by the engine
	 * ({@link #verify}). A detector that fails on an item (a bad catalog recipe, an overflow) skips that item only, never
	 * the whole pass (review M23).
	 */
	private List<Suggestion> scan(Detectors d, LedgerSnapshot snap, String account, int item)
	{
		try
		{
			return verify(d.scanItem(account, item), snap);
		}
		catch (RuntimeException e)
		{
			scanErrors.incrementAndGet();
			log.warn("unresolved: scanning item {} failed; skipped", item, e);
			return Collections.emptyList();
		}
	}

	// ================================================================== engine-checked sure guesses

	/** How far an engine preview may be from the detector's estimate for the guess to stay sure: 3%, at least 1,000 gp. */
	static long tolerance(long estimate)
	{
		return Math.max(Math.abs(estimate / 100 * 3), 1_000L);
	}

	/**
	 * "Sure" means checked by the engine (review B5): each recipe or decant guess a detector rates sure is previewed on a
	 * copy of the ledger ({@link #checkAndCache}). It stays sure only when the preview matches the estimate, pairs every
	 * unit of the sale that had no buy, and leaves no new missing buy and no transaction with an unknown profit; otherwise
	 * it becomes likely and says why. Either way the guess shows the preview's profit change, not the estimate.
	 * <p>
	 * The check runs here, during the scan, for live (2.0-era) guesses only: the inbox gets a few a day. Pre-2.0 backlog
	 * guesses (hundreds to thousands on a large history, ~70 ms each there) stay unchecked until a screen needs them
	 * ({@link #requestChecks}, {@link #checked}). The scan keeps the detector's output; {@link #publish} applies the
	 * cached checks ({@link #withCheck}), so an unchecked guess is never shown as sure.
	 */
	List<Suggestion> verify(List<Suggestion> found, LedgerSnapshot snap)
	{
		List<Suggestion> out = null;
		for (int i = 0; i < found.size(); i++)
		{
			Suggestion s = found.get(i);
			if (detectorSure(s))
			{
				if (s.isLive() && !valid(checks.get(checkId(s)), s, k -> signature(snap, k)))
				{
					checkAndCache(s, snap);
				}
				continue;
			}
			if (s.guess() == null || !Det.BROKEN.equals(s.getDetector()))
			{
				continue;
			}
			if (out == null)
			{
				out = new ArrayList<>(found);
			}
			out.set(i, removal(s, snap));
		}
		return out == null ? found : out;
	}

	/** A recipe or decant guess the detector rates sure, as the detector made it (not checked, not provisional yet). */
	static boolean detectorSure(Suggestion s)
	{
		return !s.isUnchecked() && Det.bulkSure(s.getDetector()) && s.recordConfidence() == Confidence.SURE && s.hasGuess();
	}

	/**
	 * The cache id of a guess's engine check: its key, estimate and unpaired units (one sale can get two suggestions
	 * under one key, with different guesses). For a suggestion of the view, the id it was published with.
	 */
	static String checkId(Suggestion s)
	{
		if (s.getCheckId() != null)
		{
			return s.getCheckId();
		}
		return !s.hasGuess() ? s.getKey() : s.getKey() + "#" + s.estimate() + "#" + s.getUncovered();
	}

	/** Ids for records that are only previewed (never applied), so previews don't use up the real id source. */
	private static Supplier<String> previewIds(String key)
	{
		int[] n = {0};
		return () -> "check:" + key + ":" + n[0]++;
	}

	/**
	 * The engine check of one guess, cached under its key. It depends on the ledger state of every item of the guess's
	 * engine components (the items recalculated with it), on every account: the cached result is used while all their
	 * signatures are what they were in the snapshot it was checked against (one no newer than what the preview ran on,
	 * so a change that lands meanwhile only makes it check again). The guess's estimate is part of it too.
	 */
	private static final class Checked
	{
		final AccountItem[] deps;
		final long fingerprint;
		final Long estimate;
		final long uncovered;
		/** The engine preview's profit change, or null when the ledger refused the guess. */
		final Long previewDelta;
		/** The preview's missing-buy units change (a batch check compares it with the batch's). */
		final long unresolvedQtyDelta;
		/** What keeps it from being sure, or null. */
		final String problem;

		Checked(AccountItem[] deps, long fingerprint, Long estimate, long uncovered, Preview preview, String problem)
		{
			this.deps = deps;
			this.fingerprint = fingerprint;
			this.estimate = estimate;
			this.uncovered = uncovered;
			this.previewDelta = preview == null ? null : preview.getProfitDelta();
			this.unresolvedQtyDelta = preview == null ? 0 : preview.getUnresolvedQtyDelta();
			this.problem = problem;
		}

		/** A check read from the pass cache. */
		Checked(PassCache.Check c)
		{
			this.deps = c.deps;
			this.fingerprint = c.fingerprint;
			this.estimate = c.estimate;
			this.uncovered = c.uncovered;
			this.previewDelta = c.previewDelta;
			this.unresolvedQtyDelta = c.unresolvedQtyDelta;
			this.problem = c.problem;
		}

		PassCache.Check toCache()
		{
			return new PassCache.Check(deps, fingerprint, estimate, uncovered, previewDelta, unresolvedQtyDelta, problem);
		}

		/** Still what the ledger in {@code snap} would give (its items unchanged since the check). */
		boolean holds(LedgerSnapshot snap)
		{
			return fingerprint == UnresolvedService.fingerprint(deps, k -> signature(snap, k));
		}
	}

	private static long fingerprint(AccountItem[] deps, Function<AccountItem, Long> sig)
	{
		long h = 17;
		for (AccountItem k : deps)
		{
			Long v = sig.apply(k);
			h = h * 1_000_003L + (v == null ? 0x5bd1e995L : v);
		}
		return h;
	}

	/** True when a cached check still holds for this suggestion, judged by the signatures {@code sig} gives. */
	private static boolean valid(Checked c, Suggestion s, Function<AccountItem, Long> sig)
	{
		return c != null && java.util.Objects.equals(c.estimate, s.estimate()) && c.uncovered == s.getUncovered()
			&& c.fingerprint == fingerprint(c.deps, sig);
	}

	/** Why an unchecked suggestion's cached check doesn't hold (measurements, test messages). */
	String whyUnchecked(String key)
	{
		Suggestion s = view.get(key);
		Checked c = s == null || s.getCheckId() == null ? null : checks.get(s.getCheckId());
		if (s == null || c == null)
		{
			return key + ": " + (s == null ? "gone" : "never checked") + ", tried " + tried.contains(key);
		}
		Map<AccountItem, Long> sigs = signatures;
		LedgerSnapshot snap = lastSnap;
		StringBuilder sb = new StringBuilder(key).append(": estimate ").append(c.estimate).append(" vs ").append(s.guess().getProfitDelta())
			.append(", uncovered ").append(c.uncovered).append(" vs ").append(s.getUncovered()).append(", deps ").append(c.deps.length)
			.append(", fingerprint now ").append(c.fingerprint == fingerprint(c.deps, sigs::get)).append(", vs last snapshot ")
			.append(snap != null && c.fingerprint == fingerprint(c.deps, k -> signature(snap, k)));
		for (AccountItem d : c.deps)
		{
			Long a = sigs.get(d), b = snap == null ? null : signature(snap, d);
			if (!java.util.Objects.equals(a, b))
			{
				sb.append(", ").append(d).append(' ').append(a).append("!=").append(b);
			}
		}
		return sb.toString();
	}

	/** Engine-checks a guess as the detector made it (with its records) and caches the result. */
	private Checked checkAndCache(Suggestion raw, LedgerSnapshot seen)
	{
		Check c = check(raw, previewIds(raw.getKey()));
		AccountItem[] deps = deps(seen, raw.getAccount(), raw.guess().getItems());
		Checked k = new Checked(deps, fingerprint(deps, key -> signature(seen, key)), raw.guess().getProfitDelta(), raw.getUncovered(),
			c.preview, c.problem);
		checks.put(checkId(raw), k);
		(k.problem == null ? verifiedSure : demotedSure).incrementAndGet();
		return k;
	}

	/** Every item of the engine components of {@code items}, on every account. */
	private AccountItem[] deps(LedgerSnapshot seen, String account, int[] items)
	{
		Set<Integer> its = new TreeSet<>();
		for (int i : items(items))
		{
			its.add(i);
		}
		if (!its.isEmpty())
		{
			try
			{
				for (Set<Integer> comp : engine.components(account, new ArrayList<>(its)).join())
				{
					its.addAll(comp);
				}
			}
			catch (CompletionException | IllegalStateException e)
			{
				// the guess's own items still bound it
			}
		}
		Set<String> accounts = new TreeSet<>(seen.getActivity().keySet());
		accounts.addAll(seen.getPositions().keySet());
		accounts.add(account);
		List<AccountItem> out = new ArrayList<>();
		for (String a : accounts)
		{
			for (int i : its)
			{
				out.add(AccountItem.of(a, i));
			}
		}
		return out.toArray(new AccountItem[0]);
	}

	/** The view's form of a suggestion: a detector-sure guess with its cached check, or provisional (likely) without one. */
	private Suggestion withCheck(Suggestion s, Map<AccountItem, Long> sigs)
	{
		if (!detectorSure(s))
		{
			return s;
		}
		String id = checkId(s);
		Checked c = checks.get(id);
		boolean ok = valid(c, s, sigs::get);
		if (s.isLean())
		{
			return ok ? s.withCheckState(c.problem == null ? Confidence.SURE : Confidence.LIKELY, false, c.previewDelta, true)
				: s.withCheckState(Confidence.LIKELY, true, null, true);
		}
		return (ok ? applyCheck(s, c) : provisional(s)).toBuilder().checkId(id).build();
	}

	/** Not checked yet: likely, never sure, until the engine says so. */
	static Suggestion provisional(Suggestion s)
	{
		return s.toBuilder().unchecked(true).record(s.getRecord().toBuilder().confidence(Confidence.LIKELY).build()).build();
	}

	/** A guess with its check: sure, or likely with the reason; the guess shows the preview's profit change. */
	private static Suggestion applyCheck(Suggestion s, Checked c)
	{
		Choice g = s.guess();
		Choice ng = c.previewDelta == null ? g : g.toBuilder().profitDelta(c.previewDelta)
			.effect(Detectors.effectText(c.previewDelta, null)).build();
		List<Choice> choices = new ArrayList<>(s.getChoices());
		choices.set(choices.indexOf(g), ng);
		Suggestion.SuggestionBuilder b = s.toBuilder().unchecked(false).clearChoices().choices(choices);
		if (c.problem == null)
		{
			return b.record(s.getRecord().toBuilder().confidence(Confidence.SURE).build()).build();
		}
		return b.record(s.getRecord().toBuilder().confidence(Confidence.LIKELY).build())
			.whatWeSaw(s.getWhatWeSaw() + " Not sure: " + c.problem + ".").build();
	}

	/**
	 * "Remove the extra order", previewed (review M25): the row shows the real profit change, and when the order was used
	 * by a sale (removing it leaves that sale without a buy) it isn't a likely double count any more.
	 * <p>
	 * One preview rebuilds the order's engine component and can take seconds on a large one, so its result is kept
	 * ({@link #removalCache}, saved in the pass cache) while the component's items keep the signatures they had in the
	 * snapshot the scan read (as {@link Checked}).
	 */
	private Suggestion removal(Suggestion s, LedgerSnapshot snap)
	{
		Choice g = s.guess();
		String id = removalId(s);
		Map<String, PassCache.Removal> kept = removalCache.computeIfAbsent(s.getAccount(), k -> new ConcurrentHashMap<>());
		PassCache.Removal r = kept.get(id);
		if (r == null || r.fingerprint != fingerprint(r.deps, k -> signature(snap, k)))
		{
			Plan p = plan(s, g.getId(), null, Origin.BULK, false, previewIds(s.getKey()));
			if (p.getError() != null)
			{
				return s;
			}
			removals.increment();
			long r0 = System.nanoTime();
			Preview pv;
			try
			{
				pv = engine.previewAll(p.getAccount(), p.getRecords(), p.getItems()).join();
			}
			catch (CompletionException | IllegalStateException e)
			{
				return s;
			}
			finally
			{
				removalMicros.add((System.nanoTime() - r0) / 1000);
			}
			AccountItem[] deps = deps(snap, s.getAccount(), p.getItems());
			r = new PassCache.Removal(deps, fingerprint(deps, k -> signature(snap, k)), pv.getProfitDelta(), pv.getUnresolvedQtyDelta());
			kept.put(id, r);
		}
		return removed(s, r.profitDelta, r.unresolvedQtyDelta);
	}

	/** A removal preview's id: the suggestion's key and unpaired units (its estimate is what the preview replaces). */
	static String removalId(Suggestion s)
	{
		return s.getKey() + "#" + s.getUncovered();
	}

	/** The broken-order suggestion with its removal's previewed profit change and missing-buy units. */
	private static Suggestion removed(Suggestion s, long profitDelta, long unresolvedQtyDelta)
	{
		Choice g = s.guess();
		String extra = "counted once instead of twice";
		Choice ng = g.toBuilder().profitDelta(profitDelta).effect(Detectors.effectText(profitDelta, extra)).build();
		List<Choice> choices = new ArrayList<>(s.getChoices());
		choices.set(choices.indexOf(g), ng);
		Suggestion.SuggestionBuilder b = s.toBuilder().clearChoices().choices(choices);
		if (unresolvedQtyDelta > 0)
		{
			b.record(s.getRecord().toBuilder().confidence(Confidence.MAYBE).build())
				.whatWeSaw(s.getWhatWeSaw() + " But a sale used this order: removing it leaves "
					+ UiFormat.qty(unresolvedQtyDelta) + " sold without a buy, so it may be a real second order.");
		}
		return b.build();
	}

	/** An engine preview of one guess and what is wrong with it for a sure answer (null: nothing). */
	private static final class Check
	{
		final Plan plan;
		final Preview preview;
		final String problem;

		Check(Plan plan, Preview preview, String problem)
		{
			this.plan = plan;
			this.preview = preview;
			this.problem = problem;
		}
	}

	private Check check(Suggestion s, Supplier<String> ids)
	{
		Plan p = plan(s, s.getGuessChoice(), null, Origin.BULK, false, ids);
		if (p.getError() != null)
		{
			return new Check(p, null, p.getError().toLowerCase(Locale.ROOT));
		}
		Preview pv;
		try
		{
			pv = engine.previewAll(p.getAccount(), p.getRecords(), p.getItems()).join();
		}
		catch (CompletionException | IllegalStateException e)
		{
			return new Check(p, null, "the ledger can't apply it as it is");
		}
		return new Check(p, pv, problem(s.getUncovered(), s.guess().getProfitDelta(), pv));
	}

	/**
	 * What keeps a previewed guess from being sure, in words, or null. {@code uncovered}: units of the sale with no buy,
	 * which the answer must pair (the unpaired units must drop by at least that many).
	 */
	static String problem(long uncovered, Long estimate, Preview pv)
	{
		if (unknownProfit(pv.getAdded()) > unknownProfit(pv.getRemoved()))
		{
			return "part of it would have an unknown cost";
		}
		if (losesPairs(pv))
		{
			// it pairs its sale but takes the buy of another one (the total of missing units can still go down)
			return "it would take units another sale used, leaving that sale without a buy";
		}
		if (pv.getUnresolvedQtyDelta() > -uncovered)
		{
			return uncovered > 0 && pv.getUnresolvedQtyDelta() >= 0 ? "it would leave another sale without a buy"
				: "it would take units another sale used, leaving that sale without a buy";
		}
		if (estimate == null)
		{
			return "we can't tell what its inputs cost";
		}
		if (pv.getUnresolvedQtyDelta() < -uncovered)
		{
			// it also pays other sales that had no buy (a set's other pieces, a leftover batch): the estimate covers this
			// sale only, the preview (exact, no new missing buy, no unknown profit) is the effect
			return null;
		}
		if (Math.abs(pv.getProfitDelta() - estimate) > tolerance(estimate))
		{
			return "the ledger says " + UiFormat.signedGp(pv.getProfitDelta()) + ", not the " + UiFormat.signedGp(estimate)
				+ " we estimated";
		}
		return null;
	}

	/** Recognized transactions whose profit isn't known (an open reverse flip isn't one). */
	static int unknownProfit(List<TransactionRecord> txs)
	{
		int n = 0;
		for (TransactionRecord x : txs)
		{
			if (x.getProfit() == null && x.getState() != TxState.AWAITING_REBUY)
			{
				n++;
			}
		}
		return n;
	}

	private Detectors detectors(LedgerSnapshot snap)
	{
		return detectors(snap, null, opt.getClock().getAsLong());
	}

	/** Detectors over {@code snap}; with {@code lookups}, the names and prices they read are recorded there (pass cache). */
	private Detectors detectors(LedgerSnapshot snap, PassCache.Lookups lookups, long now)
	{
		IntFunction<String> names = opt.getItemNames();
		Function<String, String> accountNames = opt.getAccountNames();
		PriceSource split = splitPrices();
		if (lookups != null)
		{
			IntFunction<String> n0 = names;
			Function<String, String> a0 = accountNames;
			PriceSource p0 = split;
			names = i -> {
				lookups.names.add(i);
				return n0.apply(i);
			};
			accountNames = a -> {
				lookups.accounts.add(a);
				return a0.apply(a);
			};
			split = (i, at) -> {
				lookups.prices.add(i);
				return p0.unitValue(i, at);
			};
		}
		Map<AccountItem, ItemFacts> cache = new LinkedHashMap<AccountItem, ItemFacts>(64, 0.75f, true)
		{
			@Override
			protected boolean removeEldestEntry(Map.Entry<AccountItem, ItemFacts> e)
			{
				return size() > 96;
			}
		};
		Detectors.ItemSource src = (account, item) -> cache.computeIfAbsent(AccountItem.of(account, item), k -> load(account, item));
		return new Detectors(snap, now, opt.getRecipes(), src, names, accountNames, opt.getPrices(), split, opt.getLimits(), opt.getZone(),
			legacyUntil);
	}

	/** The prices phase 1 reads (rounded, {@link PriceBuckets}); the pass cache compares the same ones. */
	private PriceSource splitPrices()
	{
		return PriceBuckets.of(opt.getPrices());
	}

	/**
	 * What a suggestion's units would sell for now, after tax (the backlog's "worth now"), or null without a price.
	 * Read from the live price each time it is shown: phase 1 doesn't keep it, so prices moving never invalidate a scan.
	 */
	public Long worthNow(Suggestion s)
	{
		PriceSource p = opt.getPrices();
		long now = opt.getClock().getAsLong();
		Long u = p == null ? null : p.unitValue(s.getItemId(), now);
		return u == null ? null : s.getQty() * (u - com.flippingutilities.v2.model.Tax.taxFor(s.getItemId(), u, now));
	}

	private ItemFacts load(String account, int item)
	{
		long t0 = System.nanoTime();
		try
		{
			return new ItemFacts(item, engine.itemHistory(account, item).join());
		}
		finally
		{
			loads.increment();
			loadMicros.add((System.nanoTime() - t0) / 1000);
		}
	}

	private static Map<String, Set<Integer>> allItems(LedgerSnapshot snap)
	{
		Map<String, Set<Integer>> out = new TreeMap<>();
		snap.getActivity().forEach((a, m) -> out.computeIfAbsent(a, k -> new TreeSet<>()).addAll(m.keySet()));
		snap.getPositions().forEach((a, m) -> out.computeIfAbsent(a, k -> new TreeSet<>()).addAll(m.keySet()));
		return out;
	}

	/** A cheap per account+item signature of what the detectors read from the snapshot. */
	private static Map<AccountItem, Long> signatures(LedgerSnapshot snap)
	{
		Map<AccountItem, Long> out = new HashMap<>();
		snap.getActivity().forEach((a, m) -> m.forEach((item, v) -> out.merge(AccountItem.of(a, item), (long) Arrays.hashCode(v),
			(x, y) -> x * 31 + y)));
		snap.getPositions().forEach((a, m) -> m.forEach((item, p) -> out.merge(AccountItem.of(a, item), signature(p), (x, y) -> x * 31 + y)));
		return out;
	}

	private static long signature(LedgerPosition p)
	{
		long h = p.getHeldQty() * 1_000_003L + p.getCostTotal();
		for (Ledger.OpenUnits u : p.getOpenLots())
		{
			h = h * 31 + u.ref.hashCode() * 7L + u.from * 13 + u.to + (u.pool == null ? 0 : u.pool.ordinal());
		}
		return h;
	}

	/** One entry of {@link #signatures} (null when the snapshot has nothing for it), without the whole map. */
	static Long signature(LedgerSnapshot snap, AccountItem key)
	{
		return signature(snap, key.getAccount(), key.getItem());
	}

	/** {@link #signature(LedgerSnapshot, String)} of an account and item. */
	static Long signature(LedgerSnapshot snap, String a, int item)
	{
		Map<Integer, long[]> act = snap.getActivity().get(a);
		Map<Integer, LedgerPosition> pos = snap.getPositions().get(a);
		long[] v = act == null ? null : act.get(item);
		LedgerPosition p = pos == null ? null : pos.get(item);
		if (v == null && p == null)
		{
			return null;
		}
		if (p == null)
		{
			return (long) Arrays.hashCode(v);
		}
		return v == null ? signature(p) : Arrays.hashCode(v) * 31L + signature(p);
	}

	// ================================================================== the view

	private synchronized void publish(LedgerSnapshot snap)
	{
		lastSnap = snap;
		Filter f = new Filter(snap.getAnswers());
		Map<AccountItem, Long> sigs = signatures;
		List<Suggestion> all = new ArrayList<>();
		for (List<Suggestion> l : phase1.values())
		{
			for (Suggestion s : l)
			{
				all.add(withCheck(s, sigs));
			}
		}
		all.addAll(phase2.values());
		for (SuggestionRecord r : snap.getSuggestions())
		{
			all.add(rematch(r));
		}
		List<Suggestion> open = new ArrayList<>();
		Map<String, Suggestion> byKey = new LinkedHashMap<>();
		for (Suggestion s : all)
		{
			if (!f.hides(s) && !byKey.containsKey(s.getKey()))
			{
				byKey.put(s.getKey(), s);
				open.add(s);
			}
		}
		open.sort(Comparator.comparingLong((Suggestion s) -> -Math.abs(s.getStake())).thenComparing(Suggestion::getKey));
		Map<String, Suggestion> sortedKeys = new LinkedHashMap<>();
		open.forEach(s -> sortedKeys.put(s.getKey(), s));
		view = new View(view.getGeneration() + 1, Collections.unmodifiableList(open), Collections.unmodifiableMap(sortedKeys), fullDone,
			fullMs, fullItems);
		for (Runnable r : viewListeners)
		{
			r.run();
		}
	}

	/** Drops answered suggestions from the view right away (the next pass confirms it from the ledger). */
	private synchronized void hide(java.util.Collection<String> keys)
	{
		View v = view;
		List<Suggestion> open = new ArrayList<>();
		Map<String, Suggestion> byKey = new LinkedHashMap<>();
		for (Suggestion s : v.getSuggestions())
		{
			if (!keys.contains(s.getKey()))
			{
				open.add(s);
				byKey.put(s.getKey(), s);
			}
		}
		view = new View(v.getGeneration() + 1, Collections.unmodifiableList(open), Collections.unmodifiableMap(byKey), v.isComplete(),
			v.getLastFullPassMs(), v.getLastFullPassItems());
	}

	private Suggestion rematch(SuggestionRecord r)
	{
		String name = opt.getItemNames().apply(r.getItemId());
		Choice c = Choice.builder().id(Det.REMATCH).label("Recalculate " + name).effect("pairs the late trades in time order")
			.account(r.getAccount()).records(Collections.singletonList(r.getGuess().toBuilder().id(Guesses.PLACEHOLDER).build()))
			.items(new int[]{r.getItemId()}).build();
		return Suggestion.builder().record(r).kind(Det.kind(Det.REMATCH)).itemName(name).qty(0).atMs(r.getCreatedAt())
			.stake(0).saleLine("late trades").guessText("recalculate").guessResult("recalculate")
			.whatWeSaw("Some trades of " + name + " arrived more than a day late, after later sales were already counted. "
				+ "Recalculating pairs them in time order.")
			.group("Late trades").guessChoice(Det.REMATCH).choice(c).build();
	}

	/** Dismissals, "leave unresolved" answers and dismiss rules (records.md §10.3). */
	private static final class Filter
	{
		final Set<String> hidden = new HashSet<>();
		final List<DecisionRecord> rules = new ArrayList<>();

		Filter(List<DecisionRecord> answers)
		{
			for (DecisionRecord d : answers)
			{
				if (d.getType() == DecisionType.DISMISS && d.getKey() != null)
				{
					hidden.add(d.getKey());
				}
				else if (d.getType() == DecisionType.ANSWER && d.getKey() != null && d.getOp() == DecisionOp.NONE)
				{
					hidden.add(d.getKey());
				}
				else if (d.getType() == DecisionType.RULE && d.getRule() != null && d.getRule().isDismiss())
				{
					rules.add(d);
				}
			}
		}

		boolean hides(Suggestion s)
		{
			if (hidden.contains(s.getKey()))
			{
				return true;
			}
			for (DecisionRecord d : rules)
			{
				Rule.Predicate w = d.getRule().getWhen();
				if (w == null || !s.getDetector().equals(w.getDetector()))
				{
					continue;
				}
				if (!w.getItems().isEmpty() && !w.getItems().contains(s.getItemId()))
				{
					continue;
				}
				if (!w.getAccounts().isEmpty() && !w.getAccounts().contains(s.getAccount()))
				{
					continue;
				}
				if (d.getApplyTo() == ApplyTo.FUTURE && d.getSince() != null && s.getAtMs() < d.getSince())
				{
					continue;
				}
				return true;
			}
			return false;
		}
	}

	/** Open suggestions in scope; {@code live}: 2.0-era only (inbox), {@code false}: pre-2.0 only (backlog). */
	public List<Suggestion> suggestions(AccountScope scope, Boolean live)
	{
		List<Suggestion> out = new ArrayList<>();
		for (Suggestion s : view.getSuggestions())
		{
			if (scope.covers(s.getAccount()) && (live == null || s.isLive() == live))
			{
				out.add(s);
			}
		}
		return out;
	}

	// ================================================================== lazy checks of backlog guesses

	/** Guesses in scope still waiting for their engine check; {@code live}: as {@link #suggestions}. */
	public int uncheckedCount(AccountScope scope, Boolean live)
	{
		int n = 0;
		for (Suggestion s : view.getSuggestions())
		{
			if (s.isUnchecked() && scope.covers(s.getAccount()) && (live == null || s.isLive() == live))
			{
				n++;
			}
		}
		return n;
	}

	/**
	 * A screen shows these suggestions ("Older than 2.0": {@code live} false): engine-check their unchecked guesses in
	 * the background, {@link #CHECK_CHUNK} at a time on the detector thread, publishing the view after each chunk so
	 * the counts and "Use each sure guess" grow as checks finish. Each check is its own engine command (live fills run
	 * in between), and each chunk queues behind the passes, so a new snapshot is scanned before the next chunk. The
	 * screen calls this on every refresh; checking stops {@link #WATCH_NS} after the last call. Inline (tests,
	 * measurements): checks everything now.
	 */
	public void requestChecks(AccountScope scope, Boolean live)
	{
		if (uncheckedCount(scope, live) == 0)
		{
			return;
		}
		watchScope = scope;
		watchLive = live;
		watchedUntilNs = System.nanoTime() + WATCH_NS;
		if (thread == null)
		{
			checkAll(scope, live);
			return;
		}
		startChecker();
	}

	private void startChecker()
	{
		if (checking.compareAndSet(false, true))
		{
			try
			{
				thread.execute(this::checkChunk);
			}
			catch (java.util.concurrent.RejectedExecutionException e)
			{
				checking.set(false); // closed
			}
		}
	}

	private void checkChunk()
	{
		try
		{
			List<Suggestion> next = nextUnchecked(watchScope, watchLive, CHECK_CHUNK);
			if (!next.isEmpty())
			{
				checkBatch(next);
				republish();
			}
		}
		catch (RuntimeException e)
		{
			log.warn("unresolved: background check failed", e);
		}
		finally
		{
			checking.set(false);
		}
		// a request that came while this chunk ran found it busy: it continues here
		if (System.nanoTime() < watchedUntilNs && !nextUnchecked(watchScope, watchLive, 1).isEmpty())
		{
			startChecker();
		}
	}

	/** Checks every unchecked guess in scope now, on the caller's thread (inline service: tests, measurements). */
	public int checkAll(AccountScope scope, Boolean live)
	{
		return checkUpTo(scope, live, Integer.MAX_VALUE);
	}

	/** {@link #checkAll}, stopping after about {@code max} guesses (measurements: one page of the backlog). */
	int checkUpTo(AccountScope scope, Boolean live, int max)
	{
		int n = 0;
		for (List<Suggestion> next = nextUnchecked(scope, live, Math.min(CHECK_CHUNK, max)); n < max && !next.isEmpty();
			next = nextUnchecked(scope, live, Math.min(CHECK_CHUNK, max - n)))
		{
			checkBatch(next);
			n += next.size();
		}
		if (n > 0)
		{
			republish();
		}
		return n;
	}

	/**
	 * The next unchecked guesses to check: most at stake first, taking the other unchecked guesses of the same
	 * account+item along (one rescan serves them all). Each is tried once per pass.
	 */
	List<Suggestion> nextUnchecked(AccountScope scope, Boolean live, int max)
	{
		Map<AccountItem, List<Suggestion>> byItem = new LinkedHashMap<>();
		for (Suggestion s : view.getSuggestions())
		{
			if (s.isUnchecked() && scope.covers(s.getAccount()) && (live == null || s.isLive() == live) && !tried.contains(s.getKey()))
			{
				byItem.computeIfAbsent(AccountItem.of(s.getAccount(), s.getItemId()), k -> new ArrayList<>()).add(s);
			}
		}
		List<Suggestion> out = new ArrayList<>();
		for (List<Suggestion> l : byItem.values())
		{
			for (Suggestion s : l)
			{
				if (out.size() >= max)
				{
					return out;
				}
				out.add(s);
			}
		}
		return out;
	}

	/** Engine-checks some guesses of the view: their items are rescanned (once each) for the records, then checked. */
	private void checkBatch(List<Suggestion> list)
	{
		LedgerSnapshot seen = engine.snapshot();
		Detectors d = detectors(seen);
		Map<AccountItem, Map<String, Suggestion>> rescans = new HashMap<>();
		for (Suggestion s : list)
		{
			tried.add(s.getKey());
			Suggestion raw = rescans.computeIfAbsent(AccountItem.of(s.getAccount(), s.getItemId()), k -> rescan(d, s)).get(s.getCheckId());
			if (raw != null && detectorSure(raw))
			{
				checkAndCache(raw, seen);
			}
		}
	}

	/** The detectors' suggestions for a suggestion's item, as found now, by check id (detector-sure guesses only, with their records). */
	private Map<String, Suggestion> rescan(Detectors d, Suggestion s)
	{
		Map<String, Suggestion> out = new HashMap<>();
		try
		{
			for (Suggestion x : d.scanItem(s.getAccount(), s.getItemId()))
			{
				if (detectorSure(x))
				{
					out.put(checkId(x), x);
				}
			}
		}
		catch (RuntimeException e)
		{
			log.warn("unresolved: rescanning item {} for a check failed", s.getItemId(), e);
		}
		return out;
	}

	/** Publishes the view again with the checks cached since (detector thread). */
	private void republish()
	{
		LedgerSnapshot s = lastSnap;
		if (s != null)
		{
			publish(s);
		}
	}

	/**
	 * A suggestion as it shows once checked: an unchecked guess is engine-checked now, on the caller's thread (the sidebar
	 * worker opening its detail or preview), and cached; the view picks the result up right after. Null when gone.
	 */
	public Suggestion checked(String key)
	{
		Suggestion s = view.get(key);
		if (s != null && s.isLean())
		{
			return checkedLean(s);
		}
		if (s == null || !s.isUnchecked())
		{
			return s;
		}
		LedgerSnapshot seen = engine.snapshot();
		Checked c = checks.get(s.getCheckId());
		if (!valid(c, s, k -> signature(seen, k)))
		{
			Suggestion raw = rescan(detectors(seen), s).get(s.getCheckId());
			if (raw == null || !detectorSure(raw))
			{
				return s; // it changed: the next pass shows what it is now
			}
			c = checkAndCache(raw, seen);
		}
		submit(this::republish);
		return applyCheck(s, c);
	}

	/**
	 * {@link #checked} of a lean backlog row: its full form (texts, labels, rules, records), rescanned from the item, as
	 * the view shows it: with its engine check (made now if it waits for one), or "not checked yet". Null when the
	 * rescan no longer finds it (the ledger changed: the next pass drops it).
	 */
	private Suggestion checkedLean(Suggestion s)
	{
		Suggestion raw = rescanned(s);
		if (raw == null)
		{
			return null;
		}
		if (!detectorSure(raw) || s.getCheckId() == null)
		{
			return raw;
		}
		String id = checkId(raw);
		Checked c = checks.get(id);
		if (s.isUnchecked())
		{
			LedgerSnapshot seen = engine.snapshot();
			if (!valid(c, raw, k -> signature(seen, k)))
			{
				c = checkAndCache(raw, seen);
			}
			submit(this::republish);
		}
		Suggestion out = c == null ? provisional(raw) : applyCheck(raw, c);
		return out.toBuilder().checkId(id).build();
	}

	/** The full form of a lean row, always rescanned (memoized for one snapshot like {@link #full}). */
	private Suggestion rescanned(Suggestion s)
	{
		LedgerSnapshot snap = engine.snapshot();
		String id = s.getCheckId() == null ? s.getKey() : s.getCheckId();
		synchronized (fullMemo)
		{
			Object[] m = fullMemo.get(id);
			if (m != null && m[0] == snap)
			{
				return (Suggestion) m[1];
			}
		}
		Suggestion f;
		try
		{
			f = full(s, detectors(snap), null, true);
		}
		catch (RuntimeException e)
		{
			log.warn("unresolved: rescanning item {} failed", s.getItemId(), e);
			return null;
		}
		synchronized (fullMemo)
		{
			fullMemo.put(id, new Object[]{snap, f});
		}
		return f;
	}

	/** Live suggestions newer than the last time the Unresolved view was opened. */
	public int newCount(AccountScope scope)
	{
		long seen = lastSeen();
		int n = 0;
		for (Suggestion s : suggestions(scope, true))
		{
			if (s.getAtMs() > seen)
			{
				n++;
			}
		}
		return n;
	}

	public void markSeen()
	{
		long now = opt.getClock().getAsLong();
		lastSeenLocal.set(now);
		if (opt.getSaveLastSeen() != null)
		{
			opt.getSaveLastSeen().accept(now);
		}
	}

	private long lastSeen()
	{
		return opt.getLastSeen() != null ? Math.max(opt.getLastSeen().getAsLong(), lastSeenLocal.get()) : lastSeenLocal.get();
	}

	// ================================================================== answers

	/** Records a choice would write (ids assigned), or a failure message. */
	@Value
	public static class Plan
	{
		String account;
		List<LedgerRecord> records;
		int[] items;
		String error;
		Choice choice;
	}

	public Plan plan(String key, String choiceId, String input, Origin origin, boolean pinned)
	{
		Suggestion s = view.get(key);
		if (s == null)
		{
			return new Plan(null, null, null, "Already sorted out", null);
		}
		s = full(s);
		if (s == null)
		{
			return new Plan(null, null, null, "This changed. Look at it again", null);
		}
		return plan(s, choiceId, input, origin, pinned);
	}

	/** {@link #plan(String, String, String, Origin, boolean)} of a suggestion (in the view or not). */
	private Plan plan(Suggestion s, String choiceId, String input, Origin origin, boolean pinned)
	{
		return plan(s, choiceId, input, origin, pinned, opt.getIds());
	}

	/** A plan needs the records of the choice: a slimmed backlog suggestion is found again first ({@link #full}). */
	private Plan plan(Suggestion s, String choiceId, String input, Origin origin, boolean pinned, Supplier<String> ids)
	{
		s = full(s);
		if (s == null)
		{
			return new Plan(null, null, null, "This changed. Look at it again", null);
		}
		String key = s.getKey();
		Choice c = s.choice(choiceId);
		if (c == null)
		{
			return new Plan(null, null, null, "That answer isn't available any more", null);
		}
		long now = opt.getClock().getAsLong();
		List<LedgerRecord> templates;
		String account = c.getAccount();
		if (c.isLeave())
		{
			templates = Collections.singletonList(Guesses.dismiss(s.getAccount(), s.getItemId(), key));
			account = s.getAccount();
		}
		else if (c.getInput() == Choice.Input.COST)
		{
			Long each = parseGp(input);
			if (each == null || each < 0)
			{
				return new Plan(null, null, null, "Enter a gp amount, like 1.4b or 12,000", c);
			}
			templates = Collections.singletonList(Guesses.opening(s.getAccount(), s.getItemId(), s.getQty(), each * s.getQty(), s.getAtMs() - 1));
			account = s.getAccount();
		}
		else if (c.getInput() == Choice.Input.ACCOUNT)
		{
			Plan p = fromAccount(s, input);
			if (p.getError() != null)
			{
				return p;
			}
			templates = p.getRecords();
			account = p.getAccount();
		}
		else
		{
			templates = c.getRecords();
		}
		if (templates.isEmpty())
		{
			return new Plan(null, null, null, "Nothing to apply", c);
		}
		return new Plan(account, Guesses.finish(templates, key, ids, now, origin, pinned), c.getItems(), null, c);
	}

	private Plan fromAccount(Suggestion s, String input)
	{
		if (input == null || input.trim().isEmpty())
		{
			return new Plan(null, null, null, "Enter the other account's name", null);
		}
		String want = input.trim().toLowerCase(Locale.ROOT);
		LedgerSnapshot snap = engine.snapshot();
		for (String a : snap.getPositions().keySet())
		{
			String name = opt.getAccountNames().apply(a);
			if (a.equals(s.getAccount()) || name == null || !name.toLowerCase(Locale.ROOT).equals(want))
			{
				continue;
			}
			LedgerPosition p = snap.position(a, s.getItemId());
			List<LedgerRecord> out = new ArrayList<>();
			long need = s.getQty();
			if (p != null)
			{
				for (Ledger.OpenUnits u : p.getOpenLots())
				{
					if (need <= 0)
					{
						break;
					}
					if (u.availableAt < s.getAtMs())
					{
						long n = Math.min(need, u.qty());
						out.add(Guesses.transfer(a, s.getAccount(), s.getItemId(), u.ref, u.from, u.from + n, s.getAtMs() - 1));
						need -= n;
					}
				}
			}
			if (out.isEmpty())
			{
				return new Plan(null, null, null, name + " holds no " + s.getItemName() + " bought before the sale", null);
			}
			return new Plan(a, out, new int[]{s.getItemId()}, null, null);
		}
		return new Plan(null, null, null, "No account named " + input.trim(), null);
	}

	/** What a choice would do (engine preview: exact, on a copy). */
	public Preview preview(String key, String choiceId, String input)
	{
		Plan p = plan(key, choiceId, input, Origin.SUGGESTION, true);
		if (p.getError() != null)
		{
			return null;
		}
		return engine.previewAll(p.getAccount(), p.getRecords(), p.getItems()).join();
	}

	/**
	 * What "Always do this…" would change in the past: the rule applied to future and past data, previewed. Null when the
	 * choice has no rule. For dismiss rules, only the count of open suggestions it would hide.
	 */
	public RuleEffect ruleEffect(String key, String choiceId)
	{
		Suggestion v = view.get(key);
		Suggestion s = v != null && v.isLean() ? rescanned(v) : v;
		Choice c = s == null ? null : s.choice(choiceId);
		if (c == null || c.getRule() == null)
		{
			return null;
		}
		if (c.getRule().isDismiss())
		{
			int n = 0;
			for (Suggestion o : view.getSuggestions())
			{
				if (!o.getKey().equals(key) && o.getDetector().equals(c.getRule().getWhen().getDetector())
					&& c.getRule().getWhen().getItems().contains(o.getItemId()) && o.getAccount().equals(s.getAccount()))
				{
					n++;
				}
			}
			return new RuleEffect(c.getRuleText(), n, 0, 0);
		}
		long now = opt.getClock().getAsLong();
		List<LedgerRecord> r = Guesses.finish(Collections.singletonList(Guesses.rule(s.getAccount(), c.getRule(), ApplyTo.FUTURE_AND_PAST,
			now)), key, opt.getIds(), now, Origin.USER, true);
		Preview p = engine.previewAll(s.getAccount(), r, c.getItems()).join();
		return new RuleEffect(c.getRuleText(), p.getRemoved().size(), p.getProfitDelta(), p.getAdded().size());
	}

	@Value
	public static class RuleEffect
	{
		String text;
		/** Past rows it would change (transactions replaced, or suggestions hidden for dismiss rules). */
		int pastMatches;
		long pastProfitDelta;
		int added;
	}

	/**
	 * Applies one choice. {@code always}: also a standing rule (future only unless {@code alsoPast}). The answer and its
	 * rule are one answer, all or nothing: when the rule can't be written, the answer is taken back, the row stays, and
	 * an {@link AnswerException} says so.
	 */
	public Applied accept(String key, String choiceId, String input, boolean always, boolean alsoPast)
	{
		Suggestion s = view.get(key);
		Plan p = plan(key, choiceId, input, Origin.SUGGESTION, true);
		if (p.getError() != null)
		{
			throw new AnswerException(p.getError());
		}
		List<Applied.Batch> batches = new ArrayList<>();
		batches.add(new Applied.Batch(p.getAccount(), p.getRecords(), p.getItems()));
		if (always && p.getChoice() != null && p.getChoice().getRule() != null)
		{
			long now = opt.getClock().getAsLong();
			List<LedgerRecord> rule = Guesses.finish(Collections.singletonList(Guesses.rule(s.getAccount(), p.getChoice().getRule(),
				alsoPast ? ApplyTo.FUTURE_AND_PAST : ApplyTo.FUTURE, now)), key, opt.getIds(), now, Origin.USER, true);
			batches.add(new Applied.Batch(s.getAccount(), rule, p.getChoice().getItems()));
		}
		List<LedgerEngine.Group> groups = new ArrayList<>();
		for (Applied.Batch b : batches)
		{
			groups.add(new LedgerEngine.Group(b.getAccount(), b.getRecords(), items(b.getItems())));
		}
		Failure f = runAll(groups, k -> {
			Applied.Batch b = batches.get(k);
			return new LedgerEngine.Group(b.getAccount(), Guesses.revert(b.getRecords(), opt.getClock().getAsLong()), items(b.getItems()));
		});
		if (f != null)
		{
			rescanAfter(batches);
			throw new AnswerException(f.lost == 0 ? f.cause + (f.undone > 0 ? ". Nothing was changed" : "")
				: "Couldn't apply all of it (" + f.cause + "): " + f.lost + " of " + batches.size() + " parts stay applied");
		}
		long delta = 0;
		for (int k = 0; k < groups.size(); k++)
		{
			delta += groups.get(k).getPreview() == null ? 0 : groups.get(k).getPreview().getProfitDelta();
			remember(batches.get(k).getRecords());
		}
		hide(Collections.singleton(key));
		return new Applied(batches, delta, 1);
	}

	/** "Leave unresolved" / the cross on a row: a dismissal under the suggestion's key. */
	public Applied dismiss(String key)
	{
		return accept(key, AnswerId.LEAVE, null, false, false);
	}

	/** Keeps the movements an answer wrote (undo from "Resolved this month" deletes them without reloading). */
	private void remember(List<LedgerRecord> records)
	{
		for (LedgerRecord r : records)
		{
			if (r instanceof MovementRecord)
			{
				movements.put(((MovementRecord) r).getId(), (MovementRecord) r);
			}
		}
	}

	/** Why {@link #runAll} failed: the first error, how many written groups it took back, and how many it couldn't. */
	private static final class Failure
	{
		final String cause;
		final int undone;
		final int lost;

		Failure(String cause, int undone, int lost)
		{
			this.cause = cause;
			this.undone = undone;
			this.lost = lost;
		}
	}

	/**
	 * Writes {@code groups} in order as one change, all or nothing ({@link #run}): when one can't be written, every group
	 * already written is put back with its inverse ({@code inverse} of its index, last first). Null when everything was
	 * written; otherwise what failed, and how many written groups couldn't be put back (normally none).
	 */
	private Failure runAll(List<LedgerEngine.Group> groups, IntFunction<LedgerEngine.Group> inverse)
	{
		RuntimeException failure = run(groups);
		if (failure == null)
		{
			return null;
		}
		List<LedgerEngine.Group> back = new ArrayList<>();
		for (int k = groups.size() - 1; k >= 0; k--)
		{
			if (groups.get(k).isCommitted())
			{
				back.add(inverse.apply(k));
			}
		}
		if (!back.isEmpty())
		{
			log.warn("an answer failed after {} of {} parts; taking them back", back.size(), groups.size(), failure);
		}
		RuntimeException again = back.isEmpty() ? null : run(back);
		int lost = 0;
		for (LedgerEngine.Group g : back)
		{
			lost += g.isCommitted() ? 0 : 1;
		}
		if (again != null)
		{
			log.warn("taking back a written part failed", again);
		}
		return new Failure(message(failure), back.size(), lost);
	}

	/**
	 * Undoes an answer: its decisions are reverted, its movements deleted (one engine group per batch of the answer, last
	 * first, each recalculated off the ledger thread and written in slices, {@link #BULK_CHUNK} at a time). All or
	 * nothing (review B6): when a batch can't be reverted, the batches already reverted are put back, so the answer stays
	 * exactly as it was, and an {@link AnswerException} says so.
	 */
	public void undo(Applied a)
	{
		long now = opt.getClock().getAsLong();
		List<Applied.Batch> bs = new ArrayList<>(a.getBatches());
		Collections.reverse(bs);
		List<LedgerEngine.Group> undo = new ArrayList<>();
		for (Applied.Batch b : bs)
		{
			undo.add(new LedgerEngine.Group(b.getAccount(), Guesses.revert(b.getRecords(), now), items(b.getItems())));
		}
		try
		{
			Failure f = runAll(undo, k -> {
				Applied.Batch b = bs.get(k);
				return new LedgerEngine.Group(b.getAccount(), Guesses.restore(b.getRecords(), opt.getClock().getAsLong()), items(b.getItems()));
			});
			if (f != null)
			{
				throw new AnswerException(f.lost == 0 ? "Couldn't undo (" + f.cause + "). Nothing was changed"
					: "Couldn't undo all of it (" + f.cause + "): " + f.lost + " of " + bs.size() + " parts stay undone");
			}
		}
		finally
		{
			rescanAfter(a.getBatches());
		}
	}

	/**
	 * Writes engine groups whatever their effect (an undo, or putting one back), {@link #BULK_CHUNK} at a time. Returns
	 * the first failure (the groups not written then have no {@code committed} flag), or null.
	 */
	private RuntimeException run(List<LedgerEngine.Group> groups)
	{
		RuntimeException first = null;
		for (int i = 0; i < groups.size(); i += BULK_CHUNK)
		{
			List<LedgerEngine.Group> chunk = groups.subList(i, Math.min(groups.size(), i + BULK_CHUNK));
			try
			{
				engine.prepare(chunk, KEEP_LINES);
				engine.commit(chunk, false);
			}
			catch (RuntimeException e)
			{
				first = first == null ? e : first;
			}
			for (LedgerEngine.Group g : chunk)
			{
				if (!g.isCommitted() && first == null)
				{
					first = g.getError() != null ? g.getError() : new IllegalStateException("not written");
				}
			}
			if (first != null)
			{
				break;
			}
		}
		return first;
	}

	private static int[] items(int[] items)
	{
		return items == null ? new int[0] : items;
	}

	private static String message(Throwable e)
	{
		Throwable c = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
		return c.getMessage() == null ? c.getClass().getSimpleName() : c.getMessage();
	}

	/** Rescans the items an answer touched (another pass may otherwise keep showing what it saw before). */
	private void rescanAfter(List<Applied.Batch> batches)
	{
		Set<Integer> its = new TreeSet<>();
		for (Applied.Batch b : batches)
		{
			for (int i : items(b.getItems()))
			{
				its.add(i);
			}
		}
		if (!its.isEmpty())
		{
			submit(() -> rescanItems(its));
		}
	}

	/** Rescans some items (and the products made from them) on every account, then the long-held pass. */
	private void rescanItems(Set<Integer> its)
	{
		if (!fullDone)
		{
			return;
		}
		LedgerSnapshot snap = engine.snapshot();
		Set<Integer> dirty = new TreeSet<>(its);
		if (opt.getRecipes() != null)
		{
			for (int i : its)
			{
				dirty.addAll(opt.getRecipes().productsUsing(i));
			}
		}
		Detectors d = detectors(snap);
		rescan(d, snap, dirty);
		phase2(d, null);
		collect(d);
		publish(snap);
	}

	/** The sure guesses ("Accept N sure guesses"): engine-checked recipe and decant guesses only, live or pre-2.0. */
	public List<Suggestion> sure(AccountScope scope, boolean live)
	{
		List<Suggestion> out = new ArrayList<>();
		for (Suggestion s : suggestions(scope, live))
		{
			if (Det.bulkSure(s.getDetector()) && s.getConfidence() == Confidence.SURE && s.hasGuess())
			{
				out.add(s);
			}
		}
		return out;
	}

	/** One suggestion's planned answer in a bulk. */
	private static final class Planned
	{
		final Suggestion s;
		final Plan plan;

		Planned(Suggestion s, Plan plan)
		{
			this.s = s;
			this.plan = plan;
		}
	}

	/** One guess's own engine preview, as far as a batch check needs it. */
	private static final class Effect
	{
		final long profit;
		final long unresolvedQty;

		Effect(long profit, long unresolvedQty)
		{
			this.profit = profit;
			this.unresolvedQty = unresolvedQty;
		}
	}

	/**
	 * A bulk answer checked by the engine before anything is written ({@link #checkSure}, {@link #checkBulk}): the groups
	 * that will be applied, each exactly as previewed, and what was left for a one-by-one answer.
	 */
	public static final class SureBatch
	{
		/** Answers that will be applied, in groups (engine components) that never change each other's result. */
		final List<List<Planned>> groups;
		/**
		 * Each group's engine check ({@link LedgerEngine#prepare}), same order: the apply writes it as checked, adopting the
		 * recalculated component when it was kept and nothing touched it since (check once, not twice).
		 */
		final List<LedgerEngine.Group> prepared;
		@Getter
		final List<Suggestion> accepted;
		/** Answers left for a one-by-one answer: they change each other's result, or failed the check. */
		@Getter
		final List<Suggestion> needsLook;
		/** Exact profit change of applying {@link #accepted} (the engine previews of its groups). */
		@Getter
		final long profitDelta;
		/** The checks each guess passed with, by key: the batch holds while they do ({@link #sureBatch}). */
		final Map<String, Checked> basis;

		SureBatch(List<List<Planned>> groups, List<LedgerEngine.Group> prepared, List<Suggestion> needsLook, long profitDelta)
		{
			this(groups, prepared, needsLook, profitDelta, Collections.emptyMap());
		}

		SureBatch(List<List<Planned>> groups, List<LedgerEngine.Group> prepared, List<Suggestion> needsLook, long profitDelta,
			Map<String, Checked> basis)
		{
			this.groups = groups;
			this.prepared = prepared;
			List<Suggestion> acc = new ArrayList<>();
			groups.forEach(g -> g.forEach(p -> acc.add(p.s)));
			this.accepted = Collections.unmodifiableList(acc);
			this.needsLook = Collections.unmodifiableList(needsLook);
			this.profitDelta = profitDelta;
			this.basis = basis;
		}

		/** Drops the recalculated components the check kept (memory): the apply then checks each group again. */
		void release()
		{
			prepared.forEach(LedgerEngine.Group::release);
		}
	}

	/** Groups larger than this aren't checked guess by guess when they interact: they are left for a look instead. */
	static final int MAX_GREEDY = 128;
	/**
	 * Journal lines of the components a check keeps for its apply (memory, a few MB): past it, a group is checked again
	 * when it is written. A bulk answer goes through its groups {@link #BULK_CHUNK} at a time, so this rarely binds.
	 */
	static final long KEEP_LINES = 60_000;
	/** Groups a bulk answer checks then writes at a time (its progress steps). */
	static final int BULK_CHUNK = 48;

	/**
	 * Checks a bulk of sure guesses as a batch (review B5). Guesses are grouped by engine component (items that are
	 * recalculated together), so groups never change each other's result. Each group is previewed as a whole: when its
	 * effect is the sum of its guesses' own effects (and it leaves no new missing buy or unknown profit) it is kept as
	 * is; otherwise its guesses are added one at a time in sale order and a guess whose effect changes once the earlier
	 * ones are in is left for a look. Guesses that don't pass the one-guess check either are left for a look too. A
	 * guess's own check is reused from the cache while its items are unchanged (the lazy checks already ran it).
	 */
	public SureBatch checkSure(List<Suggestion> targets)
	{
		List<Suggestion> sorted = new ArrayList<>(targets);
		sorted.sort(Comparator.comparingLong(Suggestion::getAtMs).thenComparing(Suggestion::getKey));
		List<Suggestion> needsLook = new ArrayList<>();
		Map<String, Effect> alone = new HashMap<>();
		Map<String, Checked> basis = new HashMap<>();
		List<Planned> planned = new ArrayList<>();
		LedgerSnapshot now = engine.snapshot();
		Detectors det = detectors(now);
		Map<String, Map<String, Suggestion>> memo = new HashMap<>();
		for (Suggestion s : sorted)
		{
			if (s.guess() == null)
			{
				needsLook.add(s);
				continue;
			}
			Checked k = s.getCheckId() == null ? null : checks.get(s.getCheckId());
			if (k != null && k.problem == null && k.previewDelta != null && k.holds(now))
			{
				Plan p = plan(full(s, det, memo), s.getGuessChoice(), null, Origin.BULK, false);
				if (p.getError() != null)
				{
					needsLook.add(s);
					continue;
				}
				alone.put(s.getKey(), new Effect(k.previewDelta, k.unresolvedQtyDelta));
				basis.put(s.getCheckId(), k);
				planned.add(new Planned(s, p));
				continue;
			}
			Suggestion fs = full(s, det, memo);
			Check c = fs == null ? null : check(fs, opt.getIds());
			if (c == null || c.problem != null)
			{
				needsLook.add(s);
				continue;
			}
			alone.put(s.getKey(), new Effect(c.preview.getProfitDelta(), c.preview.getUnresolvedQtyDelta()));
			planned.add(new Planned(s, c.plan));
		}
		List<List<Planned>> all = groups(planned);
		List<LedgerEngine.Group> checked = engineGroups(all);
		engine.prepare(checked, KEEP_LINES);
		List<List<Planned>> groups = new ArrayList<>();
		List<LedgerEngine.Group> prepared = new ArrayList<>();
		long total = 0;
		for (int gi = 0; gi < all.size(); gi++)
		{
			List<Planned> g = all.get(gi);
			LedgerEngine.Group eg = checked.get(gi);
			Preview whole = eg.getPreview();
			if (whole != null && adds(g, whole, alone))
			{
				groups.add(g);
				prepared.add(eg);
				total += whole.getProfitDelta();
				continue;
			}
			eg.release();
			if (g.size() > MAX_GREEDY)
			{
				g.forEach(p -> needsLook.add(p.s));
				continue;
			}
			// guess by guess: keep the ones whose effect doesn't depend on the guesses kept before them
			List<Planned> kept = new ArrayList<>();
			LedgerEngine.Group keptCheck = null;
			long profit = 0, unresolved = 0;
			int unknown = 0;
			for (Planned p : g)
			{
				List<Planned> with = new ArrayList<>(kept);
				with.add(p);
				LedgerEngine.Group w = previewGroup(with);
				Preview pv = w.getPreview();
				Effect own = alone.get(p.s.getKey());
				if (pv != null && pv.getProfitDelta() - profit == own.profit && pv.getUnresolvedQtyDelta() - unresolved == own.unresolvedQty
					&& unknownProfit(pv.getAdded()) - unknownProfit(pv.getRemoved()) <= unknown && !losesPairs(pv))
				{
					kept.add(p);
					if (keptCheck != null)
					{
						keptCheck.release();
					}
					keptCheck = w;
					profit = pv.getProfitDelta();
					unresolved = pv.getUnresolvedQtyDelta();
					unknown = unknownProfit(pv.getAdded()) - unknownProfit(pv.getRemoved());
				}
				else
				{
					w.release();
					needsLook.add(p.s);
				}
			}
			if (!kept.isEmpty())
			{
				groups.add(kept);
				prepared.add(keptCheck);
				total += profit;
			}
		}
		return new SureBatch(groups, prepared, needsLook, total, basis);
	}

	/** True when a group's preview is the sum of its guesses' own previews, with no new unknown profit or missing buy. */
	private static boolean adds(List<Planned> g, Preview all, Map<String, Effect> alone)
	{
		long profit = 0, unresolved = 0;
		for (Planned p : g)
		{
			Effect own = alone.get(p.s.getKey());
			profit += own.profit;
			unresolved += own.unresolvedQty;
		}
		return all.getProfitDelta() == profit && all.getUnresolvedQtyDelta() == unresolved
			&& unknownProfit(all.getAdded()) <= unknownProfit(all.getRemoved()) && !losesPairs(all);
	}

	/**
	 * True when a preview leaves some sale with fewer paired units than before: a new (or bigger) missing buy, even if
	 * other sales get paired meanwhile. Sold units are the outputs of transactions, by fill.
	 */
	static boolean losesPairs(Preview pv)
	{
		Map<String, Long> net = new HashMap<>();
		for (TransactionRecord t : pv.getAdded())
		{
			for (com.flippingutilities.v2.model.Leg l : t.getOutputs())
			{
				net.merge(l.getRef(), l.qty(), Long::sum);
			}
		}
		for (TransactionRecord t : pv.getRemoved())
		{
			for (com.flippingutilities.v2.model.Leg l : t.getOutputs())
			{
				net.merge(l.getRef(), -l.qty(), Long::sum);
			}
		}
		for (Map.Entry<String, Long> e : net.entrySet())
		{
			if (e.getValue() < 0 && Refs.isFill(e.getKey()))
			{
				return true;
			}
		}
		return false;
	}

	/** A preview a bulk may write as is: it adds no unknown profit and takes no paired units from any sale. */
	static boolean clean(Preview pv)
	{
		return pv != null && unknownProfit(pv.getAdded()) <= unknownProfit(pv.getRemoved()) && !losesPairs(pv);
	}

	/** Each group's answers as one engine group (one batch on its component). */
	private static List<LedgerEngine.Group> engineGroups(List<List<Planned>> groups)
	{
		List<LedgerEngine.Group> out = new ArrayList<>(groups.size());
		for (List<Planned> g : groups)
		{
			out.add(engineGroup(g));
		}
		return out;
	}

	private static LedgerEngine.Group engineGroup(List<Planned> g)
	{
		List<LedgerRecord> recs = new ArrayList<>();
		Set<Integer> its = new TreeSet<>();
		for (Planned p : g)
		{
			recs.addAll(p.plan.getRecords());
			for (int i : items(p.plan.getItems()))
			{
				its.add(i);
			}
		}
		return new LedgerEngine.Group(g.get(0).plan.getAccount(), recs, its.stream().mapToInt(Integer::intValue).toArray());
	}

	/** One group's engine check, kept for its apply (its preview is null when the ledger refuses it). */
	private LedgerEngine.Group previewGroup(List<Planned> g)
	{
		LedgerEngine.Group eg = engineGroup(g);
		engine.prepare(Collections.singletonList(eg), KEEP_LINES);
		return eg;
	}

	/**
	 * Applies a checked batch ({@link #checkSure}, {@link #checkBulk}): group by group, each exactly what was previewed.
	 * One undoable unit. A group the ledger changed since its check (a live trade) is checked again and written only if
	 * its effect is the same; otherwise nothing of it is written and it stays in the view.
	 */
	public Applied acceptSure(SureBatch b, String label)
	{
		return applyGroups(b, b.accepted.size() + b.needsLook.size(), label);
	}

	// ------------------------------------------------------------------ "Accept N sure guesses" ahead of the click

	/** Batch checks of sure-guess sets, by their keys, computed in the background so the buttons show checked numbers. */
	private final Map<Set<String>, SureBatch> batches = new ConcurrentHashMap<>();
	private final Set<Set<String>> batchQueued = ConcurrentHashMap.newKeySet();

	/**
	 * The batch check of these sure guesses (what "Accept N sure guesses" or "Use each sure guess" would write), when it is
	 * done and still holds: same guesses, each with the same check, their items unchanged since. Otherwise null, and the
	 * check is queued on the {@code flipping-unresolved-check} thread (inline: run now). The buttons show its numbers
	 * only (review m1): never a count or a profit the click wouldn't write.
	 */
	public SureBatch sureBatch(List<Suggestion> sure)
	{
		if (sure.isEmpty())
		{
			return new SureBatch(Collections.emptyList(), Collections.emptyList(), Collections.emptyList(), 0);
		}
		Set<String> keys = new HashSet<>();
		sure.forEach(s -> keys.add(s.getCheckId() == null ? s.getKey() : s.getCheckId()));
		SureBatch b = batches.get(keys);
		if (b != null && holds(b, keys))
		{
			return b;
		}
		if (checkThread == null)
		{
			b = checkSure(sure);
			remember(keys, b);
			return holds(b, keys) ? b : null;
		}
		if (batchQueued.add(keys))
		{
			List<Suggestion> copy = new ArrayList<>(sure);
			try
			{
				checkThread.execute(() -> {
					try
					{
						remember(keys, checkSure(copy));
						submit(this::republish); // the screens refresh on the view's version
					}
					catch (RuntimeException e)
					{
						log.warn("unresolved: batch check of sure guesses failed", e);
					}
					finally
					{
						batchQueued.remove(keys);
					}
				});
			}
			catch (java.util.concurrent.RejectedExecutionException e)
			{
				batchQueued.remove(keys); // closed
			}
		}
		return null;
	}

	private void remember(Set<String> keys, SureBatch b)
	{
		// kept for the labels, maybe long before a click: not the recalculated components (memory)
		b.release();
		if (batches.size() > 64)
		{
			batches.clear();
		}
		batches.put(keys, b);
	}

	/** A batch holds while every guess still has the check it was computed with, on unchanged items. */
	private boolean holds(SureBatch b, Set<String> keys)
	{
		if (b.basis.size() != keys.size())
		{
			return false; // some guesses were checked in the batch itself (not cached): it only serves the click that made it
		}
		LedgerSnapshot now = engine.snapshot();
		for (String k : keys)
		{
			Checked c = b.basis.get(k);
			if (c == null || checks.get(k) != c || !c.holds(now))
			{
				return false;
			}
		}
		return true;
	}

	// ------------------------------------------------------------------ bulk answers

	/** A bulk's planned answers, before the engine checks them. */
	private static final class Plans
	{
		final List<Planned> planned = new ArrayList<>();
		final List<Suggestion> needsLook = new ArrayList<>();
		int asked;
	}

	/**
	 * Applies the same choice to many suggestions (a backlog group's bulk answer) as one undoable unit: unpinned bulk
	 * decisions (records.md §10.1), one engine batch per engine component, each checked first ({@link #checkBulk}) so
	 * what is written is exactly what was previewed, with no new unknown profit and no new missing buy (review N5).
	 * Sales already covered by a leftover of an earlier recipe batch in the same run are skipped (the leftover pays them).
	 * <p>
	 * The groups are checked then written {@link #BULK_CHUNK} at a time: groups never change each other's result, so this
	 * writes exactly what checking all of them first would, each group's check is adopted by its write (one recalculation
	 * per component, not two), and only a chunk's recalculated components are held at once. The recalculations run on
	 * this thread; the ledger thread only reads and writes, a slice at a time, so live trades keep their pace.
	 */
	public Applied bulk(List<Suggestion> targets, Function<Suggestion, String> choiceOf, String label)
	{
		AtomicReference<BulkProgress> progress = track(new BulkProgress(label, 0, targets.size()));
		try
		{
			return bulk(targets, choiceOf, label, progress);
		}
		finally
		{
			running.remove(progress);
		}
	}

	/**
	 * {@link #bulk}, reporting to {@code progress}. A failure after some groups were written (the journal, a closed
	 * engine) stops it: what was written is returned (with its undo) and the rest counts as refused. A failure before
	 * anything was written is thrown.
	 */
	private Applied bulk(List<Suggestion> targets, Function<Suggestion, String> choiceOf, String label,
		AtomicReference<BulkProgress> progress)
	{
		List<Applied.Batch> batches = new ArrayList<>();
		Set<String> written = new HashSet<>();
		try
		{
			Plans p = plan(targets, choiceOf);
			List<List<Planned>> all = groups(p.planned);
			List<Suggestion> needsLook = new ArrayList<>(p.needsLook);
			long[] sums = new long[2]; // written profit, groups refused
			long previewed = 0;
			int done = 0;
			progress.set(new BulkProgress(label, 0, p.planned.size()));
			for (int i = 0; i < all.size(); i += BULK_CHUNK)
			{
				List<List<Planned>> chunk = all.subList(i, Math.min(all.size(), i + BULK_CHUNK));
				try
				{
					SureBatch b = checkGroups(chunk, needsLook, KEEP_LINES);
					previewed += b.profitDelta;
					write(b, batches, written, sums);
				}
				catch (RuntimeException e)
				{
					if (batches.isEmpty())
					{
						throw e;
					}
					log.warn("bulk answer stopped after {} of {} suggestions", done, p.planned.size(), e);
					sums[1] += p.planned.size() - done; // this chunk and the rest: not written
					break;
				}
				for (List<Planned> g : chunk)
				{
					done += g.size();
				}
				progress.set(new BulkProgress(label, done, p.planned.size()));
			}
			return new Applied(batches, sums[0], written.size(), p.asked, (int) sums[1], needsLook.size(), previewed);
		}
		finally
		{
			hide(written);
			rescanAfter(batches);
		}
	}

	/**
	 * The check-then-apply of every bulk answer (review N5): plans each answer, groups the plans by engine component and
	 * previews each group. A group whose preview adds no unknown profit and takes no paired units from any sale
	 * ({@link #clean}) is kept whole; otherwise its answers are added one at a time in sale order, keeping each one that
	 * leaves the running preview clean (groups over {@link #MAX_GREEDY} are left for a look instead). Sure recipe and
	 * decant guesses keep their stricter check ({@link #checkSure}).
	 */
	public SureBatch checkBulk(List<Suggestion> targets, Function<Suggestion, String> choiceOf)
	{
		Plans p = plan(targets, choiceOf);
		List<Suggestion> needsLook = new ArrayList<>(p.needsLook);
		return checkGroups(groups(p.planned), needsLook, KEEP_LINES);
	}

	/** Plans each answer of a bulk (a sale an earlier recipe batch's leftover already pays is skipped). */
	private Plans plan(List<Suggestion> targets, Function<Suggestion, String> choiceOf)
	{
		Plans out = new Plans();
		for (Suggestion s : targets)
		{
			out.asked += choiceOf.apply(s) == null ? 0 : 1;
		}
		List<Suggestion> sorted = new ArrayList<>(targets);
		sorted.sort(Comparator.comparingLong(Suggestion::getAtMs).thenComparing(Suggestion::getKey));
		Map<String, Long> leftover = new HashMap<>();
		Detectors det = null;
		Map<String, Map<String, Suggestion>> memo = new HashMap<>();
		for (Suggestion s : sorted)
		{
			String choice = choiceOf.apply(s);
			if (choice == null)
			{
				continue;
			}
			if (det == null)
			{
				det = detectors(engine.snapshot());
			}
			Suggestion fs = view.get(s.getKey()) == null ? null : full(s, det, memo);
			if (fs == null)
			{
				continue; // sorted out or changed meanwhile
			}
			Choice c = fs.choice(choice);
			if (c != null && Det.RECIPE.equals(c.getId()) && !c.getRecords().isEmpty())
			{
				DecisionRecord d = (DecisionRecord) c.getRecords().get(0);
				String lk = s.getAccount() + "|" + s.getItemId() + "|" + d.getTree().getChildren().size() + "|" + d.getTree().batch();
				long have = leftover.getOrDefault(lk, 0L);
				if (have >= s.getQty())
				{
					leftover.put(lk, have - s.getQty());
					continue;
				}
				long makes = d.getTree().getProduced() > 0 ? d.getTree().getProduced() : d.getTree().batch();
				long units = s.getQty() - have;
				leftover.put(lk, makes > units ? makes - units : 0);
			}
			Plan p = plan(fs, choice, null, Origin.BULK, false);
			if (p.getError() != null)
			{
				out.needsLook.add(s);
				continue;
			}
			out.planned.add(new Planned(s, p));
		}
		return out;
	}

	/** {@link #checkBulk} on some groups of plans; {@code needsLook} gets what is left for a look. */
	private SureBatch checkGroups(List<List<Planned>> all, List<Suggestion> needsLook, long keepLines)
	{
		List<LedgerEngine.Group> checked = engineGroups(all);
		engine.prepare(checked, keepLines);
		List<List<Planned>> groups = new ArrayList<>();
		List<LedgerEngine.Group> prepared = new ArrayList<>();
		long total = 0;
		for (int gi = 0; gi < all.size(); gi++)
		{
			List<Planned> g = all.get(gi);
			LedgerEngine.Group eg = checked.get(gi);
			if (clean(eg.getPreview()))
			{
				groups.add(g);
				prepared.add(eg);
				total += eg.getPreview().getProfitDelta();
				continue;
			}
			eg.release();
			if (g.size() > MAX_GREEDY)
			{
				g.forEach(p -> needsLook.add(p.s));
				continue;
			}
			List<Planned> kept = new ArrayList<>();
			LedgerEngine.Group last = null;
			for (Planned p : g)
			{
				List<Planned> with = new ArrayList<>(kept);
				with.add(p);
				LedgerEngine.Group w = previewGroup(with);
				if (clean(w.getPreview()))
				{
					kept.add(p);
					if (last != null)
					{
						last.release();
					}
					last = w;
				}
				else
				{
					w.release();
					needsLook.add(p.s);
				}
			}
			if (!kept.isEmpty())
			{
				groups.add(kept);
				prepared.add(last);
				total += last.getPreview().getProfitDelta();
			}
		}
		return new SureBatch(groups, prepared, new ArrayList<>(needsLook), total);
	}

	/** Applies a checked batch as one answer: progress, then the written suggestions leave the view and are rescanned. */
	private Applied applyGroups(SureBatch b, int asked, String label)
	{
		int count = b.accepted.size();
		List<Applied.Batch> batches = new ArrayList<>();
		Set<String> written = new HashSet<>();
		long[] sums = new long[2];
		AtomicReference<BulkProgress> progress = track(new BulkProgress(label, 0, count));
		try
		{
			write(b, batches, written, sums);
		}
		finally
		{
			running.remove(progress);
			hide(written);
			rescanAfter(batches);
		}
		return new Applied(batches, sums[0], written.size(), asked, (int) sums[1], b.needsLook.size(), b.profitDelta);
	}

	/**
	 * Writes a checked batch's groups ({@link LedgerEngine#commit}), each exactly what its check previewed. A group the
	 * ledger changed since (it is checked again) and whose effect differs now is not written at all, never half-written:
	 * {@code sums[1]} counts its suggestions. {@code sums[0]} adds the profit written.
	 */
	private void write(SureBatch b, List<Applied.Batch> batches, Set<String> written, long[] sums)
	{
		List<LedgerEngine.Group> todo = new ArrayList<>();
		for (int gi = 0; gi < b.groups.size(); gi++)
		{
			LedgerEngine.Group eg = b.prepared.get(gi);
			if (eg.getPreview() == null)
			{
				// checked by a batch the engine no longer remembers: check it now, then write
				engine.prepare(Collections.singletonList(eg), KEEP_LINES);
			}
			todo.add(eg);
		}
		try
		{
			engine.commit(todo, true);
		}
		catch (RuntimeException e)
		{
			// the journal couldn't be written (or another client writes it): what was written stays, the rest is refused
			log.warn("bulk answer stopped: {}", e.getMessage());
		}
		for (int gi = 0; gi < b.groups.size(); gi++)
		{
			List<Planned> group = b.groups.get(gi);
			LedgerEngine.Group eg = todo.get(gi);
			if (!eg.isCommitted())
			{
				sums[1] += group.size();
				log.debug("bulk group refused: {}", eg.getError() == null ? "not written" : eg.getError().getMessage());
				continue;
			}
			Set<Integer> its = new TreeSet<>();
			for (Planned p : group)
			{
				for (int i : items(p.plan.getItems()))
				{
					its.add(i);
				}
			}
			batches.add(new Applied.Batch(eg.getAccount(), eg.getRecords(), its.stream().mapToInt(Integer::intValue).toArray()));
			remember(eg.getRecords());
			sums[0] += eg.getPreview().getProfitDelta();
			group.forEach(p -> written.add(p.s.getKey()));
		}
	}
	/**
	 * Runs {@link #bulk} in the background when it is large ({@link #runsInBackground}), else now. The callback gets
	 * either the result (with its undo) or, when it failed before writing anything, the failure (for a toast): exactly
	 * one of the two is non-null.
	 */
	public void bulkAsync(List<Suggestion> targets, Function<Suggestion, String> choiceOf, String label,
		java.util.function.BiConsumer<Applied, RuntimeException> done)
	{
		if (!runsInBackground(targets.size()))
		{
			Applied a;
			try
			{
				a = bulk(targets, choiceOf, label);
			}
			catch (RuntimeException e)
			{
				done.accept(null, e);
				return;
			}
			done.accept(a, null);
			return;
		}
		AtomicReference<BulkProgress> progress = track(new BulkProgress(label, 0, targets.size()));
		try
		{
			bulkThread.execute(() -> {
				Applied a = null;
				RuntimeException failure = null;
				try
				{
					a = bulk(targets, choiceOf, label, progress);
				}
				catch (RuntimeException e)
				{
					log.warn("bulk answer failed", e);
					failure = e;
				}
				finally
				{
					running.remove(progress);
				}
				done.accept(a, failure);
			});
		}
		catch (java.util.concurrent.RejectedExecutionException e)
		{
			running.remove(progress);
			done.accept(null, new AnswerException("Unresolved is stopping"));
		}
	}

	/**
	 * Planned answers grouped per account and engine component: plans whose items are recalculated together (or that
	 * share an item) end up in one group, one engine batch. Groups never change each other's result, so their previews
	 * add up and each group's apply is exactly its preview. Not split further: every batch of a component rebuilds the
	 * whole component anyway.
	 */
	private List<List<Planned>> groups(List<Planned> plans)
	{
		Map<String, List<Planned>> byAccount = new LinkedHashMap<>();
		for (Planned p : plans)
		{
			byAccount.computeIfAbsent(p.plan.getAccount(), k -> new ArrayList<>()).add(p);
		}
		List<List<Planned>> out = new ArrayList<>();
		for (Map.Entry<String, List<Planned>> e : byAccount.entrySet())
		{
			List<Planned> ps = e.getValue();
			Set<Integer> its = new TreeSet<>();
			for (Planned p : ps)
			{
				for (int i : items(p.plan.getItems()))
				{
					its.add(i);
				}
			}
			Map<Integer, Integer> compOf = new HashMap<>();
			List<Set<Integer>> comps = its.isEmpty() ? Collections.emptyList() : engine.components(e.getKey(), its).join();
			for (int c = 0; c < comps.size(); c++)
			{
				for (int i : comps.get(c))
				{
					compOf.put(i, c);
				}
			}
			int n = ps.size();
			int[] parent = new int[n];
			for (int i = 0; i < n; i++)
			{
				parent[i] = i;
			}
			Map<Integer, Integer> owner = new HashMap<>();
			for (int i = 0; i < n; i++)
			{
				for (int item : items(ps.get(i).plan.getItems()))
				{
					// an item outside every component (unknown to the ledger) groups by itself
					int key = compOf.containsKey(item) ? compOf.get(item) : -1 - item;
					Integer o = owner.putIfAbsent(key, i);
					if (o != null)
					{
						parent[find(parent, i)] = find(parent, o);
					}
				}
			}
			Map<Integer, List<Planned>> groups = new LinkedHashMap<>();
			for (int i = 0; i < n; i++)
			{
				groups.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(ps.get(i));
			}
			out.addAll(groups.values());
		}
		return out;
	}

	private static int find(int[] p, int i)
	{
		while (p[i] != i)
		{
			p[i] = p[p[i]];
			i = p[i];
		}
		return i;
	}

	// ================================================================== resolved this month

	/** One answered suggestion (several decisions may share its key). */
	@Value
	public static class Resolved
	{
		String key;
		String account;
		int itemId;
		String itemName;
		String what;
		long at;
		List<DecisionRecord> decisions;
	}

	/** Answers (and "leave unresolved") given this calendar month, newest first. */
	public List<Resolved> resolvedThisMonth(AccountScope scope)
	{
		long now = opt.getClock().getAsLong();
		YearMonth month = YearMonth.from(Instant.ofEpochMilli(now).atZone(opt.getZone()));
		Map<String, List<DecisionRecord>> byKey = new LinkedHashMap<>();
		for (DecisionRecord d : engine.snapshot().getAnswers())
		{
			if (d.getKey() == null || d.getType() == DecisionType.RULE || !scope.covers(d.getAccount()) && !anyCovered(scope, d))
			{
				continue;
			}
			long at = d.getModifiedAt() != null ? d.getModifiedAt() : d.getMadeAt();
			if (!YearMonth.from(Instant.ofEpochMilli(at).atZone(opt.getZone())).equals(month))
			{
				continue;
			}
			byKey.computeIfAbsent(d.getKey(), k -> new ArrayList<>()).add(d);
		}
		List<Resolved> out = new ArrayList<>();
		for (Map.Entry<String, List<DecisionRecord>> e : byKey.entrySet())
		{
			DecisionRecord d = e.getValue().get(0);
			int item = Det.itemOfKey(e.getKey());
			long at = d.getModifiedAt() != null ? d.getModifiedAt() : d.getMadeAt();
			out.add(new Resolved(e.getKey(), d.getAccount(), item, opt.getItemNames().apply(item), describe(d), at, e.getValue()));
		}
		out.sort(Comparator.comparingLong(Resolved::getAt).reversed().thenComparing(Resolved::getKey));
		return out;
	}

	private static boolean anyCovered(AccountScope scope, DecisionRecord d)
	{
		return d.getToAccount() != null && scope.covers(d.getToAccount());
	}

	private String describe(DecisionRecord d)
	{
		if (d.getType() == DecisionType.DISMISS)
		{
			return "Left unresolved";
		}
		switch (d.getOp())
		{
			case RECIPE:
				return "Made from parts";
			case MOVE:
				return d.getPool() == com.flippingutilities.v2.model.Pool.FLIP ? "Used Kept stock" : "Moved to " + d.getPool().label();
			case TRANSFER:
				return "Bought on " + opt.getAccountNames().apply(d.getAccount());
			case SWAP_REVERSE:
				return "Reverse flip";
			case WRITEOFF:
				return "consumed".equals(d.getReason()) ? "Used up" : Det.OUTSIDE.equals(d.getReason()) ? "Sold or used elsewhere" : "Marked as gone";
			case DELETE_TRADE:
				return "Removed a double count";
			case REMATCH:
				return "Recalculated";
			case NONE:
				return d.getRefs().isEmpty() ? "Left unresolved" : "Entered what it cost";
			default:
				return "Answered";
		}
	}

	/**
	 * Undoes an answer listed in "Resolved this month": its decisions are reverted and its movements deleted, one engine
	 * group per account. All or nothing, as {@link #undo}: when an account's part can't be written, the parts already
	 * written are put back and an {@link AnswerException} says so. The answer's item is scanned again either way.
	 */
	public void undoResolved(Resolved r)
	{
		long now = opt.getClock().getAsLong();
		// per account, what the answer wrote (as it is now) and the item it concerns
		Map<String, List<LedgerRecord>> byAccount = new LinkedHashMap<>();
		for (DecisionRecord d : r.getDecisions())
		{
			List<LedgerRecord> recs = byAccount.computeIfAbsent(d.getAccount(), k -> new ArrayList<>());
			for (String ref : d.getRefs())
			{
				if (Refs.isMovement(ref))
				{
					MovementRecord m = movement(d.getAccount(), r.getItemId(), Refs.id(ref));
					if (m != null)
					{
						recs.add(0, m);
					}
				}
			}
			recs.add(d);
		}
		List<Applied.Batch> batches = new ArrayList<>();
		List<LedgerEngine.Group> groups = new ArrayList<>();
		for (Map.Entry<String, List<LedgerRecord>> e : byAccount.entrySet())
		{
			int[] its = {r.getItemId()};
			batches.add(new Applied.Batch(e.getKey(), e.getValue(), its));
			groups.add(new LedgerEngine.Group(e.getKey(), Guesses.revert(e.getValue(), now), its));
		}
		try
		{
			Failure f = runAll(groups, k -> {
				Applied.Batch b = batches.get(k);
				return new LedgerEngine.Group(b.getAccount(), Guesses.restore(b.getRecords(), opt.getClock().getAsLong()), items(b.getItems()));
			});
			if (f != null)
			{
				throw new AnswerException(f.lost == 0 ? "Couldn't undo (" + f.cause + "). Nothing was changed"
					: "Couldn't undo all of it (" + f.cause + "): " + f.lost + " of " + groups.size() + " parts stay undone");
			}
		}
		finally
		{
			rescanAfter(batches);
		}
	}

	private MovementRecord movement(String account, int item, String id)
	{
		MovementRecord m = movements.get(id);
		if (m != null)
		{
			return m;
		}
		for (StoredRecord s : engine.itemHistory(account, item).join().getFacts())
		{
			if (s.getRecord() instanceof MovementRecord && id.equals(((MovementRecord) s.getRecord()).getId()))
			{
				m = (MovementRecord) s.getRecord();
			}
		}
		return m;
	}

	// ================================================================== hooks

	/**
	 * The suggestion about a sale, for W11's completion line ({@code [Flip] ... missing buy}): null until the detectors
	 * have looked at it.
	 */
	public Suggestion forSale(String account, int itemId, String tradeId)
	{
		for (String det : new String[]{Det.RECIPE, Det.DECANT, Det.CROSS_ACCOUNT, Det.MISSING_BUY})
		{
			Suggestion s = view.get(SuggestionRecord.key(det, itemId, Collections.singletonList(tradeId)));
			if (s != null && s.getAccount().equals(account))
			{
				return s;
			}
		}
		return null;
	}

	/** Parses "1.4b", "950m", "12k", "12,000" (gp). Null when unreadable. */
	public static Long parseGp(String s)
	{
		if (s == null)
		{
			return null;
		}
		String t = s.trim().toLowerCase(Locale.ROOT).replace(",", "").replace(" ", "").replace("gp", "");
		if (t.isEmpty())
		{
			return null;
		}
		long mult = 1;
		char last = t.charAt(t.length() - 1);
		if (last == 'k' || last == 'm' || last == 'b')
		{
			mult = last == 'k' ? 1_000L : last == 'm' ? 1_000_000L : 1_000_000_000L;
			t = t.substring(0, t.length() - 1);
		}
		try
		{
			return new java.math.BigDecimal(t).multiply(java.math.BigDecimal.valueOf(mult)).setScale(0, java.math.RoundingMode.HALF_UP)
				.longValueExact();
		}
		catch (NumberFormatException | ArithmeticException e)
		{
			return null;
		}
	}

	/** A failed answer, with a message for the toast. */
	public static final class AnswerException extends RuntimeException
	{
		public AnswerException(String message)
		{
			super(message);
		}
	}

	static String gp(long v)
	{
		return UiFormat.gp(v);
	}
}
