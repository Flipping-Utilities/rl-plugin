package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.PriceSource;
import com.flippingutilities.v2.unresolved.UnresolvedService.Applied;
import com.flippingutilities.v2.unresolved.UnresolvedService.Options;
import com.flippingutilities.v2.unresolved.UnresolvedService.PassStats;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.IntFunction;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import static com.flippingutilities.v2.unresolved.AnswerService.items;
import static com.flippingutilities.v2.unresolved.GuessVerifier.checkId;
import static com.flippingutilities.v2.unresolved.GuessVerifier.detectorSure;
import static com.flippingutilities.v2.unresolved.GuessVerifier.removalId;

/**
 * Phase 1 and phase 2 of the review queue: the first full pass (with the {@link PassCache}), an incremental pass per
 * ledger snapshot, the rescans after an answer, and the full form of lean backlog rows ({@link #full}).
 * <p>
 * Threads: the scan state ({@link #phase1}, {@link #reads}, {@link #phase2}, the pass cache run, the measurements) is
 * written on the {@code flipping-unresolved} detector thread only ({@link #submit}; the caller's thread for an inline
 * service: tests, measurements). What other threads read is volatile and replaced whole ({@link #signatures},
 * {@link #lastClaims}, {@link #passStats}, {@link #lastIncremental}) or concurrent ({@link #legacyUntil}, the counters).
 * {@link #full}, {@link #rescanned} and {@link #detectors} run on any thread (the sidebar worker, the bulk and check
 * threads): each call builds its own {@link Detectors}, and the full forms they rebuild are shared under
 * {@link #fullMemo}'s lock.
 */
@Slf4j
final class ScanCoordinator
{
	private final LedgerEngine engine;
	private final Options opt;
	/** The detector thread ({@code flipping-unresolved}); null for an inline service. */
	private final ExecutorService thread;
	private final SuggestionStore suggestions;
	/** Wired once by the service's constructor (the scan and the checks read each other's state). */
	private GuessVerifier verifier;
	private final AtomicReference<LedgerSnapshot> pending = new AtomicReference<>();
	private final AtomicBoolean scheduled = new AtomicBoolean();
	private final java.util.function.Consumer<LedgerSnapshot> listener = this::onSnapshot;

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
	volatile Map<AccountItem, Long> signatures = Collections.emptyMap();
	private boolean fullDone;
	/** Items a detector failed on (skipped), since start. */
	final AtomicLong scanErrors = new AtomicLong();
	private long fullMs;
	private int fullItems;
	/** Measurements: detector -> total ms, and loads. */
	final Map<String, Long> detectorCounts = new TreeMap<>();
	long producedSkipped;
	/** Item loads and their time: the detector thread, the sidebar worker, the bulk and check threads all load. */
	final LongAdder loads = new LongAdder();
	final LongAdder loadMicros = new LongAdder();

	ScanCoordinator(LedgerEngine engine, Options opt, ExecutorService thread, SuggestionStore suggestions)
	{
		this.engine = engine;
		this.opt = opt;
		this.thread = thread;
		this.suggestions = suggestions;
	}

	void wire(GuessVerifier verifier)
	{
		this.verifier = verifier;
	}

	/** Starts listening to the engine and schedules the first full pass. */
	void start()
	{
		engine.addListener(listener);
		submit(this::firstPass);
	}

	/** A first pass that fails is tried again with a later snapshot: nothing is found until one went through. */
	private void firstPass()
	{
		firstPassAt = opt.getClock().getAsLong();
		fullPass();
	}

	void stop()
	{
		engine.removeListener(listener);
	}

