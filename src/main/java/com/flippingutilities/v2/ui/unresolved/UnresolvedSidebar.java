package com.flippingutilities.v2.ui.unresolved;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.Preview;
import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryGroup;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.HoldingsSnapshot;
import com.flippingutilities.v2.ui.model.InlineFix;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.model.OlderGroup;
import com.flippingutilities.v2.ui.model.OlderSnapshot;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import com.flippingutilities.v2.ui.model.ResolvedRow;
import com.flippingutilities.v2.ui.model.RuleSummary;
import com.flippingutilities.v2.ui.model.SearchHit;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.SwapPreview;
import com.flippingutilities.v2.ui.model.TradeChoice;
import com.flippingutilities.v2.ui.model.UnresolvedChoice;
import com.flippingutilities.v2.ui.model.UnresolvedDetail;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import com.flippingutilities.v2.ui.model.UnresolvedRow;
import com.flippingutilities.v2.ui.model.UnresolvedSnapshot;
import com.flippingutilities.v2.ui.model.UnresolvedSource;
import com.flippingutilities.v2.unresolved.AnswerId;
import com.flippingutilities.v2.unresolved.Choice;
import com.flippingutilities.v2.unresolved.Det;
import com.flippingutilities.v2.unresolved.Suggestion;
import com.flippingutilities.v2.unresolved.UnresolvedService;
import com.flippingutilities.v2.model.WriteoffMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.Value;

/**
 * The W5 sidebar seams over the Unresolved service: {@link UnresolvedSource} (list, detail, engine-exact previews,
 * the pre-2.0 backlog, "Resolved this month"), the resolve actions ({@link #actions}) and the Profit tile and History
 * inline fixes ({@link #ledger}). Called on the sidebar worker thread; every answer goes through the engine and comes
 * back with an undo.
 */
public final class UnresolvedSidebar implements UnresolvedSource
{
	/** Kinds whose sale value is not counted in profit until answered. */
	static final Set<UnresolvedKind> NOT_COUNTED = EnumSet.of(UnresolvedKind.MISSING_BUY, UnresolvedKind.MADE_FROM_PARTS,
		UnresolvedKind.OTHER_ACCOUNT);
	static final long DAY = Det.DAY;
	static final String[] AGES = {"Under 90 days", "90 days to 1 year", "Over 1 year"};

	@Value
	@Builder
	public static class Options
	{
		@Builder.Default
		Function<String, String> accountNames = a -> a;
		@Builder.Default
		ZoneId zone = ZoneId.systemDefault();
		@Builder.Default
		LongSupplier clock = System::currentTimeMillis;
		/** Session start for the scoped account (the period of a preview). */
		@Builder.Default
		ToLongFunction<AccountScope> sessionStart = s -> 0L;
		/** "Hide history before…" cut-off, or null. */
		@Builder.Default
		Function<AccountScope, Long> hiddenBefore = s -> null;
	}

	private final UnresolvedService service;
	private final LedgerEngine engine;
	private final Options opt;
	/** How the last background bulk answer ended when it failed, shown in place of its progress for a while. */
	private volatile String bulkNote;
	private volatile long bulkNoteUntil;
	/** How long the status line shows a failed background bulk answer. */
	static final long BULK_NOTE_MS = 60_000L;

	public UnresolvedSidebar(UnresolvedService service, LedgerEngine engine, Options options)
	{
		this.service = service;
		this.engine = engine;
		this.opt = options;
	}

	/** Changes whenever the suggestions or the ledger changed (for {@code SidebarSources.version}). */
	public long version()
	{
		return service.version();
	}

	// ================================================================== list

	@Override
	public UnresolvedSnapshot unresolved(AccountScope scope)
	{
		// live guesses are checked during the scan; one the ledger changed under before its pass is checked now
		service.requestChecks(scope, true);
		List<Suggestion> live = sorted(service.suggestions(scope, true));
		List<UnresolvedRow> rows = new ArrayList<>(live.size());
		long notCounted = 0;
		for (Suggestion s : live)
		{
			rows.add(row(s));
			if (NOT_COUNTED.contains(s.getKind()))
			{
				notCounted += Math.abs(s.getStake());
			}
		}
		// the button shows what the click writes: the batch check's numbers, once it is done (review m1)
		List<Suggestion> sureGuesses = service.sure(scope, true);
		UnresolvedService.SureBatch batch = service.sureBatch(sureGuesses);
		Set<String> sure = new java.util.TreeSet<>();
		for (Suggestion s : batch == null ? Collections.<Suggestion>emptyList() : batch.getAccepted())
		{
			sure.add(Det.DECANT.equals(s.getDetector()) ? "decants" : "recipes");
		}
		UnresolvedService.BulkProgress bp = service.getBulkProgress();
		return UnresolvedSnapshot.builder()
			.notCounted(notCounted)
			.rows(rows)
			.newCount(service.newCount(scope))
			.olderCount(service.suggestions(scope, false).size())
			.resolvedThisMonth(service.resolvedThisMonth(scope).size())
			.sureWhat(sure.isEmpty() ? null : String.join(" and ", sure))
			.sureGuesses(batch == null ? 0 : batch.getAccepted().size())
			.sureProfit(batch == null || batch.getAccepted().isEmpty() ? null : batch.getProfitDelta())
			.sureNeedsLook(batch == null ? 0 : batch.getNeedsLook().size())
			.sureChecking(batch == null ? sureGuesses.size() : 0)
			.scanning(!service.view().isComplete())
			.bulkProgress(statusLine(bp))
			.build();
	}

