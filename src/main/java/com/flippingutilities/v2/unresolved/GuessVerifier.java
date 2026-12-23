package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.Preview;
import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxState;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.unresolved.UnresolvedService.Options;
import com.flippingutilities.v2.unresolved.UnresolvedService.Plan;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

import static com.flippingutilities.v2.unresolved.AnswerService.items;
import static com.flippingutilities.v2.unresolved.ScanCoordinator.signature;

/**
 * Engine checks of the guesses the detectors rate sure (recipe and decant), and the previewed removal of broken orders.
 * A check is cached under {@link #checkId} while the ledger is unchanged for every item it depends on ({@link Checked})
 * and is kept in the pass cache. Live guesses are checked during the scan ({@link #verify}), pre-2.0 backlog guesses
 * lazily: while a screen shows them ({@link #requestChecks}) or when one is opened ({@link #checked}).
 * <p>
 * Threads: {@link #verify} and the background checker ({@link #checkChunk}) run on the {@code flipping-unresolved}
 * detector thread; {@link #checked} on the caller's (the sidebar worker); {@link #check} also on the bulk and check
 * threads (batch checks). Shared state is concurrent ({@link #checks}, {@link #removalCache}, {@link #tried}), volatile
 * (the watch window) or atomic (the counters). A check reads and recalculates in steps ({@link LedgerEngine#previewInSteps}),
 * so none holds the ledger thread for long.
 */
@Slf4j
final class GuessVerifier
{
	private final LedgerEngine engine;
	private final Options opt;
	/** The detector thread the background checker queues on; null for an inline service. */
	private final ExecutorService thread;
	private final ScanCoordinator scan;
	private final SuggestionStore suggestions;
	private final AnswerService answers;

	// ------------------------------------------------------------------ engine checks of sure guesses (lazy for the backlog)
	/** Engine checks by suggestion key; one is used while the ledger is unchanged for every item it depends on. */
	final Map<String, Checked> checks = new ConcurrentHashMap<>();
	/** Broken-order removal previews by account, then {@link #removalId} ({@link #removal}); kept in the pass cache. */
	final Map<String, Map<String, PassCache.Removal>> removalCache = new ConcurrentHashMap<>();
	/** Keys the background checker tried since the last pass (each unchecked guess is tried once per pass). */
	final Set<String> tried = ConcurrentHashMap.newKeySet();
	private final AtomicBoolean checking = new AtomicBoolean();
	/** The background checker runs while a screen asked for checks in the last {@link #WATCH_NS}. */
	private volatile long watchedUntilNs;
	private volatile AccountScope watchScope = AccountScope.ALL;
	private volatile Boolean watchLive = Boolean.FALSE;
	/** Guesses checked per background task: each check is its own engine command, so live fills run in between. */
	static final int CHECK_CHUNK = 8;
	static final long WATCH_NS = 5_000_000_000L;
	/** Engine checks of sure guesses that kept them sure, and that demoted them to likely, since start. */
	final AtomicLong verifiedSure = new AtomicLong(), demotedSure = new AtomicLong();
	/** Measurements: engine previews of broken-order removals (any thread that scans or checks). */
	final LongAdder removals = new LongAdder();
	final LongAdder removalMicros = new LongAdder();

