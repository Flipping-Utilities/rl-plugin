package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.Preview;
import com.flippingutilities.v2.ledger.PriceSource;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.ui.model.AccountScope;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.Getter;
import lombok.Value;

/**
 * The review queue: runs the Unresolved detectors over a {@link LedgerEngine} and applies the answers. A facade over
 * its pieces, which share this package:
 * <ul>
 *   <li>{@link ScanCoordinator}: the full pass (with the {@link PassCache}), the incremental passes, the rescans, the
 *   lean rows' full forms.</li>
 *   <li>{@link GuessVerifier}: engine checks of sure guesses (lazy for the pre-2.0 backlog), broken-order removals.</li>
 *   <li>{@link SuggestionStore}: the published {@link View}, hiding answered rows.</li>
 *   <li>{@link AnswerService}: plan, preview, accept, undo (all or nothing); {@link BulkAnswers}: sure batches and bulk
 *   answers; {@link ResolvedHistory}: "Resolved this month".</li>
 * </ul>
 * <ul>
 *   <li><b>Threading.</b> Detectors run on their own thread ({@code flipping-unresolved}), never on the ledger thread:
 *   they read the published snapshot and load one item's history at a time through {@link LedgerEngine#itemHistory}
 *   (a short task on the ledger thread, so live fills interleave between items). Readers get an immutable
 *   {@link View} (volatile swap). Answers are engine {@code apply} calls from the caller's thread (the sidebar worker);
 *   large bulk answers run on {@code flipping-unresolved-bulk}, batch checks on {@code flipping-unresolved-check}. This
 *   class owns the three executors; each piece says which thread owns its fields.</li>
 *   <li><b>When.</b> One full pass after {@link #start} (every item with activity or holdings), then an incremental pass
 *   per published snapshot over the items whose index rows or open lots changed (coalesced).</li>
 *   <li><b>Stable keys.</b> Dismissals and answers are decisions carrying the suggestion key (records.md §12), read
 *   back from {@link LedgerSnapshot#getAnswers()}, so they survive recalculations, restarts and sync.</li>
 * </ul>
 */
public final class UnresolvedService implements AutoCloseable
{
	/** The id of the answer the player gave, of one for what its order sold later ({@link FollowedAnswers}); of any other its own. */
	public static String firstAnswer(String id)
	{
		String first = FollowedAnswers.firstOf(id);
		return first == null ? id : first;
	}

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
		/** Whether the buy of a live sale without one can still come: it isn't asked about until then. Any thread. */
		@Builder.Default
		BuyMayCome buyMayCome = (account, item, saleAt) -> false;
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

	/** {@link Options#buyMayCome}. */
	public interface BuyMayCome
	{
		boolean test(String account, int itemId, long saleAt);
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
		/** Of {@link #suggestions}, sales that still have units without a buy: they stay open for the rest. */
		int inPart;

		public Applied(List<Batch> batches, long profitDelta, int suggestions)
		{
			this(batches, profitDelta, suggestions, suggestions, 0, 0, profitDelta, 0);
		}