	/** The status line of a bulk answer: its progress while it runs, then for a while how a background one failed. */
	private String statusLine(UnresolvedService.BulkProgress bp)
	{
		if (bp != null)
		{
			return progress(bp);
		}
		String note = bulkNote;
		return note != null && opt.getClock().getAsLong() < bulkNoteUntil ? note : null;
	}

	/** A background bulk answer ended: a failure (or a partial write) stays on the status line for {@link #BULK_NOTE_MS}. */
	private void bulkEnded(String label, UnresolvedService.Applied a, RuntimeException failure)
	{
		String note = null;
		if (failure != null)
		{
			note = label + " failed: " + (failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage())
				+ ". Nothing was changed";
		}
		else if (a != null && a.getFailed() > 0)
		{
			note = label + ": " + UiFormat.exact(a.getFailed()) + " couldn't be applied";
		}
		if (note != null)
		{
			bulkNote = note;
			bulkNoteUntil = opt.getClock().getAsLong() + BULK_NOTE_MS;
		}
	}

	static String progress(UnresolvedService.BulkProgress bp)
	{
		int pct = bp.getTotal() == 0 ? 0 : (int) (100L * bp.getDone() / bp.getTotal());
		return bp.getLabel() + ": " + pct + "%";
	}

	/** Inbox / backlog order: kind, then most at stake, then key. */
	static List<Suggestion> sorted(List<Suggestion> in)
	{
		List<Suggestion> out = new ArrayList<>(in);
		out.sort(Comparator.comparing((Suggestion s) -> s.getKind().ordinal())
			.thenComparing(Comparator.comparingLong((Suggestion s) -> Math.abs(s.getStake())).reversed())
			.thenComparing(Suggestion::getKey));
		return out;
	}

	public UnresolvedRow row(Suggestion s)
	{
		Long effect = s.getGuessResult() == null && s.hasGuess() ? s.guessDelta() : null;
		String headline = s.getKind() == UnresolvedKind.LONG_HELD
			? "held " + UiFormat.duration(opt.getClock().getAsLong() - s.getAtMs())
			: s.getKind() == UnresolvedKind.MISTAKE ? UiFormat.gp(Math.abs(s.getStake())) : "sold " + UiFormat.gp(Math.abs(s.getStake()));
		return UnresolvedRow.builder()
			.key(s.getKey())
			.kind(s.getKind())
			.accountId(s.getAccount())
			.itemId(s.getItemId())
			.itemName(s.getItemName())
			.qty(s.getQty())
			.headline(headline)
			.guess(s.getGuessText() == null ? "no guess" : s.getGuessText())
			.guessEffect(effect)
			.guessResult(effect == null ? s.getGuessResult() : null)
			.confidence(s.getConfidence())
			.checking(s.isUnchecked())
			.gp(Math.abs(s.getStake()))
			.atMs(s.getAtMs())
			.build();
	}

	// ================================================================== detail

	@Override
	public UnresolvedDetail detail(AccountScope scope, String key)
	{
		Suggestion s = checked(key);
		if (s == null || !scope.covers(s.getAccount()))
		{
			return null;
		}
		List<Suggestion> list = sorted(service.suggestions(scope, s.isLive()));
		int index = 1;
		for (int i = 0; i < list.size(); i++)
		{
			if (list.get(i).getKey().equals(key))
			{
				index = i + 1;
				break;
			}
		}
		List<UnresolvedChoice> choices = new ArrayList<>();
		String refused = null;
		for (Choice c : s.getChoices())
		{
			String why = lossRefused(Collections.singletonList(s), c.getId());
			if (why != null)
			{
				refused = why;
				continue;
			}
			choices.add(new UnresolvedChoice(c.getId(), c.getLabel(), c.getEffect(), c.getInput() != Choice.Input.NONE,
				c.getId().equals(s.getGuessChoice())));
		}
		String sale = s.getSaleLine() + (scope.isAll() ? UiFormat.DOT + opt.getAccountNames().apply(s.getAccount()) : "");
		String saw = s.getWhatWeSaw() + (s.isLive() ? "" : " (before 2.0)") + (refused == null ? "" : " " + refused);
		return new UnresolvedDetail(row(s), index, list.size(), sale, saw, choices);
	}

	/**
	 * A suggestion of the view, its guess engine-checked first if it wasn't yet (opening it is when a backlog guess is
	 * checked). When the check fails, the view's row if it is a full one (a lean row has no texts to show).
	 */
	private Suggestion checked(String key)
	{
		try
		{
			return service.checked(key);
		}
		catch (RuntimeException e)
		{
			Suggestion s = service.view().get(key);
			return s == null || s.isLean() ? null : s;
		}
	}

