package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.Preview;
import com.flippingutilities.v2.ledger.RecipeBatch;
import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.unresolved.GuessVerifier.Check;
import com.flippingutilities.v2.unresolved.GuessVerifier.Checked;
import com.flippingutilities.v2.unresolved.UnresolvedService.AnswerException;
import com.flippingutilities.v2.unresolved.UnresolvedService.Applied;
import com.flippingutilities.v2.unresolved.UnresolvedService.BulkProgress;
import com.flippingutilities.v2.unresolved.UnresolvedService.Options;
import com.flippingutilities.v2.unresolved.UnresolvedService.Plan;
import com.flippingutilities.v2.unresolved.UnresolvedService.SureBatch;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;

import static com.flippingutilities.v2.unresolved.AnswerService.items;
import static com.flippingutilities.v2.unresolved.GuessVerifier.clean;
import static com.flippingutilities.v2.unresolved.GuessVerifier.losesPairs;
import static com.flippingutilities.v2.unresolved.GuessVerifier.unknownProfit;

/**
 * Bulk answers: "Accept N sure guesses" ({@link #checkSure}; its batch is checked ahead of the click, {@link #sureBatch})
 * and the same choice over many suggestions ({@link #bulk}, {@link #checkBulk}). Every bulk is check-then-apply: the
 * answers are grouped by engine component, each group is previewed, then written exactly as previewed or not at all.
 * <p>
 * Threads: a bulk runs on the caller's thread (the sidebar worker), or on {@code flipping-unresolved-bulk} when it is
 * large ({@link #bulkAsync}); batch checks for the button labels on {@code flipping-unresolved-check}. The
 * recalculations run on those threads; the ledger thread only reads and writes, a slice at a time. Shared state is
 * concurrent ({@link #running}, {@link #batches}, {@link #batchQueued}).
 */
@Slf4j
final class BulkAnswers
{
	private final LedgerEngine engine;
	private final Options opt;
	/** Large bulk answers ({@link #bulkAsync}); null for an inline service. */
	private final ExecutorService bulkThread;
	/** Batch checks of sure guesses ahead of the click ({@link #sureBatch}): long on a large history, so off the detector thread. */
	private final ExecutorService checkThread;
	private final ScanCoordinator scan;
	private final SuggestionStore suggestions;
	private final GuessVerifier verifier;
	private final AnswerService answers;
	/** The bulk answers running now, oldest first: each updates its own progress (one may run while another is checked). */
	private final List<AtomicReference<BulkProgress>> running = new java.util.concurrent.CopyOnWriteArrayList<>();

