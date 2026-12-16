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
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.AccountScope;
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
		int suggestions;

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
	private volatile View view = View.EMPTY;
	@Getter
	private volatile BulkProgress bulkProgress;
	private final AtomicLong lastSeenLocal = new AtomicLong();
	private final AtomicReference<LedgerSnapshot> pending = new AtomicReference<>();
	private final AtomicBoolean scheduled = new AtomicBoolean();
	private final java.util.function.Consumer<LedgerSnapshot> listener = this::onSnapshot;
	private final List<Runnable> viewListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
	/** Movements this session applied, for undo without reloading. */
	private final Map<String, MovementRecord> movements = new ConcurrentHashMap<>();

	// ------------------------------------------------------------------ detector-thread state
	private final Map<String, List<Suggestion>> phase1 = new HashMap<>();
	private List<Suggestion> phase2 = Collections.emptyList();
	/** Phase 1's claims as of the last phase 2 (any thread: {@link #full} rescans a stale suggestion with them). */
	private volatile List<Suggestion.Claim> lastClaims = Collections.emptyList();
	/** Shared with the Detectors built off the detector thread to get deferred records back ({@link #full}). */
	private final Map<String, Long> legacyUntil = new ConcurrentHashMap<>();
	private Map<String, Long> signatures = new HashMap<>();
	private boolean fullDone;
	private long fullMs;
	private int fullItems;
	/** Measurements: detector -> total ms, and loads. */
	final Map<String, Long> detectorCounts = new TreeMap<>();
	long producedSkipped;
	long loads;
	long loadMicros;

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
		}
	}

	public View view()
	{
		return view;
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

	/** Runs a full pass now (on the caller's thread): every item with activity or holdings on every account. */
	public void fullPass()
	{
		long t0 = System.nanoTime();
		LedgerSnapshot snap = engine.snapshot();
		Map<String, Set<Integer>> items = allItems(snap);
		Detectors d = detectors(snap);
		phase1.clear();
		int n = 0;
		for (Map.Entry<String, Set<Integer>> e : items.entrySet())
		{
			for (int item : e.getValue())
			{
				phase1.put(e.getKey() + "|" + item, slim(d.scanItem(e.getKey(), item)));
				n++;
			}
		}
		signatures = signatures(snap);
		phase2(d);
		fullDone = true;
		fullMs = (System.nanoTime() - t0) / 1_000_000;
		fullItems = n;
		collect(d);
		publish(snap);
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

	/** Rescans the items whose index rows or open lots changed since the last pass, then the long-held lots. */
	public void incremental(LedgerSnapshot snap)
	{
		Map<String, Long> now = signatures(snap);
		Set<Integer> dirtyItems = new TreeSet<>();
		for (Map.Entry<String, Long> e : now.entrySet())
		{
			if (!e.getValue().equals(signatures.get(e.getKey())))
			{
				dirtyItems.add(Integer.parseInt(e.getKey().substring(e.getKey().indexOf('|') + 1)));
			}
		}
		for (String k : signatures.keySet())
		{
			if (!now.containsKey(k))
			{
				dirtyItems.add(Integer.parseInt(k.substring(k.indexOf('|') + 1)));
			}
		}
		signatures = now;
		if (dirtyItems.isEmpty())
		{
			publish(snap); // answers or rules may have changed
			return;
		}
		Detectors d = detectors(snap);
		Map<String, Set<Integer>> all = allItems(snap);
		for (int item : dirtyItems)
		{
			// every account: another account's lots change its cross-account guesses
			for (Map.Entry<String, Set<Integer>> e : all.entrySet())
			{
				String k = e.getKey() + "|" + item;
				if (e.getValue().contains(item))
				{
					phase1.put(k, slim(d.scanItem(e.getKey(), item)));
				}
				else
				{
					phase1.remove(k);
				}
			}
		}
		phase2(d);
		collect(d);
		publish(snap);
	}

	/** Rescans everything (e.g. the recipe catalog changed). */
	public void rescan()
	{
		submit(this::fullPass);
	}

	/**
	 * Pre-2.0 backlog suggestions are listed and counted, rarely answered one by one: their choices are kept without
	 * the records an answer writes (a large history has thousands, with several decisions per lot: W3 measured 34 MB
	 * of suggestions on the largest corpus history). {@link #full} rescans the item when an answer needs them.
	 * Suggestions of the 2.0 era keep everything.
	 */
	static List<Suggestion> slim(List<Suggestion> found)
	{
		List<Suggestion> out = null;
		for (int i = 0; i < found.size(); i++)
		{
			Suggestion s = found.get(i);
			if (s.isLive())
			{
				continue;
			}
			List<Choice> choices = new ArrayList<>(s.getChoices().size());
			boolean changed = false;
			for (Choice c : s.getChoices())
			{
				Choice d = c.deferRecords();
				changed |= d != c;
				choices.add(d);
			}
			if (!changed)
			{
				continue;
			}
			if (out == null)
			{
				out = new ArrayList<>(found);
			}
			out.set(i, s.toBuilder().clearChoices().choices(choices).build());
		}
		return out == null ? found : out;
	}

	/**
	 * The suggestion with the records of every choice: a slimmed backlog suggestion is found again by rescanning its
	 * item against the current ledger. Null when the rescan no longer finds it (the ledger changed since the view).
	 */
	Suggestion full(Suggestion s)
	{
		if (s == null || s.getChoices().stream().noneMatch(Choice::isDeferred))
		{
			return s;
		}
		Detectors d = detectors(engine.snapshot());
		List<Suggestion> again;
		if (Det.STALE.equals(s.getDetector()))
		{
			again = d.stale(lastClaims, s.getAccount(), s.getItemId());
		}
		else
		{
			again = d.scanItem(s.getAccount(), s.getItemId());
		}
		for (Suggestion x : again)
		{
			if (x.getKey().equals(s.getKey()))
			{
				return x;
			}
		}
		return null;
	}

	private void phase2(Detectors d)
	{
		List<Suggestion.Claim> claims = Collections.unmodifiableList(claims());
		lastClaims = claims;
		phase2 = slim(d.stale(claims));
	}

	/** What phase 1's suggestions claim (units the stale detector leaves to them). */
	private List<Suggestion.Claim> claims()
	{
		List<Suggestion.Claim> claims = new ArrayList<>();
		for (List<Suggestion> l : phase1.values())
		{
			for (Suggestion s : l)
			{
				claims.addAll(s.getClaims());
			}
		}
		return claims;
	}

	private Detectors detectors(LedgerSnapshot snap)
	{
		Map<String, ItemFacts> cache = new LinkedHashMap<String, ItemFacts>(64, 0.75f, true)
		{
			@Override
			protected boolean removeEldestEntry(Map.Entry<String, ItemFacts> e)
			{
				return size() > 96;
			}
		};
		Detectors.ItemSource src = (account, item) -> cache.computeIfAbsent(account + "|" + item, k -> load(account, item));
		return new Detectors(snap, opt.getClock().getAsLong(), opt.getRecipes(), src, opt.getItemNames(), opt.getAccountNames(),
			opt.getPrices(), opt.getLimits(), opt.getZone(), legacyUntil);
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
			loads++;
			loadMicros += (System.nanoTime() - t0) / 1000;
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
	private static Map<String, Long> signatures(LedgerSnapshot snap)
	{
		Map<String, Long> out = new HashMap<>();
		snap.getActivity().forEach((a, m) -> m.forEach((item, v) -> out.merge(a + "|" + item, (long) Arrays.hashCode(v), (x, y) -> x * 31 + y)));
		snap.getPositions().forEach((a, m) -> m.forEach((item, p) -> {
			long h = p.getHeldQty() * 1_000_003L + p.getCostTotal();
			for (Ledger.OpenUnits u : p.getOpenLots())
			{
				h = h * 31 + u.ref.hashCode() * 7L + u.from * 13 + u.to + (u.pool == null ? 0 : u.pool.ordinal());
			}
			out.merge(a + "|" + item, h, (x, y) -> x * 31 + y);
		}));
		return out;
	}

	// ================================================================== the view

	private synchronized void publish(LedgerSnapshot snap)
	{
		Filter f = new Filter(snap.getAnswers());
		List<Suggestion> all = new ArrayList<>();
		for (List<Suggestion> l : phase1.values())
		{
			all.addAll(l);
		}
		all.addAll(phase2);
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

	/** {@link #plan(String, String, String, Origin, boolean)} of a suggestion with its records ({@link #full}). */
	private Plan plan(Suggestion s, String choiceId, String input, Origin origin, boolean pinned)
	{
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
		return new Plan(account, Guesses.finish(templates, key, opt.getIds(), now, origin, pinned), c.getItems(), null, c);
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
		Suggestion s = view.get(key);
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

	/** Applies one choice. {@code always}: also a standing rule (future only unless {@code alsoPast}). */
	public Applied accept(String key, String choiceId, String input, boolean always, boolean alsoPast)
	{
		Suggestion s = view.get(key);
		Plan p = plan(key, choiceId, input, Origin.SUGGESTION, true);
		if (p.getError() != null)
		{
			throw new AnswerException(p.getError());
		}
		List<Applied.Batch> batches = new ArrayList<>();
		long delta = apply(p.getAccount(), p.getRecords(), p.getItems(), batches);
		if (always && p.getChoice() != null && p.getChoice().getRule() != null)
		{
			long now = opt.getClock().getAsLong();
			List<LedgerRecord> rule = Guesses.finish(Collections.singletonList(Guesses.rule(s.getAccount(), p.getChoice().getRule(),
				alsoPast ? ApplyTo.FUTURE_AND_PAST : ApplyTo.FUTURE, now)), key, opt.getIds(), now, Origin.USER, true);
			delta += apply(s.getAccount(), rule, p.getChoice().getItems(), batches);
		}
		hide(Collections.singleton(key));
		return new Applied(batches, delta, 1);
	}

	/** "Leave unresolved" / the cross on a row: a dismissal under the suggestion's key. */
	public Applied dismiss(String key)
	{
		return accept(key, Choice.LEAVE, null, false, false);
	}

	private long apply(String account, List<LedgerRecord> records, int[] items, List<Applied.Batch> batches)
	{
		try
		{
			Preview p = engine.applyAll(account, records, items == null ? new int[0] : items).join();
			batches.add(new Applied.Batch(account, records, items));
			for (LedgerRecord r : records)
			{
				if (r instanceof MovementRecord)
				{
					movements.put(((MovementRecord) r).getId(), (MovementRecord) r);
				}
			}
			return p.getProfitDelta();
		}
		catch (CompletionException e)
		{
			throw new AnswerException(e.getCause() == null ? e.getMessage() : e.getCause().getMessage());
		}
	}

	/** Undoes an answer: its decisions are reverted, its movements deleted (one engine batch per account). */
	public void undo(Applied a)
	{
		long now = opt.getClock().getAsLong();
		List<Applied.Batch> bs = new ArrayList<>(a.getBatches());
		Collections.reverse(bs);
		for (Applied.Batch b : bs)
		{
			engine.applyAll(b.getAccount(), Guesses.revert(b.getRecords(), now), b.getItems() == null ? new int[0] : b.getItems()).join();
		}
	}

	/** The sure guesses ("Accept N sure guesses"): detectors with >= 90% precision only, live or pre-2.0. */
	public List<Suggestion> sure(AccountScope scope, boolean live)
	{
		List<Suggestion> out = new ArrayList<>();
		for (Suggestion s : suggestions(scope, live))
		{
			if (Det.bulkSure(s.getDetector()) && s.getConfidence() == Confidence.SURE && s.guess() != null)
			{
				out.add(s);
			}
		}
		return out;
	}

	/**
	 * Applies the same choice to many suggestions (sure guesses, or a backlog group's bulk answer) as one undoable unit:
	 * unpinned bulk decisions (records.md §10.1), grouped into engine batches of items that belong together. Sales
	 * already covered by a leftover of an earlier recipe batch in the same run are skipped.
	 */
	public Applied bulk(List<Suggestion> targets, Function<Suggestion, String> choiceOf, String label)
	{
		List<Suggestion> sorted = new ArrayList<>(targets);
		sorted.sort(Comparator.comparingLong(Suggestion::getAtMs).thenComparing(Suggestion::getKey));
		Map<String, Long> leftover = new HashMap<>();
		// group plans by account and connected items
		Map<String, List<Plan>> byAccount = new LinkedHashMap<>();
		int count = 0;
		for (Suggestion s : sorted)
		{
			String choice = choiceOf.apply(s);
			if (choice == null)
			{
				continue;
			}
			Suggestion fs = full(s);
			if (fs == null)
			{
				continue;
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
			Plan p = view.get(s.getKey()) == null ? new Plan(null, null, null, "Already sorted out", null)
				: plan(fs, choice, null, Origin.BULK, false);
			if (p.getError() != null)
			{
				continue;
			}
			byAccount.computeIfAbsent(p.getAccount(), k -> new ArrayList<>()).add(p);
			count++;
		}
		List<Applied.Batch> batches = new ArrayList<>();
		long delta = 0;
		int done = 0;
		for (Map.Entry<String, List<Plan>> e : byAccount.entrySet())
		{
			for (List<Plan> group : connected(e.getValue()))
			{
				List<LedgerRecord> recs = new ArrayList<>();
				Set<Integer> items = new TreeSet<>();
				for (Plan p : group)
				{
					recs.addAll(p.getRecords());
					for (int i : p.getItems())
					{
						items.add(i);
					}
				}
				try
				{
					delta += apply(e.getKey(), recs, items.stream().mapToInt(Integer::intValue).toArray(), batches);
				}
				catch (AnswerException ex)
				{
					// one bad group must not lose the others: apply its plans one by one, skipping failures
					for (Plan p : group)
					{
						try
						{
							delta += apply(e.getKey(), p.getRecords(), p.getItems(), batches);
						}
						catch (AnswerException ignored)
						{
							log.debug("bulk answer skipped: {}", ignored.getMessage());
						}
					}
				}
				done += group.size();
				bulkProgress = new BulkProgress(label, done, count);
			}
		}
		bulkProgress = null;
		hide(sorted.stream().map(Suggestion::getKey).collect(java.util.stream.Collectors.toSet()));
		return new Applied(batches, delta, count);
	}

	/** Runs {@link #bulk} in the background when it is large; the callback gets the result. */
	public void bulkAsync(List<Suggestion> targets, Function<Suggestion, String> choiceOf, String label,
		java.util.function.Consumer<Applied> done)
	{
		if (bulkThread == null || targets.size() <= opt.getBackgroundBulk())
		{
			done.accept(bulk(targets, choiceOf, label));
			return;
		}
		bulkProgress = new BulkProgress(label, 0, targets.size());
		bulkThread.execute(() -> {
			try
			{
				done.accept(bulk(targets, choiceOf, label));
			}
			catch (RuntimeException e)
			{
				log.warn("bulk answer failed", e);
				bulkProgress = null;
			}
		});
	}

	/** Plans whose items overlap end up in one group (one component recalculation); max ~64 plans per group. */
	private static List<List<Plan>> connected(List<Plan> plans)
	{
		int n = plans.size();
		int[] parent = new int[n];
		for (int i = 0; i < n; i++)
		{
			parent[i] = i;
		}
		Map<Integer, Integer> owner = new HashMap<>();
		for (int i = 0; i < n; i++)
		{
			for (int item : plans.get(i).getItems())
			{
				Integer o = owner.putIfAbsent(item, i);
				if (o != null)
				{
					parent[find(parent, i)] = find(parent, o);
				}
			}
		}
		Map<Integer, List<Plan>> groups = new LinkedHashMap<>();
		for (int i = 0; i < n; i++)
		{
			groups.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(plans.get(i));
		}
		List<List<Plan>> out = new ArrayList<>();
		for (List<Plan> g : groups.values())
		{
			for (int i = 0; i < g.size(); i += 64)
			{
				out.add(g.subList(i, Math.min(g.size(), i + 64)));
			}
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
				return "consumed".equals(d.getReason()) ? "Used up" : "Marked as gone";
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

	/** Undoes an answer listed in "Resolved this month". */
	public void undoResolved(Resolved r)
	{
		long now = opt.getClock().getAsLong();
		Map<String, List<LedgerRecord>> byAccount = new LinkedHashMap<>();
		Map<String, Set<Integer>> items = new HashMap<>();
		for (DecisionRecord d : r.getDecisions())
		{
			byAccount.computeIfAbsent(d.getAccount(), k -> new ArrayList<>()).add(d.toBuilder().revertedAt(now).modifiedAt(now).build());
			items.computeIfAbsent(d.getAccount(), k -> new TreeSet<>()).add(r.getItemId());
			for (String ref : d.getRefs())
			{
				if (Refs.isMovement(ref))
				{
					MovementRecord m = movement(d.getAccount(), r.getItemId(), Refs.id(ref));
					if (m != null)
					{
						byAccount.get(d.getAccount()).add(0, m.toBuilder().deleted(true).modifiedAt(now).build());
					}
				}
			}
		}
		for (Map.Entry<String, List<LedgerRecord>> e : byAccount.entrySet())
		{
			engine.applyAll(e.getKey(), e.getValue(), items.get(e.getKey()).stream().mapToInt(Integer::intValue).toArray()).join();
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