	@Override
	public ChangePreview preview(AccountScope scope, String key, String choiceId, Period period, long nowMs)
	{
		Suggestion s = checked(key);
		Choice c = s == null ? null : s.choice(choiceId);
		if (c == null)
		{
			return ChangePreview.NONE;
		}
		List<ChangePreview.Line> lines = new ArrayList<>();
		Period.Range range = period.resolve(nowMs, opt.getZone(), opt.getSessionStart().applyAsLong(scope), opt.getHiddenBefore().apply(scope));
		String label = period.getKind() == Period.Kind.ALL ? "All-time profit"
			: "Profit " + period.phrase();
		int open = service.suggestions(scope, s.isLive()).size();
		if (c.getInput() != Choice.Input.NONE)
		{
			lines.add(new ChangePreview.Line(label, null, "depends on what you enter", 0));
			lines.add(new ChangePreview.Line("Unresolved", UiFormat.exact(open), UiFormat.exact(open - 1), 1));
			return new ChangePreview(lines);
		}
		if (c.isLeave())
		{
			lines.add(new ChangePreview.Line(label, null, "unchanged", 0));
			lines.add(new ChangePreview.Line("Unresolved", UiFormat.exact(open), UiFormat.exact(open - 1), 1));
			if (NOT_COUNTED.contains(s.getKind()))
			{
				lines.add(new ChangePreview.Line("Not counted", null, UiFormat.gp(Math.abs(s.getStake())) + " stays out", 0));
			}
			return new ChangePreview(lines);
		}
		Preview p;
		try
		{
			p = service.preview(key, choiceId, null);
		}
		catch (RuntimeException e)
		{
			p = null;
		}
		if (p == null)
		{
			lines.add(new ChangePreview.Line("Can't apply", null, "the sale changed meanwhile", -1));
			return new ChangePreview(lines);
		}
		long inPeriod = 0;
		for (TransactionRecord t : p.getAdded())
		{
			inPeriod += range.contains(t.getClosedAt()) && t.getProfit() != null ? t.getProfit() : 0;
		}
		for (TransactionRecord t : p.getRemoved())
		{
			inPeriod -= range.contains(t.getClosedAt()) && t.getProfit() != null ? t.getProfit() : 0;
		}
		long before = engine.totals(range.getFromMs(), range.getToMs(), accounts(scope)).join().getTotal().getProfit();
		lines.add(new ChangePreview.Line(label, UiFormat.gp(before), UiFormat.gp(before + inPeriod), Long.signum(inPeriod)));
		if (p.getProfitDelta() != inPeriod)
		{
			lines.add(new ChangePreview.Line("Earlier profit", null, UiFormat.signedGp(p.getProfitDelta() - inPeriod),
				Long.signum(p.getProfitDelta() - inPeriod)));
		}
		int after = unresolvedAfter(scope, s, p);
		lines.add(new ChangePreview.Line("Unresolved", UiFormat.exact(open), UiFormat.exact(after), Integer.signum(open - after)));
		if (p.getUnresolvedValueDelta() != 0)
		{
			lines.add(new ChangePreview.Line("Not counted", null, UiFormat.signedGp(p.getUnresolvedValueDelta()), -Long.signum(p.getUnresolvedValueDelta())));
		}
		Map<Pool, long[]> pools = new TreeMap<>();
		for (Preview.LotDelta d : p.getLots())
		{
			long[] v = pools.computeIfAbsent(d.getPool() == null ? Pool.FLIP : d.getPool(), k -> new long[2]);
			v[0] += d.getQtyBefore();
			v[1] += d.getQtyAfter();
		}
		for (Map.Entry<Pool, long[]> e : pools.entrySet())
		{
			if (e.getValue()[0] != e.getValue()[1])
			{
				lines.add(new ChangePreview.Line(e.getKey().label(), UiFormat.qty(e.getValue()[0]), UiFormat.qty(e.getValue()[1]), 0));
			}
		}
		return new ChangePreview(lines);
	}

	/**
	 * The open count of the suggestion's list (inbox or backlog) once a previewed choice is applied: this one goes, and so
	 * does every other open sale the preview pays in full (a batch that also covers another missing buy); every sale the
	 * preview leaves with fewer paired units that isn't open yet becomes a new one.
	 */
	int unresolvedAfter(AccountScope scope, Suggestion s, Preview p)
	{
		// sold units the preview pairs (negative: units that lose their buy), by trade
		Map<String, Long> net = new HashMap<>();
		for (TransactionRecord t : p.getAdded())
		{
			t.getOutputs().stream().filter(l -> Refs.isFill(l.getRef())).forEach(l -> net.merge(Refs.id(l.getRef()), l.qty(), Long::sum));
		}
		for (TransactionRecord t : p.getRemoved())
		{
			t.getOutputs().stream().filter(l -> Refs.isFill(l.getRef())).forEach(l -> net.merge(Refs.id(l.getRef()), -l.qty(), Long::sum));
		}
		List<Suggestion> list = service.suggestions(scope, s.isLive());
		int after = list.size() - 1;
		for (Suggestion o : list)
		{
			if (o.getKey().equals(s.getKey()) || !NOT_COUNTED.contains(o.getKind()) || o.getUncovered() <= 0)
			{
				continue;
			}
			long paired = 0;
			for (String a : o.getRecord().getAnchors())
			{
				paired += net.getOrDefault(a, 0L);
			}
			if (paired >= o.getUncovered())
			{
				after--;
			}
		}
		Set<String> open = new java.util.HashSet<>();
		for (Suggestion o : service.suggestions(scope, null))
		{
			open.addAll(o.getRecord().getAnchors());
		}
		for (Map.Entry<String, Long> e : net.entrySet())
		{
			if (e.getValue() < 0 && !open.contains(e.getKey()))
			{
				after++;
			}
		}
		return Math.max(0, after);
	}

	private Set<String> accounts(AccountScope scope)
	{
		return scope.isAll() ? null : Collections.singleton(scope.getAccountId());
	}