	BulkAnswers(LedgerEngine engine, Options opt, ExecutorService bulkThread, ExecutorService checkThread, ScanCoordinator scan,
		SuggestionStore suggestions, GuessVerifier verifier, AnswerService answers)
	{
		this.engine = engine;
		this.opt = opt;
		this.bulkThread = bulkThread;
		this.checkThread = checkThread;
		this.scan = scan;
		this.suggestions = suggestions;
		this.verifier = verifier;
		this.answers = answers;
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

	/**
	 * The sure guesses ("Accept N sure guesses"): engine-checked recipe and decant guesses only, live or pre-2.0. Not about a sale the
	 * player chose something for that doesn't count at the moment ({@link LedgerSnapshot#getNotApplied}): the guess would take its place
	 * without having been looked at.
	 */
	public List<Suggestion> sure(AccountScope scope, boolean live)
	{
		List<Suggestion> out = new ArrayList<>();
		Set<String> chosen = new HashSet<>();
		for (DecisionRecord d : engine.snapshot().getNotApplied().keySet())
		{
			if (d.getRef() != null && Refs.isFill(d.getRef()))
			{
				chosen.add(Refs.id(d.getRef()));
			}
		}
		for (Suggestion s : suggestions.suggestions(scope, live))
		{
			if (Det.bulkSure(s.getDetector()) && s.getConfidence() == Confidence.SURE && s.hasGuess()
				&& (chosen.isEmpty() || Collections.disjoint(chosen, s.getAnchors())))
			{
				out.add(s);
			}
		}
		return out;
	}

	/** One suggestion's planned answer in a bulk. */
	static final class Planned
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
		long at = opt.getClock().getAsLong();
		Detectors det = scan.detectors(now);
		Map<String, Map<String, Suggestion>> memo = new HashMap<>();
		for (Suggestion s : sorted)
		{
			if (s.guess() == null)
			{
				needsLook.add(s);
				continue;
			}
			Checked k = s.getCheckId() == null ? null : verifier.checks.get(s.getCheckId());
			if (k != null && k.problem == null && k.previewDelta != null && k.holds(now))
			{
				Plan p = answers.plan(scan.full(s, det, memo), s.getGuessChoice(), null, Origin.BULK, false, opt.getIds(), at);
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
			Suggestion fs = scan.full(s, det, memo);
			Check c = fs == null ? null : verifier.check(fs, opt.getIds(), at);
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

	/** How many of a group's sales its preview leaves with units that have no buy. */
	static int inPart(List<Planned> g, Preview pv)
	{
		if (pv == null)
		{
			return 0;
		}
		Map<String, Long> paired = GuessVerifier.pairedUnits(pv);
		int n = 0;
		for (Planned p : g)
		{
			long units = 0;
			for (String a : p.s.getAnchors())
			{
				units += paired.getOrDefault(a, 0L);
			}
			n += p.s.getUncovered() > units ? 1 : 0;
		}
		return n;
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
	 * The batch check of these sure guesses (what "Accept N sure guesses" or "Yes to the sure guesses" would write), when it is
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
						scan.submit(scan::republish); // the screens refresh on the view's version
					}
					catch (Throwable e)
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
			if (c == null || verifier.checks.get(k) != c || !c.holds(now))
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
			int done = 0, inPart = 0;
			progress.set(new BulkProgress(label, 0, p.planned.size()));
			for (int i = 0; i < all.size(); i += BULK_CHUNK)
			{
				List<List<Planned>> chunk = all.subList(i, Math.min(all.size(), i + BULK_CHUNK));
				try
				{
					SureBatch b = checkGroups(chunk, needsLook, KEEP_LINES);
					previewed += b.profitDelta;
					write(b, batches, written, sums);
					inPart += b.inPart;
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
			return new Applied(batches, sums[0], written.size(), p.asked, (int) sums[1], needsLook.size(), previewed, inPart);
		}
		finally
		{
			suggestions.hide(written);
			scan.rescanAfter(batches);
		}
	}

	/**
	 * The check-then-apply of every bulk answer (review N5): plans each answer, groups the plans by engine component and
	 * previews each group. A group whose preview adds no unknown profit and takes no paired units from any sale
	 * ({@link GuessVerifier#clean}) is kept whole; otherwise its answers are added one at a time in sale order, keeping each one that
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
		long at = opt.getClock().getAsLong();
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
				det = scan.detectors(engine.snapshot());
			}
			Suggestion fs = suggestions.view().get(s.getKey()) == null ? null : scan.full(s, det, memo);
			if (fs == null)
			{
				continue; // sorted out or changed meanwhile
			}
			Choice c = fs.choice(choice);
			if (c != null && Det.RECIPE.equals(c.getId()) && !c.getRecords().isEmpty())
			{
				DecisionRecord d = (DecisionRecord) c.getRecords().get(0);
				RecipeBatch batch = RecipeBatch.of(d);
				String lk = s.getAccount() + "|" + s.getItemId() + "|" + d.getTree().getChildren().size() + "|" + batch.getMakes();
				long have = leftover.getOrDefault(lk, 0L);
				if (have >= s.getQty())
				{
					leftover.put(lk, have - s.getQty());
					continue;
				}
				long units = s.getQty() - have;
				leftover.put(lk, batch.batches(units) * batch.getMakes() - units);
			}
			Plan p = answers.plan(fs, choice, null, Origin.BULK, false, opt.getIds(), at);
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
			suggestions.hide(written);
			scan.rescanAfter(batches);
		}
		return new Applied(batches, sums[0], written.size(), asked, (int) sums[1], b.needsLook.size(), b.profitDelta, b.inPart);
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
			answers.remember(eg.getRecords());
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
				catch (Throwable e)
				{
					log.warn("bulk answer failed", e);
					failure = e instanceof RuntimeException ? (RuntimeException) e : new IllegalStateException(e);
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
		return groups(engine, plans, p -> p.plan.getAccount(), p -> items(p.plan.getItems()));
	}

	/** {@link #groups(List)} of anything that belongs to an account and concerns some items. */
	static <P> List<List<P>> groups(LedgerEngine engine, List<P> plans, Function<P, String> accountOf, Function<P, int[]> itemsOf)
	{
		Map<String, List<P>> byAccount = new LinkedHashMap<>();
		for (P p : plans)
		{
			byAccount.computeIfAbsent(accountOf.apply(p), k -> new ArrayList<>()).add(p);
		}
		List<List<P>> out = new ArrayList<>();
		for (Map.Entry<String, List<P>> e : byAccount.entrySet())
		{
			List<P> ps = e.getValue();
			Set<Integer> its = new TreeSet<>();
			for (P p : ps)
			{
				for (int i : itemsOf.apply(p))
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
				for (int item : itemsOf.apply(ps.get(i)))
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
			Map<Integer, List<P>> groups = new LinkedHashMap<>();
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
}