	/** Runs {@code r} on the detector thread (inline: now), logging what it throws. */
	void submit(Runnable r)
	{
		Runnable safe = () -> {
			try
			{
				r.run();
			}
			catch (Throwable e)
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

	/** Runs a full pass now (on the caller's thread): every item with activity or holdings on every account. */
	public void fullPass()
	{
		long t0 = System.nanoTime();
		long loads0 = loads.sum(), loadMicros0 = loadMicros.sum();
		long removals0 = verifier.removals.sum(), removalMicros0 = verifier.removalMicros.sum();
		CacheRun run = opt.getPassCache() == null ? null : openCache(opt.getPassCache());
		long readNs = System.nanoTime() - t0;
		// with a cache, every line the journal tails counted as seen is in the snapshot the pass reads
		LedgerSnapshot snap = run == null ? engine.snapshot() : afterPending();
		Map<String, Set<Integer>> items = allItems(snap);
		PassCache.Lookups lookups = run == null ? null : new PassCache.Lookups();
		ItemLoads source = new ItemLoads(engine, loads, loadMicros);
		Detectors d = detectors(snap, lookups, run == null ? opt.getClock().getAsLong() : run.now, source);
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
			Map<Integer, PassCache.Entry> valid = new HashMap<>();
			List<Integer> toScan = new ArrayList<>();
			for (int item : e.getValue())
			{
				PassCache.Entry kept = run == null ? null : run.valid(account, item, snap);
				if (kept != null)
				{
					valid.put(item, kept);
				}
				else
				{
					toScan.add(item);
				}
			}
			int scanned = 0;
			for (int item : e.getValue())
			{
				AccountItem ai = AccountItem.of(account, item);
				List<Suggestion> found = null;
				PassCache.Entry kept = valid.remove(item);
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
					source.coming(account, toScan.subList(scanned++, toScan.size()));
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
		verifier.checks.keySet().retainAll(keys);
		Set<String> removalIds = new HashSet<>();
		phase1.values().forEach(l -> l.forEach(s -> removalIds.add(removalId(s))));
		verifier.removalCache.values().forEach(m -> m.keySet().retainAll(removalIds));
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
			verifier.removals.sum() - removals0, (verifier.removalMicros.sum() - removalMicros0) / 1000, readNs / 1_000_000,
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
				Long v = ScanCoordinator.signature(snap, a, item);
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
						GuessVerifier.Checked c = verifier.checks.get(id);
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
						new TreeMap<>(verifier.removalCache.getOrDefault(a, Collections.emptyMap())), checksOf(a)));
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
			run.removals.forEach((a, m) -> verifier.removalCache.computeIfAbsent(a, k -> new ConcurrentHashMap<>()).putAll(m));
			run.checks.forEach((id, c) -> verifier.checks.putIfAbsent(id, new GuessVerifier.Checked(c)));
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

	// ================================================================== incremental passes, rescans, phase 2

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
					if (opt.getClock().getAsLong() - firstPassAt >= FIRST_PASS_AGAIN_MS)
					{
						firstPass();
					}
				}
			});
		}
	}

	/** When the first full pass last began. Detector thread. */
	private long firstPassAt;
	private static final long FIRST_PASS_AGAIN_MS = 60_000;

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
	 * aren't known (kept in the pass cache) is rescanned when it is a product of a changed item, as before. One that asks whether two
	 * orders are one is, whatever changed: an order of another item in their slot, in between, makes them two.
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
		phase1.forEach((k, found) ->
		{
			for (Suggestion s : found)
			{
				if (Det.BROKEN.equals(s.getDetector()))
				{
					out.add(k.getItem());
				}
			}
		});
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
			verifier.checks.clear(); // the catalog changed: guesses and their checks may differ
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
	Suggestion full(Suggestion s, Detectors d, Map<String, Map<String, Suggestion>> memo)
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
		verifier.tried.clear();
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
		catch (Throwable e)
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
	 * ({@link GuessVerifier#verify}). A detector that fails on an item (a bad catalog recipe, an overflow) skips that item only, never
	 * the whole pass (review M23).
	 */
	private List<Suggestion> scan(Detectors d, LedgerSnapshot snap, String account, int item)
	{
		try
		{
			return verifier.verify(d.scanItem(account, item), snap);
		}
		catch (Throwable e)
		{
			scanErrors.incrementAndGet();
			log.warn("unresolved: scanning item {} failed; skipped", item, e);
			return Collections.emptyList();
		}
	}

	// ================================================================== detectors, item loads, signatures

	/** Detectors over {@code snap} (any thread: each call has its own item cache). */
	Detectors detectors(LedgerSnapshot snap)
	{
		return detectors(snap, null, opt.getClock().getAsLong());
	}

	/** Detectors over {@code snap}; with {@code lookups}, the names and prices they read are recorded there (pass cache). */
	private Detectors detectors(LedgerSnapshot snap, PassCache.Lookups lookups, long now)
	{
		return detectors(snap, lookups, now, new ItemLoads(engine, loads, loadMicros));
	}

	private Detectors detectors(LedgerSnapshot snap, PassCache.Lookups lookups, long now, ItemLoads src)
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
		return new Detectors(snap, now, opt.getRecipes(), src, names, accountNames, opt.getPrices(), split, opt.getLimits(), opt.getZone(),
			legacyUntil, (account, slot, from, to) -> engine.inSlot(account, slot, from, to).join());
	}

	/** The prices phase 1 reads (rounded, {@link PriceBuckets}); the pass cache compares the same ones. */
	private PriceSource splitPrices()
	{
		return PriceBuckets.of(opt.getPrices());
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

	// ================================================================== publishing

	/** Publishes the view: phase 1's rows with their engine checks ({@link GuessVerifier#withCheck}), then phase 2's. */
	void publish(LedgerSnapshot snap)
	{
		suggestions.publish(snap, () -> {
			Map<AccountItem, Long> sigs = signatures;
			List<Suggestion> all = new ArrayList<>();
			for (List<Suggestion> l : phase1.values())
			{
				for (Suggestion s : l)
				{
					all.add(verifier.withCheck(s, sigs));
				}
			}
			all.addAll(phase2.values());
			return all;
		}, fullDone, fullMs, fullItems);
		if (fullDone && suggestions.followed.follow(suggestions.view().getSuggestions()))
		{
			suggestions.changed(); // (a question that waited for its answer is asked after all)
		}
	}

	/** Publishes the view again with the checks cached since (detector thread). */
	void republish()
	{
		LedgerSnapshot s = suggestions.lastSnap;
		if (s != null)
		{
			publish(s);
		}
	}

	/** The full form of a lean row, always rescanned (memoized for one snapshot like {@link #full}). */
	Suggestion rescanned(Suggestion s)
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

	/** Rescans the items an answer touched (another pass may otherwise keep showing what it saw before). */
	void rescanAfter(List<Applied.Batch> batches)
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
}