	@Override
	public RuleSummary rule(AccountScope scope, String key, String choiceId)
	{
		Suggestion s = service.view().get(key);
		if (s == null || !scope.covers(s.getAccount()))
		{
			return null;
		}
		try
		{
			UnresolvedService.RuleEffect e = service.ruleEffect(key, choiceId);
			Suggestion f = s.isLean() ? service.checked(key) : s; // a lean backlog row has no rules: its full form does
			Choice c = f == null ? null : f.choice(choiceId);
			if (c == null || c.getRule() == null)
			{
				return null;
			}
			return e == null ? null : new RuleSummary(e.getText(), e.getPastMatches(), e.getPastProfitDelta(), c.getRule().isDismiss());
		}
		catch (RuntimeException e)
		{
			return null;
		}
	}

	@Override
	public void markSeen(AccountScope scope)
	{
		service.markSeen();
	}

	// ================================================================== older than 2.0

	@Override
	public OlderSnapshot older(AccountScope scope)
	{
		// the backlog is on screen: check its guesses in the background (inline: now); every refresh keeps it going
		service.requestChecks(scope, false);
		long now = opt.getClock().getAsLong();
		Map<String, List<Suggestion>> groups = new LinkedHashMap<>();
		for (Suggestion s : sorted(service.suggestions(scope, false)))
		{
			groups.computeIfAbsent(groupKey(s, now), k -> new ArrayList<>()).add(s);
		}
		List<OlderGroup> out = new ArrayList<>();
		long cost = 0;
		Long worth = null;
		int count = 0, checking = 0;
		for (Map.Entry<String, List<Suggestion>> e : groups.entrySet())
		{
			OlderGroup g = group(e.getKey(), e.getValue());
			out.add(g);
			count += g.getCount();
			checking += g.getChecking();
			cost += g.getAtCost();
			if (g.getWorthNow() != null)
			{
				worth = (worth == null ? 0 : worth) + g.getWorthNow();
			}
		}
		out.sort(Comparator.comparing((OlderGroup g) -> g.getKind().ordinal()).thenComparing(OlderGroup::getKey));
		return OlderSnapshot.builder().count(count).atCost(cost).worthNow(worth).groups(out).checking(checking)
			.progress(statusLine(service.getBulkProgress())).build();
	}

	public static String groupKey(Suggestion s, long now)
	{
		long age = now - s.getAtMs();
		int bucket = age < 90 * DAY ? 0 : age < 365 * DAY ? 1 : 2;
		return s.getKind().name() + "|" + bucket;
	}

	private OlderGroup group(String key, List<Suggestion> list)
	{
		UnresolvedKind kind = list.get(0).getKind();
		int bucket = Integer.parseInt(key.substring(key.indexOf('|') + 1));
		long cost = 0;
		Long worth = null;
		int sure = 0;
		long guessDelta = 0;
		int guesses = 0;
		int checking = 0;
		Map<String, Integer> common = new LinkedHashMap<>();
		Map<String, Long> deltas = new HashMap<>();
		Set<String> names = new java.util.LinkedHashSet<>();
		for (Suggestion s : list)
		{
			cost += Math.abs(s.getStake());
			Long value = service.worthNow(s);
			if (value != null)
			{
				worth = (worth == null ? 0 : worth) + value;
			}
			if (s.getConfidence() == Confidence.SURE)
			{
				sure++;
			}
			if (s.isUnchecked())
			{
				checking++;
			}
			if (s.hasGuess() && bulkGuess(s))
			{
				guesses++;
				Long gd = s.guessDelta();
				guessDelta += gd == null ? 0 : gd;
			}
			for (int i = 0; i < s.choiceCount(); i++)
			{
				if (s.choiceInput(i) == Choice.Input.NONE)
				{
					Long d = s.choiceDelta(i);
					common.merge(s.choiceId(i), 1, Integer::sum);
					deltas.merge(s.choiceId(i), d == null ? 0 : d, Long::sum);
				}
			}
			if (names.size() < 4)
			{
				names.add(s.getItemName());
			}
		}
		List<OlderGroup.Answer> answers = new ArrayList<>();
		List<Suggestion> sureList = sureOf(list);
		if (!sureList.isEmpty())
		{
			// the label is the batch check's result (what the click writes); it runs once every guess has its own check
			UnresolvedService.SureBatch b = checking == 0 ? service.sureBatch(sureList) : null;
			if (b == null)
			{
				checking += sureList.size();
				sure -= sureList.size();
			}
			else
			{
				sure -= sureList.size() - b.getAccepted().size();
				if (!b.getAccepted().isEmpty())
				{
					answers.add(new OlderGroup.Answer(SURE, "Use each sure guess (" + b.getAccepted().size() + " of " + list.size() + ")",
						"profit " + UiFormat.signedGp(b.getProfitDelta()) + (b.getNeedsLook().isEmpty() ? ""
							: UiFormat.DOT + UiFormat.exact(b.getNeedsLook().size()) + " left to answer one by one")));
				}
			}
		}
		if (guesses > 0)
		{
			// the other guesses' effects are the detectors' estimates; the click checks them as a batch (review M21, N5)
			answers.add(new OlderGroup.Answer(GUESS, guesses == list.size() ? "Use each guess" : "Use each guess (" + guesses + " of "
				+ list.size() + ")", "est. profit " + UiFormat.signedGp(guessDelta)));
		}
		String note = null;
		for (Map.Entry<String, Integer> e : common.entrySet())
		{
			String label = bulkLabel(kind, e.getKey());
			if (label == null || e.getValue() < list.size())
			{
				continue;
			}
			long d = deltas.getOrDefault(e.getKey(), 0L);
			if (Det.LOSS_ANSWERS.contains(e.getKey()) && d < 0)
			{
				long allTime = allTimeOf(list);
				if (Det.lossOutOfScale(-d, allTime))
				{
					// more than the accounts ever made: not a loss the user had, so not one to click (sold or used elsewhere)
					note = Det.outOfScaleReason(-d, allTime, "these");
					continue;
				}
			}
			String effect = AnswerId.LEAVE.equals(e.getKey()) ? (kind == UnresolvedKind.LONG_HELD ? "no change" : "stays out of profit")
				: d == 0 ? "no profit change" : "profit " + UiFormat.signedGp(d);
			answers.add(new OlderGroup.Answer(e.getKey(), label, effect));
		}
		return OlderGroup.builder().key(key).kind(kind).age(AGES[bucket]).count(list.size()).atCost(cost).worthNow(worth).sure(sure).checking(checking)
			.answers(answers).examples(String.join(", ", names) + (list.size() > names.size() ? ", …" : "")).note(note).build();
	}

