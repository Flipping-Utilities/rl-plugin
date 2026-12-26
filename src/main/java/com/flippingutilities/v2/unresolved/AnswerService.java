package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.Preview;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.unresolved.UnresolvedService.AnswerException;
import com.flippingutilities.v2.unresolved.UnresolvedService.Applied;
import com.flippingutilities.v2.unresolved.UnresolvedService.Options;
import com.flippingutilities.v2.unresolved.UnresolvedService.Plan;
import com.flippingutilities.v2.unresolved.UnresolvedService.Resolved;
import com.flippingutilities.v2.unresolved.UnresolvedService.RuleEffect;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * Answers: plans a choice into the records it writes ({@link #plan}), previews it, applies it ({@link #accept}) and
 * undoes it ({@link #undo}, {@link #undoResolved}). Every write that spans several engine groups goes through
 * {@link #runAll}: all or nothing, the groups written before a failure are taken back, last first.
 * <p>
 * Threads: the caller's (the sidebar worker; the bulk thread for a background bulk; the detector or check thread when a
 * check plans a guess). It keeps no state but {@link #movements} (concurrent); the engine serializes the writes.
 */
@Slf4j
final class AnswerService
{
	/** The dearest an item can trade for: no price above it is meant. */
	static final long MAX_PRICE = 2_147_483_647L;

	private final LedgerEngine engine;
	private final Options opt;
	private final ScanCoordinator scan;
	private final SuggestionStore suggestions;
	/** Movements this session applied, for undo without reloading. */
	private final Map<String, MovementRecord> movements = new ConcurrentHashMap<>();

	AnswerService(LedgerEngine engine, Options opt, ScanCoordinator scan, SuggestionStore suggestions)
	{
		this.engine = engine;
		this.opt = opt;
		this.scan = scan;
		this.suggestions = suggestions;
	}

	public Plan plan(String key, String choiceId, String input, Origin origin, boolean pinned)
	{
		Suggestion s = suggestions.view().get(key);
		if (s == null)
		{
			return new Plan(null, null, null, "Already sorted out", null);
		}
		s = scan.full(s);
		if (s == null)
		{
			return new Plan(null, null, null, "This changed. Look at it again", null);
		}
		return plan(s, choiceId, input, origin, pinned);
	}

	/** {@link #plan(String, String, String, Origin, boolean)} of a suggestion (in the view or not). */
	Plan plan(Suggestion s, String choiceId, String input, Origin origin, boolean pinned)
	{
		return plan(s, choiceId, input, origin, pinned, opt.getIds());
	}

	Plan plan(Suggestion s, String choiceId, String input, Origin origin, boolean pinned, Supplier<String> ids)
	{
		return plan(s, choiceId, input, origin, pinned, ids, opt.getClock().getAsLong());
	}

	/**
	 * A plan needs the records of the choice: a slimmed backlog suggestion is found again first
	 * ({@link ScanCoordinator#full}). {@code now}: when it is answered; a bulk answer gives all of its answers the same
	 * time, which is how {@link ResolvedHistory} knows them again.
	 */
	Plan plan(Suggestion s, String choiceId, String input, Origin origin, boolean pinned, Supplier<String> ids, long now)
	{
		return plan(s, choiceId, input, origin, pinned, ids, now, null);
	}

	/** @param answerKey the key of the answer it goes with, null for one the player gives */
	private Plan plan(Suggestion s, String choiceId, String input, Origin origin, boolean pinned, Supplier<String> ids, long now, String answerKey)
	{
		s = scan.full(s);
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
		List<LedgerRecord> templates;
		String account = c.getAccount();
		if (c.isLeave())
		{
			templates = Collections.singletonList(Guesses.dismiss(s.getAccount(), s.getItemId(), key));
			account = s.getAccount();
		}
		else if (c.getInput() == Choice.Input.COST)
		{
			Long each = UiFormat.parseGp(input);
			if (each == null || each < 0 || each > MAX_PRICE)
			{
				return new Plan(null, null, null, "Enter a gp amount, like 1.4b or 12,000", c);
			}
			templates = Collections.singletonList(Guesses.opening(s.getAccount(), s.getItemId(), s.getQty(), each * s.getQty(), c.getSoldFrom() - 1));
			account = s.getAccount();
			ids = answerKey == null ? costIds(key) : ids;
		}
		else
		{
			templates = c.getRecords();
		}
		if (templates.isEmpty())
		{
			return new Plan(null, null, null, "Nothing to apply", c);
		}
		List<LedgerRecord> records = Guesses.finish(templates, answerKey != null ? answerKey : key, ids, now, origin, pinned);
		return new Plan(account, answerKey == null && suggestions.isSelling(s) ? FollowedAnswers.marked(records) : records, c.getItems(), null, c);
	}

	/**
	 * The ids of an entered cost and its answer come from the question: two PCs whose player answers it before they sync have one cost then,
	 * the one said last. With two, the units of the second would be in stock. An answer to the same question that counts already keeps its own.
	 */
	private Supplier<String> costIds(String key)
	{
		Set<String> taken = new HashSet<>();
		engine.snapshot().getAnswers().forEach(d -> taken.add(d.getId()));
		int n = 0;
		while (taken.contains(costId(key, n, "answer")))
		{
			n++;
		}
		java.util.Iterator<String> two = java.util.Arrays.asList(costId(key, n, "cost"), costId(key, n, "answer")).iterator();
		return two::next;
	}

	private static String costId(String key, int n, String what)
	{
		return UUID.nameUUIDFromBytes((key + "|" + n + "|" + what).getBytes(StandardCharsets.UTF_8)).toString();
	}

	/** What an order sold after its answer gets the same one ({@link FollowedAnswers}). Throws when the ledger refuses it. */
	void answerLater(DecisionRecord first, Suggestion s, String choiceId, String input, String id)
	{
		int[] n = {0};
		Plan p = plan(s, choiceId, input, first.getOrigin(), first.isPinned(), () -> n[0]++ == 0 ? id : id + "-" + (n[0] - 1),
			opt.getClock().getAsLong(), first.getKey());
		if (p.getError() != null)
		{
			throw new AnswerException(p.getError());
		}
		Applied.Batch b = new Applied.Batch(p.getAccount(), p.getRecords(), p.getItems());
		Failure f = runAll(Collections.singletonList(new LedgerEngine.Group(b.getAccount(), b.getRecords(), items(b.getItems()))), k -> null);
		if (f != null)
		{
			throw new AnswerException(f.cause);
		}
		remember(b.getRecords());
		scan.rescanAfter(Collections.singletonList(b));
	}

	/** What the later parts of an order got after these answers (by id), as it is now. */
	private List<Applied.Batch> later(Set<String> firsts)
	{
		List<Applied.Batch> out = new ArrayList<>();
		for (DecisionRecord d : engine.snapshot().getAnswers())
		{
			String first = FollowedAnswers.firstOf(d.getId());
			if (first == null || !firsts.contains(first))
			{
				continue;
			}
			List<LedgerRecord> recs = new ArrayList<>();
			for (String ref : d.getRefs())
			{
				MovementRecord m = Refs.isMovement(ref) ? movement(d.getAccount(), d.getItemId(), Refs.id(ref)) : null;
				if (m != null)
				{
					recs.add(m);
				}
			}
			recs.add(d);
			out.add(new Applied.Batch(d.getAccount(), recs, new int[]{d.getItemId()}));
		}
		return out;
	}

	/** Takes back what is left for later parts of answers that were undone, on another PC. */
	void undoLater(Set<String> firsts)
	{
		List<Applied.Batch> left = later(firsts);
		if (!left.isEmpty())
		{
			undo(new Applied(left, 0, left.size()));
		}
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
		Suggestion v = suggestions.view().get(key);
		Suggestion s = v != null && v.isLean() ? scan.rescanned(v) : v;
		Choice c = s == null ? null : s.choice(choiceId);
		if (c == null || c.getRule() == null)
		{
			return null;
		}
		if (c.getRule().isDismiss())
		{
			int n = 0;
			for (Suggestion o : suggestions.view().getSuggestions())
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

	/**
	 * Applies one choice. {@code always}: also a standing rule (future only unless {@code alsoPast}). The answer and its
	 * rule are one answer, all or nothing: when the rule can't be written, the answer is taken back, the row stays, and
	 * an {@link AnswerException} says so.
	 */
	public Applied accept(String key, String choiceId, String input, boolean always, boolean alsoPast)
	{
		Suggestion s = suggestions.view().get(key);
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
			scan.rescanAfter(batches);
			throw new AnswerException(f.lost == 0 ? f.cause + (f.undone > 0 ? ". Nothing was changed" : "")
				: "Couldn't apply all of it (" + f.cause + "): " + f.lost + " of " + batches.size() + " parts stay applied");
		}
		long delta = 0;
		for (int k = 0; k < groups.size(); k++)
		{
			delta += groups.get(k).getPreview() == null ? 0 : groups.get(k).getPreview().getProfitDelta();
			remember(batches.get(k).getRecords());
		}
		suggestions.hide(Collections.singleton(key));
		// an answer can pay for part of a sale only: the rest comes back as a question
		scan.rescanAfter(batches);
		return new Applied(batches, delta, 1);
	}

	/** "Leave unresolved" / the cross on a row: a dismissal under the suggestion's key. */
	public Applied dismiss(String key)
	{
		return accept(key, AnswerId.LEAVE, null, false, false);
	}

	/** Keeps the movements an answer wrote (undo from "Resolved this month" deletes them without reloading). */
	void remember(List<LedgerRecord> records)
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
	 * first, each recalculated off the ledger thread and written in slices, {@link BulkAnswers#BULK_CHUNK} at a time).
	 * All or nothing (review B6): when a batch can't be reverted, the batches already reverted are put back, so the answer
	 * stays exactly as it was, and an {@link AnswerException} says so.
	 */
	public void undo(Applied a)
	{
		long now = opt.getClock().getAsLong();
		List<Applied.Batch> bs = new ArrayList<>(a.getBatches());
		// what the order sold since then got the same answer: it goes with this one
		Set<String> ids = new HashSet<>();
		a.getBatches().forEach(b -> b.getRecords().forEach(r -> {
			if (r instanceof DecisionRecord)
			{
				ids.add(((DecisionRecord) r).getId());
			}
		}));
		bs.addAll(later(ids));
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
			scan.rescanAfter(a.getBatches());
		}
	}

	/**
	 * Writes engine groups whatever their effect (an undo, or putting one back), {@link BulkAnswers#BULK_CHUNK} at a
	 * time. Returns the first failure (the groups not written then have no {@code committed} flag), or null.
	 */
	private RuntimeException run(List<LedgerEngine.Group> groups)
	{
		RuntimeException first = null;
		for (int i = 0; i < groups.size(); i += BulkAnswers.BULK_CHUNK)
		{
			List<LedgerEngine.Group> chunk = groups.subList(i, Math.min(groups.size(), i + BulkAnswers.BULK_CHUNK));
			try
			{
				engine.prepare(chunk, BulkAnswers.KEEP_LINES);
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

	static int[] items(int[] items)
	{
		return items == null ? new int[0] : items;
	}

	private static String message(Throwable e)
	{
		Throwable c = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
		return c.getMessage() == null ? c.getClass().getSimpleName() : c.getMessage();
	}

	/** What one listed answer wrote on one account, for {@link #undoResolved}. */
	private static final class Part
	{
		final String account;
		final int item;
		final List<LedgerRecord> records = new ArrayList<>();

		Part(String account, int item)
		{
			this.account = account;
			this.item = item;
		}
	}

	/**
	 * Takes back answers listed by {@link ResolvedHistory} (one, or a whole bulk answer): their decisions are reverted (a
	 * standing rule made with one is turned off) and their movements deleted, one engine group per account and items
	 * recalculated together. All or nothing, as {@link #undo}: when a part can't be written, the parts already written are
	 * put back and an {@link AnswerException} says so. The answers' items are scanned again either way.
	 */
	public void undoResolved(List<Resolved> answers)
	{
		long now = opt.getClock().getAsLong();
		List<Part> parts = new ArrayList<>();
		for (Resolved r : answers)
		{
			// per account, what the answer wrote (as it is now) and the item it concerns
			Map<String, Part> byAccount = new LinkedHashMap<>();
			for (DecisionRecord d : r.getDecisions())
			{
				List<LedgerRecord> recs = byAccount.computeIfAbsent(d.getAccount(), k -> new Part(k, r.getItemId())).records;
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
			parts.addAll(byAccount.values());
		}
		List<Applied.Batch> batches = new ArrayList<>();
		List<LedgerEngine.Group> groups = new ArrayList<>();
		for (List<Part> g : BulkAnswers.groups(engine, parts, p -> p.account, p -> new int[]{p.item}))
		{
			List<LedgerRecord> recs = new ArrayList<>();
			g.forEach(p -> recs.addAll(p.records));
			int[] its = g.stream().mapToInt(p -> p.item).distinct().toArray();
			batches.add(new Applied.Batch(g.get(0).account, recs, its));
			groups.add(new LedgerEngine.Group(g.get(0).account, Guesses.revert(recs, now), its));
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
			scan.rescanAfter(batches);
		}
	}

	MovementRecord movement(String account, int item, String id)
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
}