		public Applied(List<Batch> batches, long profitDelta, int suggestions, int asked, int failed, int needsLook, long previewed, int inPart)
		{
			this.batches = batches;
			this.profitDelta = profitDelta;
			this.suggestions = suggestions;
			this.asked = asked;
			this.failed = failed;
			this.needsLook = needsLook;
			this.previewed = previewed;
			this.inPart = inPart;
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
	// the pieces, wired once by the constructor
	private final SuggestionStore suggestions;
	private final ScanCoordinator scan;
	private final AnswerService answers;
	private final GuessVerifier verifier;
	private final BulkAnswers bulk;
	private final ResolvedHistory history;

	// ------------------------------------------------------------------ measurements and test hooks (the pieces' counters)
	/** Items the last full pass scanned (not taken from the pass cache), on any account (tests). */
	final java.util.BitSet lastScanned;
	/** Items a detector failed on (skipped), since start. */
	final AtomicLong scanErrors;
	/** Engine checks of sure guesses that kept them sure, and that demoted them to likely, since start. */
	final AtomicLong verifiedSure, demotedSure;
	/** Measurements: detector -> total ms. */
	final Map<String, Long> detectorCounts;
	/** Item loads and their time: the detector thread, the sidebar worker, the bulk and check threads all load. */
	final LongAdder loads, loadMicros;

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
		this.suggestions = new SuggestionStore(options, engine::snapshot);
		this.scan = new ScanCoordinator(engine, options, thread, suggestions);
		this.answers = new AnswerService(engine, options, scan, suggestions);
		suggestions.followed = new FollowedAnswers(engine, options, answers);
		this.verifier = new GuessVerifier(engine, options, thread, scan, suggestions, answers);
		scan.wire(verifier);
		this.bulk = new BulkAnswers(engine, options, bulkThread, checkThread, scan, suggestions, verifier, answers);
		this.history = new ResolvedHistory(engine, options);
		this.lastScanned = scan.lastScanned;
		this.scanErrors = scan.scanErrors;
		this.verifiedSure = verifier.verifiedSure;
		this.demotedSure = verifier.demotedSure;
		this.detectorCounts = scan.detectorCounts;
		this.loads = scan.loads;
		this.loadMicros = scan.loadMicros;
	}

	/** Starts listening to the engine and schedules the first full pass. */
	public void start()
	{
		scan.start();
	}

	@Override
	public void close()
	{
		scan.stop();
		if (thread != null)
		{
			thread.shutdownNow();
			bulkThread.shutdown();
			checkThread.shutdownNow();
		}
	}

	public View view()
	{
		return suggestions.view();
	}

	/** Progress of the oldest bulk answer still running, or null when none is. */
	public BulkProgress getBulkProgress()
	{
		return bulk.getBulkProgress();
	}

	/** True when a bulk answer over {@code n} suggestions runs in the background ({@link #bulkAsync}). */
	public boolean runsInBackground(int n)
	{
		return bulk.runsInBackground(n);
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
		suggestions.addViewListener(r);
	}

	public long version()
	{
		return suggestions.view().getGeneration() * 31 + engine.snapshot().getGeneration();
	}

	// ================================================================== scans (ScanCoordinator)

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

	/** How the last full pass went with the pass cache (measurements, logs). */
	public PassStats getPassStats()
	{
		return scan.getPassStats();
	}

	/** Runs a full pass now (on the caller's thread): every item with activity or holdings on every account. */
	public void fullPass()
	{
		scan.fullPass();
	}

	/** One incremental pass now (on the caller's thread): {@link ScanCoordinator#incremental}. */
	public void incremental(LedgerSnapshot snap)
	{
		scan.incremental(snap);
	}

	/** Rescans everything (e.g. the recipe catalog changed). */
	public void rescan()
	{
		scan.rescan();
	}

	/** Items the last incremental pass rescanned (tests). */
	Set<Integer> lastIncremental()
	{
		return scan.lastIncremental;
	}