	public static final String GUESS = "guess";
	public static final String SURE = "sure";
	/** What each row of a backlog group answers for a group answer (null: the row is skipped). */
	public static Function<Suggestion, String> pick(String answerId)
	{
		if (GUESS.equals(answerId))
		{
			return s -> bulkGuess(s) ? s.getGuessChoice() : null;
		}
		return s -> s.hasChoice(answerId) ? answerId : null;
	}

	/** All-time profit of the accounts these rows belong to (what a loss answer is weighed against). */
	private long allTimeOf(List<Suggestion> rows)
	{
		Set<String> accounts = new java.util.TreeSet<>();
		for (Suggestion s : rows)
		{
			accounts.add(s.getAccount());
		}
		return service.allTimeProfit(accounts);
	}

	/**
	 * Why a loss answer ("Used up", "count as a loss") isn't offered for these rows, or null when it is: the loss would
	 * be more than their accounts ever made ({@link Det#lossOutOfScale}).
	 */
	String lossRefused(List<Suggestion> rows, String choiceId)
	{
		if (!Det.LOSS_ANSWERS.contains(choiceId))
		{
			return null;
		}
		long loss = 0;
		for (Suggestion s : rows)
		{
			if (s.getKind() == UnresolvedKind.LONG_HELD && s.hasChoice(choiceId))
			{
				loss += Math.abs(s.getStake());
			}
		}
		if (loss <= Det.LOSS_FLOOR)
		{
			return null;
		}
		long allTime = allTimeOf(rows);
		return Det.lossOutOfScale(loss, allTime) ? Det.outOfScaleReason(loss, allTime, rows.size() == 1 ? "they" : "these") : null;
	}

	/**
	 * Guesses "Use each guess" applies: everything but recipe and decant guesses and broken-record deletions (review M21,
	 * M25, N5). Recipe and decant guesses go through "Use each sure guess" only, with its stricter batch check; the
	 * unconfirmed ones use old stock or change other sales, so they are answered one by one.
	 */
	public static boolean bulkGuess(Suggestion s)
	{
		return !Det.BROKEN.equals(s.getDetector()) && !Det.bulkSure(s.getDetector());
	}

	/** The sure recipe and decant guesses of a backlog group ("Use each sure guess"). */
	public static List<Suggestion> sureOf(List<Suggestion> list)
	{
		List<Suggestion> out = new ArrayList<>();
		for (Suggestion s : list)
		{
			if (Det.bulkSure(s.getDetector()) && s.getConfidence() == Confidence.SURE && s.hasGuess())
			{
				out.add(s);
			}
		}
		return out;
	}

	static String bulkLabel(UnresolvedKind kind, String choiceId)
	{
		switch (choiceId)
		{
			case AnswerId.LEAVE:
				return kind == UnresolvedKind.LONG_HELD ? "Keep all as Flip stock" : "Leave all unresolved";
			case AnswerId.INVEST:
				return "Move all to Investments";
			case AnswerId.KEPT_POOL:
				return "Move all to Kept";
			case AnswerId.USED:
				return "All used up (expense)";
			case AnswerId.OUTSIDE:
				return "All sold or used elsewhere: just close";
			case AnswerId.GONE_CLOSE:
				return "Mark all as gone: just close";
			case AnswerId.GONE_LOSS:
				return "Mark all as gone: count as a loss";
			default:
				return null;
		}
	}

	public List<Suggestion> olderGroup(AccountScope scope, String groupKey)
	{
		long now = opt.getClock().getAsLong();
		return service.suggestions(scope, false).stream().filter(s -> groupKey(s, now).equals(groupKey)).collect(Collectors.toList());
	}

	// ================================================================== resolved this month

	@Override
	public List<ResolvedRow> resolved(AccountScope scope)
	{
		List<ResolvedRow> out = new ArrayList<>();
		for (UnresolvedService.Resolved r : service.resolvedThisMonth(scope))
		{
			out.add(new ResolvedRow(r.getKey(), r.getItemId(), r.getItemName(), r.getWhat(), r.getAt(),
				scope.isAll() ? opt.getAccountNames().apply(r.getAccount()) : null));
		}
		return out;
	}