	GuessVerifier(LedgerEngine engine, Options opt, ExecutorService thread, ScanCoordinator scan, SuggestionStore suggestions,
		AnswerService answers)
	{
		this.engine = engine;
		this.opt = opt;
		this.thread = thread;
		this.scan = scan;
		this.suggestions = suggestions;
		this.answers = answers;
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
	 * ({@link #requestChecks}, {@link #checked}). The scan keeps the detector's output; {@link ScanCoordinator#publish}
	 * applies the cached checks ({@link #withCheck}), so an unchecked guess is never shown as sure.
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
	static final class Checked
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
			return fingerprint == GuessVerifier.fingerprint(deps, k -> signature(snap, k));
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
		Suggestion s = suggestions.view().get(key);
		Checked c = s == null || s.getCheckId() == null ? null : checks.get(s.getCheckId());
		if (s == null || c == null)
		{
			return key + ": " + (s == null ? "gone" : "never checked") + ", tried " + tried.contains(key);
		}
		Map<AccountItem, Long> sigs = scan.signatures;
		LedgerSnapshot snap = suggestions.lastSnap;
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
	Suggestion withCheck(Suggestion s, Map<AccountItem, Long> sigs)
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
		Choice ng = c.previewDelta == null ? g : g.toBuilder().profitDelta(c.previewDelta).build();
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
			Plan p = answers.plan(s, g.getId(), null, Origin.BULK, false, previewIds(s.getKey()));
			if (p.getError() != null)
			{
				return s;
			}
			removals.increment();
			long r0 = System.nanoTime();
			Preview pv;
			try
			{
				pv = engine.previewInSteps(p.getAccount(), p.getRecords(), p.getItems());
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
		Choice ng = g.toBuilder().profitDelta(profitDelta).build();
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
	static final class Check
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

	Check check(Suggestion s, Supplier<String> ids)
	{
		return check(s, ids, opt.getClock().getAsLong());
	}

	/** @param now when the answer is given, if this check's plan is what gets written */
	Check check(Suggestion s, Supplier<String> ids, long now)
	{
		Plan p = answers.plan(s, s.getGuessChoice(), null, Origin.BULK, false, ids, now);
		if (p.getError() != null)
		{
			return new Check(p, null, p.getError().toLowerCase(Locale.ROOT));
		}
		Preview pv;
		try
		{
			pv = engine.previewInSteps(p.getAccount(), p.getRecords(), p.getItems());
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

	/**
	 * True when a preview leaves some sale with fewer paired units than before: a new (or bigger) missing buy, even if
	 * other sales get paired meanwhile. Sold units are the outputs of transactions, by fill.
	 */
	static boolean losesPairs(Preview pv)
	{
		for (Map.Entry<String, Long> e : outputs(pv).entrySet())
		{
			if (e.getValue() < 0 && Refs.isFill(e.getKey()))
			{
				return true;
			}
		}
		return false;
	}

	/** Sold units a preview gives a buy (negative: takes it from), by trade. */
	static Map<String, Long> pairedUnits(Preview pv)
	{
		Map<String, Long> out = new HashMap<>();
		outputs(pv).forEach((ref, n) ->
		{
			if (Refs.isFill(ref))
			{
				out.merge(Refs.id(ref), n, Long::sum);
			}
		});
		return out;
	}

	/** Units a preview adds to (or takes from) what transactions sold or made, by ref. */
	private static Map<String, Long> outputs(Preview pv)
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
		return net;
	}

	/** A preview a bulk may write as is: it adds no unknown profit and takes no paired units from any sale. */
	static boolean clean(Preview pv)
	{
		return pv != null && unknownProfit(pv.getAdded()) <= unknownProfit(pv.getRemoved()) && !losesPairs(pv);
	}

	// ================================================================== lazy checks of backlog guesses

	/** Guesses in scope still waiting for their engine check; {@code live}: as {@link #suggestions}. */
	public int uncheckedCount(AccountScope scope, Boolean live)
	{
		int n = 0;
		for (Suggestion s : suggestions.view().getSuggestions())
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
	 * the counts and "Yes to the sure guesses" grow as checks finish. Each check is its own engine command (live fills run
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
				scan.republish();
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
			scan.republish();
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
		for (Suggestion s : suggestions.view().getSuggestions())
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
		Detectors d = scan.detectors(seen);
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

	/**
	 * A suggestion as it shows once checked: an unchecked guess is engine-checked now, on the caller's thread (the sidebar
	 * worker opening its detail or preview), and cached; the view picks the result up right after. Null when gone.
	 */
	public Suggestion checked(String key)
	{
		Suggestion s = suggestions.view().get(key);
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
			Suggestion raw = rescan(scan.detectors(seen), s).get(s.getCheckId());
			if (raw == null || !detectorSure(raw))
			{
				return s; // it changed: the next pass shows what it is now
			}
			c = checkAndCache(raw, seen);
		}
		scan.submit(scan::republish);
		return applyCheck(s, c);
	}

	/**
	 * {@link #checked} of a lean backlog row: its full form (texts, labels, rules, records), rescanned from the item, as
	 * the view shows it: with its engine check (made now if it waits for one), or "not checked yet". Null when the
	 * rescan no longer finds it (the ledger changed: the next pass drops it).
	 */
	private Suggestion checkedLean(Suggestion s)
	{
		Suggestion raw = scan.rescanned(s);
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
			scan.submit(scan::republish);
		}
		Suggestion out = c == null ? provisional(raw) : applyCheck(raw, c);
		return out.toBuilder().checkId(id).build();
	}
}