	/** Sales skipped as produced (never bought, nothing held), since start (measurements). */
	long producedSkipped()
	{
		return scan.producedSkipped;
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

	// ================================================================== the view (SuggestionStore)

	/** Open suggestions in scope; {@code live}: 2.0-era only (inbox), {@code false}: pre-2.0 only (backlog). */
	public List<Suggestion> suggestions(AccountScope scope, Boolean live)
	{
		return suggestions.suggestions(scope, live);
	}

	/** Answered sales that sold more and wait for their order to end: no question yet, and not in the profit either. */
	public List<Suggestion> waiting(AccountScope scope)
	{
		return suggestions.waiting(scope);
	}

	/** Whether units this sale has no buy for are about to get the answer that its earlier ones have. Any thread. */
	public static boolean answerHolds(LedgerSnapshot ledger, int itemId, String tradeId)
	{
		return FollowedAnswers.holdsFor(ledger.getAnswers(), itemId, tradeId);
	}

	/** Whether the order of the sale a question is about is still in a slot. */
	public boolean isSelling(Suggestion s)
	{
		return suggestions.isSelling(s);
	}

	/** Live suggestions newer than the last time the Unresolved view was opened. */
	public int newCount(AccountScope scope)
	{
		return suggestions.newCount(scope);
	}

	public void markSeen()
	{
		suggestions.markSeen();
	}

	// ================================================================== engine checks (GuessVerifier)

	/** Guesses in scope still waiting for their engine check; {@code live}: as {@link #suggestions}. */
	public int uncheckedCount(AccountScope scope, Boolean live)
	{
		return verifier.uncheckedCount(scope, live);
	}

	/** A screen shows these suggestions: check their unchecked guesses in the background ({@link GuessVerifier#requestChecks}). */
	public void requestChecks(AccountScope scope, Boolean live)
	{
		verifier.requestChecks(scope, live);
	}

	/** Checks every unchecked guess in scope now, on the caller's thread (inline service: tests, measurements). */
	public int checkAll(AccountScope scope, Boolean live)
	{
		return verifier.checkAll(scope, live);
	}

	/** {@link #checkAll}, stopping after about {@code max} guesses (measurements: one page of the backlog). */
	int checkUpTo(AccountScope scope, Boolean live, int max)
	{
		return verifier.checkUpTo(scope, live, max);
	}

	/** A suggestion as it shows once checked; an unchecked guess is checked now, on this thread ({@link GuessVerifier#checked}). */
	public Suggestion checked(String key)
	{
		return verifier.checked(key);
	}

	/** Why an unchecked suggestion's cached check doesn't hold (measurements, test messages). */
	String whyUnchecked(String key)
	{
		return verifier.whyUnchecked(key);
	}

	// ================================================================== answers (AnswerService)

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
		return answers.plan(key, choiceId, input, origin, pinned);
	}

	/** What a choice would do (engine preview: exact, on a copy). */
	public Preview preview(String key, String choiceId, String input)
	{
		return answers.preview(key, choiceId, input);
	}

	/** What "Always do this…" would change in the past ({@link AnswerService#ruleEffect}). */
	public RuleEffect ruleEffect(String key, String choiceId)
	{
		return answers.ruleEffect(key, choiceId);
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
		return answers.accept(key, choiceId, input, always, alsoPast);
	}

	/** "Leave unresolved" / the cross on a row: a dismissal under the suggestion's key. */
	public Applied dismiss(String key)
	{
		return answers.dismiss(key);
	}

	/** Undoes an answer, all or nothing ({@link AnswerService#undo}). */
	public void undo(Applied a)
	{
		answers.undo(a);
	}

	// ================================================================== bulk answers (BulkAnswers)

	/** The sure guesses ("Accept N sure guesses"): engine-checked recipe and decant guesses only, live or pre-2.0. */
	public List<Suggestion> sure(AccountScope scope, boolean live)
	{
		return bulk.sure(scope, live);
	}

	/**
	 * A bulk answer checked by the engine before anything is written ({@link #checkSure}, {@link #checkBulk}): the groups
	 * that will be applied, each exactly as previewed, and what was left for a one-by-one answer.
	 */
	public static final class SureBatch
	{
		/** Answers that will be applied, in groups (engine components) that never change each other's result. */
		final List<List<BulkAnswers.Planned>> groups;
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
		/** Of {@link #accepted}, sales that still have units without a buy after it: they stay open for the rest. */
		@Getter
		final int inPart;
		/** The checks each guess passed with, by key: the batch holds while they do ({@link #sureBatch}). */
		final Map<String, GuessVerifier.Checked> basis;

		SureBatch(List<List<BulkAnswers.Planned>> groups, List<LedgerEngine.Group> prepared, List<Suggestion> needsLook, long profitDelta)
		{
			this(groups, prepared, needsLook, profitDelta, Collections.emptyMap());
		}