	// ================================================================== hooks

	/** Short text for W11's {@code [Flip]} line about a sale with a missing buy ("guess: from Kept"), or null. */
	public String chatHint(String account, int itemId, String tradeId)
	{
		Suggestion s = service.forSale(account, itemId, tradeId);
		if (s == null || s.getGuessText() == null)
		{
			return null;
		}
		Long gd = s.guessDelta();
		String effect = gd != null && gd != 0 ? " " + UiFormat.signedGp(gd) : "";
		return "guess: " + com.flippingutilities.v2.ui.components.Seg.plain(s.getGuessText()) + effect;
	}

	/** {@link #chatHint} as W11's hook ({@code LiveLoop.setMissingBuyHint}). */
	public com.flippingutilities.v2.ingame.MissingBuyHint missingBuyHint()
	{
		return sale -> chatHint(sale.getAccountId(), sale.getItemId(), sale.getTradeId());
	}

	/** The Profit tile and History rows with the Unresolved data on top of another ledger source. */
	public LedgerSource ledger(LedgerSource delegate)
	{
		return new Ledger(delegate);
	}

	/** The resolve actions on top of another action source (which keeps everything else). */
	public SidebarActions actions(SidebarActions delegate)
	{
		return new Actions(delegate);
	}

	private final class Ledger implements LedgerSource
	{
		private final LedgerSource d;

		Ledger(LedgerSource d)
		{
			this.d = d;
		}

		@Override
		public List<com.flippingutilities.v2.ui.model.AccountRef> accounts()
		{
			return d.accounts();
		}

		@Override
		public long sessionStartMs(AccountScope scope)
		{
			return d.sessionStartMs(scope);
		}

		@Override
		public ProfitSnapshot profit(AccountScope scope, Period period, long nowMs)
		{
			ProfitSnapshot p = d.profit(scope, period, nowMs);
			if (p == null)
			{
				return null;
			}
			List<Suggestion> live = service.suggestions(scope, true);
			long notCounted = live.stream().filter(s -> NOT_COUNTED.contains(s.getKind())).mapToLong(s -> Math.abs(s.getStake())).sum();
			int newCount = service.newCount(scope);
			boolean show = !live.isEmpty() || !service.resolvedThisMonth(scope).isEmpty() || !service.suggestions(scope, false).isEmpty();
			return p.toBuilder().showUnresolved(show || p.isShowUnresolved()).unresolvedCount(live.size()).unresolvedNotCounted(notCounted)
				.unresolvedNew(newCount > 0).build();
		}

		@Override
		public HoldingsSnapshot holdings(AccountScope scope, long nowMs)
		{
			return d.holdings(scope, nowMs);
		}

		@Override
		public ItemPageSnapshot item(AccountScope scope, int itemId, ItemQuery query, long nowMs)
		{
			ItemPageSnapshot p = d.item(scope, itemId, query, nowMs);
			if (p == null || p.getGroups().isEmpty())
			{
				return p;
			}
			List<Suggestion> sales = new ArrayList<>();
			for (Suggestion s : service.suggestions(scope, null))
			{
				if (s.getItemId() == itemId && NOT_COUNTED.contains(s.getKind()) && s.hasGuess())
				{
					sales.add(s);
				}
			}
			if (sales.isEmpty())
			{
				return p;
			}
			List<HistoryGroup> groups = new ArrayList<>(p.getGroups().size());
			for (HistoryGroup g : p.getGroups())
			{
				List<HistoryEntry> rows = new ArrayList<>(g.getEntries().size());
				for (HistoryEntry e : g.getEntries())
				{
					Suggestion s = e.getKind() == HistoryKind.MISSING_BUY && e.getFix() == null ? match(scope, sales, e) : null;
					rows.add(s == null ? e : e.toBuilder().fix(new InlineFix(s.getKey(), s.getGuessText(), s.guessDelta(), "Use guess", "Other answers…")).build());
				}
				groups.add(rows.equals(g.getEntries()) ? g : g.toBuilder().entries(rows).build());
			}
			return p.toBuilder().groups(groups).build();
		}

		private Suggestion match(AccountScope scope, List<Suggestion> sales, HistoryEntry e)
		{
			Suggestion best = null;
			long bestGap = 2 * 60_000L;
			for (Suggestion s : sales)
			{
				if (scope.isAll() && e.getAccountName() != null && !e.getAccountName().equals(opt.getAccountNames().apply(s.getAccount())))
				{
					continue;
				}
				long gap = Math.abs(s.getAtMs() - e.getAtMs());
				if (gap <= bestGap)
				{
					best = s;
					bestGap = gap;
				}
			}
			return best;
		}

		@Override
		public List<SearchHit> searchMine(AccountScope scope, String query, int max)
		{
			return d.searchMine(scope, query, max);
		}
	}

	private final class Actions implements SidebarActions
	{
		private final SidebarActions d;

		Actions(SidebarActions d)
		{
			this.d = d;
		}

		@Override
		public boolean supports(Kind kind)
		{
			return kind == Kind.RESOLVE || d != null && d.supports(kind);
		}

		@Override
		public ActionResult resetSession(AccountScope scope)
		{
			return d.resetSession(scope);
		}

		@Override
		public ActionResult hideHistoryBefore(AccountScope scope, LocalDate day)
		{
			return d.hideHistoryBefore(scope, day);
		}

		@Override
		public boolean starred(AccountScope scope, int itemId)
		{
			return d.starred(scope, itemId);
		}

		@Override
		public ActionResult setStarred(AccountScope scope, int itemId, String itemName, boolean starred)
		{
			return d.setStarred(scope, itemId, itemName, starred);
		}

		@Override
		public String searchCode(AccountScope scope, int itemId)
		{
			return d.searchCode(scope, itemId);
		}

		@Override
		public ActionResult setSearchCode(AccountScope scope, int itemId, String itemName, String code)
		{
			return d.setSearchCode(scope, itemId, itemName, code);
		}

		@Override
		public List<TradeChoice> tradesOf(AccountScope scope, int itemId, String historyKey)
		{
			return d.tradesOf(scope, itemId, historyKey);
		}

		@Override
		public ChangePreview previewTakeBack(int itemId, String choiceKey)
		{
			return d.previewTakeBack(itemId, choiceKey);
		}

		@Override
		public ActionResult takeBack(int itemId, String choiceKey)
		{
			return d.takeBack(itemId, choiceKey);
		}

		@Override
		public ActionResult bringBack(int itemId, String historyKey)
		{
			return d.bringBack(itemId, historyKey);
		}

		@Override
		public ChangePreview previewMove(AccountScope scope, String holdingKey, MoveTarget target, long qty)
		{
			return d.previewMove(scope, holdingKey, target, qty);
		}

		@Override
		public ActionResult move(AccountScope scope, String holdingKey, MoveTarget target, long qty, boolean future)
		{
			return d.move(scope, holdingKey, target, qty, future);
		}

		@Override
		public ActionResult markGone(AccountScope scope, String holdingKey, long qty, WriteoffMode mode)
		{
			return d.markGone(scope, holdingKey, qty, mode);
		}

		@Override
		public SwapPreview previewSwap(AccountScope scope, int itemId, String historyKey)
		{
			return d.previewSwap(scope, itemId, historyKey);
		}

		@Override
		public List<TradeChoice> recipesOf(AccountScope scope, int itemId, String historyKey)
		{
			return d.recipesOf(scope, itemId, historyKey);
		}

		@Override
		public ChangePreview previewMakeFrom(int itemId, String choiceKey)
		{
			return d.previewMakeFrom(itemId, choiceKey);
		}

		@Override
		public ActionResult makeFrom(int itemId, String choiceKey)
		{
			return d.makeFrom(itemId, choiceKey);
		}

		@Override
		public ActionResult applySwap(AccountScope scope, int itemId, String historyKey)
		{
			return d.applySwap(scope, itemId, historyKey);
		}

		@Override
		public ActionResult acceptGuess(AccountScope scope, String key)
		{
			Suggestion s = service.view().get(key);
			if (s == null || s.getGuessChoice() == null)
			{
				return ActionResult.failed("That sale was sorted out meanwhile");
			}
			return answer(s, s.getGuessChoice(), null, false, false);
		}

		@Override
		public ActionResult dismiss(AccountScope scope, String key)
		{
			Suggestion s = service.view().get(key);
			if (s == null)
			{
				return ActionResult.failed("That sale was sorted out meanwhile");
			}
			return answer(s, AnswerId.LEAVE, null, false, false);
		}

		@Override
		public ActionResult applyChoice(AccountScope scope, String key, String choiceId, String input, boolean always)
		{
			return applyChoice(scope, key, choiceId, input, always, false);
		}

		@Override
		public ActionResult applyChoice(AccountScope scope, String key, String choiceId, String input, boolean always, boolean alsoPast)
		{
			Suggestion s = service.view().get(key);
			if (s == null)
			{
				return ActionResult.failed("That sale was sorted out meanwhile");
			}
			return answer(s, choiceId, input, always, alsoPast);
		}

		private ActionResult answer(Suggestion s, String choiceId, String input, boolean always, boolean alsoPast)
		{
			// the toast reads the choice's label and rule: a lean backlog row's full form has them (rebuilt once per snapshot)
			Suggestion f = s.isLean() ? checked(s.getKey()) : s;
			Choice c = (f == null ? s : f).choice(choiceId);
			String refused = lossRefused(Collections.singletonList(s), choiceId);
			if (refused != null)
			{
				return ActionResult.failed(refused);
			}
			try
			{
				UnresolvedService.Applied a = service.accept(s.getKey(), choiceId, input, always, alsoPast);
				String what = c == null ? "Answered" : UnresolvedDetailText.toast(c.getLabel());
				String profit = a.getProfitDelta() == 0 ? "" : UiFormat.DOT + "profit " + UiFormat.signedGp(a.getProfitDelta());
				String rule = always && c != null && c.getRule() != null ? UiFormat.DOT + "rule saved" : "";
				String subject = what.contains(s.getItemName()) ? what : what + ": " + s.getItemName();
				return ActionResult.done(subject + profit + rule, () -> {
					service.undo(a);
				});
			}
			catch (UnresolvedService.AnswerException e)
			{
				return ActionResult.failed(e.getMessage());
			}
		}

		@Override
		public ActionResult acceptAllSure(AccountScope scope)
		{
			return acceptSure(service.sure(scope, true));
		}