		SureBatch(List<List<BulkAnswers.Planned>> groups, List<LedgerEngine.Group> prepared, List<Suggestion> needsLook, long profitDelta,
			Map<String, GuessVerifier.Checked> basis)
		{
			this.groups = groups;
			this.prepared = prepared;
			List<Suggestion> acc = new ArrayList<>();
			groups.forEach(g -> g.forEach(p -> acc.add(p.s)));
			this.accepted = Collections.unmodifiableList(acc);
			this.needsLook = Collections.unmodifiableList(needsLook);
			this.profitDelta = profitDelta;
			this.basis = basis;
			int part = 0;
			for (int i = 0; i < groups.size(); i++)
			{
				part += BulkAnswers.inPart(groups.get(i), prepared.get(i).getPreview());
			}
			this.inPart = part;
		}

		/** Drops the recalculated components the check kept (memory): the apply then checks each group again. */
		public void release()
		{
			prepared.forEach(LedgerEngine.Group::release);
		}
	}

	/** Checks a bulk of sure guesses as a batch ({@link BulkAnswers#checkSure}). */
	public SureBatch checkSure(List<Suggestion> targets)
	{
		return bulk.checkSure(targets);
	}

	/** Applies a checked batch, group by group, each exactly what was previewed ({@link BulkAnswers#acceptSure}). */
	public Applied acceptSure(SureBatch b, String label)
	{
		return bulk.acceptSure(b, label);
	}

	/** The batch check of these sure guesses if done and still valid, else null (queued): {@link BulkAnswers#sureBatch}. */
	public SureBatch sureBatch(List<Suggestion> sure)
	{
		return bulk.sureBatch(sure);
	}

	/** Applies the same choice to many suggestions as one undoable unit ({@link BulkAnswers#bulk}). */
	public Applied bulk(List<Suggestion> targets, Function<Suggestion, String> choiceOf, String label)
	{
		return bulk.bulk(targets, choiceOf, label);
	}

	/** The check-then-apply of every bulk answer, the check only ({@link BulkAnswers#checkBulk}). */
	public SureBatch checkBulk(List<Suggestion> targets, Function<Suggestion, String> choiceOf)
	{
		return bulk.checkBulk(targets, choiceOf);
	}

	/**
	 * Runs {@link #bulk} in the background when it is large ({@link #runsInBackground}), else now. The callback gets
	 * either the result (with its undo) or, when it failed before writing anything, the failure (for a toast): exactly
	 * one of the two is non-null.
	 */
	public void bulkAsync(List<Suggestion> targets, Function<Suggestion, String> choiceOf, String label,
		java.util.function.BiConsumer<Applied, RuntimeException> done)
	{
		bulk.bulkAsync(targets, choiceOf, label, done);
	}

	// ================================================================== resolved this month (ResolvedHistory)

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
		/** Given with others in one bulk answer (those have the same {@link #at}). */
		boolean bulk;
		/** What it wrote, and the standing rule made with it. */
		List<DecisionRecord> decisions;
		/** False: what it names isn't here now, or is used otherwise ({@link LedgerSnapshot#getNotApplied}). */
		boolean inEffect;
	}

	/** The answers given in the last {@link ResolvedHistory#RECENT} (30 days), newest first. */
	public List<Resolved> recentAnswers(AccountScope scope)
	{
		return history.recentAnswers(scope);
	}

	/** What an answer just written did, in the words of {@link #recentAnswers}. */
	public String describe(Applied a)
	{
		return history.describe(a);
	}

	/** Takes listed answers back, all or nothing ({@link AnswerService#undoResolved}). */
	public void undoResolved(List<Resolved> rs)
	{
		answers.undoResolved(rs);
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
			Suggestion s = suggestions.view().get(SuggestionRecord.key(det, itemId, Collections.singletonList(tradeId)));
			if (s != null && s.getAccount().equals(account))
			{
				return s;
			}
		}
		return null;
	}

	/** A failed answer, with a message for the toast. */
	public static final class AnswerException extends RuntimeException
	{
		public AnswerException(String message)
		{
			super(message);
		}
	}
}