		/** Sure guesses, checked as a batch by the engine first; the ones that change each other are left for a look. */
		private ActionResult acceptSure(List<Suggestion> sure)
		{
			if (sure.isEmpty())
			{
				return ActionResult.failed("No sure guesses left");
			}
			try
			{
				// the batch the button showed, when it still holds; checked now otherwise (the ledger changed since)
				UnresolvedService.SureBatch shown = service.sureBatch(sure);
				UnresolvedService.SureBatch b = shown != null ? shown : service.checkSure(sure);
				int n = b.getAccepted().size();
				String look = b.getNeedsLook().isEmpty() ? "" : UiFormat.DOT + UiFormat.exact(b.getNeedsLook().size())
					+ (b.getNeedsLook().size() == 1 ? " needs" : " need") + " a look";
				if (n == 0)
				{
					return ActionResult.failed("No guess is sure once checked together" + look);
				}
				UnresolvedService.Applied a = service.acceptSure(b, "Accepting sure guesses");
				return done(a, "Accepted " + UiFormat.exact(a.getSuggestions()) + " sure " + (a.getSuggestions() == 1 ? "guess" : "guesses"),
					look);
			}
			catch (UnresolvedService.AnswerException e)
			{
				return ActionResult.failed(e.getMessage());
			}
		}

		/** The toast of a bulk answer: what was written, the ledger's profit change, what was left out; with undo. */
		private ActionResult done(UnresolvedService.Applied a, String message, String extra)
		{
			String profit = a.getProfitDelta() == 0 ? "" : UiFormat.DOT + "profit " + UiFormat.signedGp(a.getProfitDelta());
			String failed = a.getFailed() == 0 ? "" : UiFormat.DOT + UiFormat.exact(a.getFailed()) + " couldn't be applied";
			if (a.getSuggestions() == 0)
			{
				return ActionResult.failed("Nothing was applied" + failed + extra);
			}
			return ActionResult.done(message + profit + failed + extra, () -> service.undo(a));
		}

		@Override
		public ActionResult answerOlder(AccountScope scope, String groupKey, String answerId)
		{
			List<Suggestion> group = olderGroup(scope, groupKey);
			if (group.isEmpty())
			{
				return ActionResult.failed("That group was sorted out meanwhile");
			}
			if (SURE.equals(answerId))
			{
				return acceptSure(sureOf(group));
			}
			String refused = lossRefused(group, answerId);
			if (refused != null)
			{
				return ActionResult.failed(refused);
			}
			Function<Suggestion, String> pick = pick(answerId);
			String label = UiFormat.exact(group.size()) + " older " + (group.size() == 1 ? "sale" : "sales");
			if (service.runsInBackground(group.size()))
			{
				// the answer runs in the background; its undo works once it is done (review M24), and a failure shows on
				// the status line (the toast is already gone by then)
				String running = "Sorting out " + label;
				java.util.concurrent.atomic.AtomicReference<UnresolvedService.Applied> ref = new java.util.concurrent.atomic.AtomicReference<>();
				java.util.concurrent.atomic.AtomicReference<RuntimeException> failed = new java.util.concurrent.atomic.AtomicReference<>();
				service.bulkAsync(group, pick, running, (a, e) -> {
					ref.set(a);
					failed.set(e);
					bulkEnded(running, a, e);
				});
				return ActionResult.done(running + " in the background", () -> {
					UnresolvedService.Applied a = ref.get();
					if (a == null)
					{
						throw new UnresolvedService.AnswerException(failed.get() != null ? "It failed: nothing to undo"
							: "It is still running: undo once it is done");
					}
					service.undo(a);
				});
			}
			return bulk(group, pick, "Sorted out " + label);
		}

		private ActionResult bulk(List<Suggestion> targets, Function<Suggestion, String> pick, String message)
		{
			try
			{
				UnresolvedService.Applied a = service.bulk(targets, pick, message);
				String of = a.getSuggestions() == a.getAsked() ? "" : " (" + UiFormat.exact(a.getSuggestions()) + " of "
					+ UiFormat.exact(a.getAsked()) + ")";
				String look = a.getNeedsLook() == 0 ? "" : UiFormat.DOT + UiFormat.exact(a.getNeedsLook()) + " left to answer one by one (they"
					+ " would change other sales or add an unknown cost)";
				return done(a, message + of, look);
			}
			catch (UnresolvedService.AnswerException e)
			{
				return ActionResult.failed(e.getMessage());
			}
		}

		@Override
		public ActionResult undoResolved(AccountScope scope, String resolvedKey)
		{
			for (UnresolvedService.Resolved r : service.resolvedThisMonth(scope))
			{
				if (r.getKey().equals(resolvedKey))
				{
					try
					{
						service.undoResolved(r);
					}
					catch (UnresolvedService.AnswerException e)
					{
						return ActionResult.failed(e.getMessage());
					}
					return ActionResult.done("Undone: " + r.getItemName() + " is back in Unresolved", null);
				}
			}
			return ActionResult.failed("That answer is gone");
		}
	}

	/** Toast wording from a choice label. */
	static final class UnresolvedDetailText
	{
		static String toast(String label)
		{
			String l = label.replace("…", "");
			if (l.startsWith("It was my "))
			{
				return "Used " + l.substring("It was my ".length());
			}
			if (l.startsWith("Don't count it") || l.startsWith("Leave unresolved") || l.startsWith("It was a regular flip") || l.startsWith("Keep it as Flip stock"))
			{
				return "Won't ask again";
			}
			int colon = l.indexOf(':');
			return colon > 0 ? l.substring(0, colon) : l;
		}
	}
}
