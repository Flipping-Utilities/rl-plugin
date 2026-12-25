package com.flippingutilities.v2.ui.unresolved;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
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
import com.flippingutilities.v2.ui.model.UnresolvedGroup;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.Value;

/**
 * The W5 sidebar seams over the Unresolved service: {@link UnresolvedSource} (list, detail, engine-exact previews,
 * the groups answered in bulk, the answers given lately), the resolve actions ({@link #actions}) and the Profit tile and History
 * inline fixes ({@link #ledger}). Called on the sidebar worker thread; every answer goes through the engine and comes
 * back with an undo.
 */
public final class UnresolvedSidebar implements UnresolvedSource
{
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
		@Builder.Default
		java.util.function.IntFunction<String> itemNames = i -> "Item " + i;
	}

	/** Bulk answers up to this many are checked for their preview; a larger one shows the detectors' estimate. */
	static final int PREVIEW_MAX = 200;
	/** Rows of a group its page gets, the biggest first; it shows them a page at a time. */
	static final int GROUP_ROWS = 1_000;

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
			rows.add(row(scope, s));
			notCounted += notCounted(s);
		}
		List<Suggestion> waiting = service.waiting(scope);
		notCounted += waiting.stream().mapToLong(UnresolvedSidebar::notCounted).sum();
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
			.waiting(waiting.size())
			.rows(rows)
			.newCount(service.newCount(scope))
			.olderCount(service.suggestions(scope, false).size())
			.answered(service.recentAnswers(scope).size())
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

	/** Sale value of a suggestion that isn't in profit until it is answered: its units have no buy. */
	private static long notCounted(Suggestion s)
	{
		return s.getUncovered() > 0 ? Math.abs(s.getStake()) : 0;
	}

	public UnresolvedRow row(AccountScope scope, Suggestion s)
	{
		Long effect = s.hasGuess() ? s.guessDelta() : null;
		String ago = UiFormat.duration(opt.getClock().getAsLong() - s.getAtMs());
		// a pairing's stake is what its answer changes, not what the sale brought in
		String headline = s.getKind() == UnresolvedKind.LONG_HELD ? "held " + ago
			: s.getKind() == UnresolvedKind.REVERSE ? "sold " + ago + " ago"
			// late trades to recalculate have no amount
			: s.getStake() == 0 ? null : s.getKind() == UnresolvedKind.MISTAKE ? order(s) + UiFormat.gp(Math.abs(s.getStake())) : "sold " + UiFormat.gp(Math.abs(s.getStake()));
		return UnresolvedRow.builder()
			.key(s.getKey())
			.kind(s.getKind())
			.accountId(s.getAccount())
			.accountName(scope.isAll() ? opt.getAccountNames().apply(s.getAccount()) : null)
			.itemId(s.getItemId())
			.itemName(s.getItemName())
			.qty(s.getQty())
			.headline(headline)
			.guess(s.getGuessText())
			.guessEffect(effect)
			.guessNote(covers(s))
			.confidence(s.getConfidence())
			.checking(s.isUnchecked())
			.gp(Math.abs(s.getStake()))
			.atMs(s.getAtMs())
			.build();
	}

	/** "bought " or "sold " of an order the plugin has twice; empty for a lean row, which has no texts. */
	private static String order(Suggestion s)
	{
		return s.isLean() || s.getSaleLine() == null ? "" : s.getSaleLine().startsWith("bought") ? "bought " : "sold ";
	}

	/** "covers 3 of 5" when the guess has a buy for only a part of the sale, else null (also for a lean row). */
	private static String covers(Suggestion s)
	{
		Choice guess = s.isLean() || !s.hasGuess() || s.getUncovered() <= 0 ? null : s.guess();
		String note = guess == null ? null : guess.getEffect();
		return note != null && note.startsWith("covers ") ? note : null;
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
		List<Suggestion> list = sorted(s.isLive() ? service.suggestions(scope, true) : inGroup(scope, groupKey(s, opt.getClock().getAsLong())));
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
		for (Choice c : s.getChoices())
		{
			if (lossRefused(Collections.singletonList(s), c.getId()) != null)
			{
				continue;
			}
			choices.add(new UnresolvedChoice(c.getId(), label(s, c), c.getProfitDelta(), note(s, c), c.getInput() != Choice.Input.NONE,
				c.getId().equals(s.getGuessChoice())));
		}
		String sale = s.getSaleLine() + (scope.isAll() ? UiFormat.DOT + opt.getAccountNames().apply(s.getAccount()) : "");
		String saw = s.getWhatWeSaw() + (s.isLive() ? "" : " (before 2.0)");
		return new UnresolvedDetail(row(scope, s), index, list.size(), sale, saw, choices,
			index > 1 ? list.get(index - 2).getKey() : null, index < list.size() ? list.get(index).getKey() : null);
	}

	/** An answer in the player's words: what the item is to them, not where the plugin files it (the preview shows that). */
	private static String label(Suggestion s, Choice c)
	{
		if (s.getKind() == UnresolvedKind.LONG_HELD)
		{
			switch (c.getId())
			{
				case AnswerId.INVEST:
					return "An investment";
				case AnswerId.KEPT_POOL:
					return "Mine to keep";
				case AnswerId.OUTSIDE:
					return "Sold or used elsewhere";
				default:
			}
		}
		if (Det.REVERSE.equals(c.getId()))
		{
			return "Sold first, then bought back";
		}
		// the parts stand in what is known and in the change: the whole list of them doesn't fit beside the profit
		return Det.RECIPE.equals(c.getId()) && c.getLabel().contains(" + ") ? "Made from those parts" : c.getLabel();
	}

	/** What an answer's label and profit don't say already, or null. */
	private static String note(Suggestion s, Choice c)
	{
		if (c.isLeave())
		{
			return s.getUncovered() > 0 ? "not counted" : SAME;
		}
		boolean said = AnswerId.INVEST.equals(c.getId()) || AnswerId.KEPT_POOL.equals(c.getId()) || AnswerId.OUTSIDE.equals(c.getId())
			|| AnswerId.DELETE.equals(c.getId());
		return said ? c.getProfitDelta() != null && c.getProfitDelta() == 0 ? SAME : null : c.getEffect();
	}

	/** An answer that leaves profit as it is. */
	private static final String SAME = "same profit";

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
	public ChangePreview preview(AccountScope scope, String key, String choiceId, String input)
	{
		Suggestion s = checked(key);
		Choice c = s == null ? null : s.choice(choiceId);
		if (c == null)
		{
			return null;
		}
		List<ChangePreview.Line> lines = new ArrayList<>();
		if (c.isLeave())
		{
			lines.add(new ChangePreview.Line("Profit", null, "stays the same", 0));
			if (s.isLive() && notCounted(s) > 0)
			{
				lines.add(new ChangePreview.Line("Not counted", null, UiFormat.gp(notCounted(s)) + " stays out", 0));
			}
			return new ChangePreview(lines);
		}
		if (c.getInput() != Choice.Input.NONE && UiFormat.parseGp(input) == null)
		{
			return ChangePreview.NONE;
		}
		Preview p;
		try
		{
			p = service.preview(key, choiceId, input);
		}
		catch (RuntimeException e)
		{
			p = null;
		}
		if (p == null)
		{
			return null;
		}
		lines.add(new ChangePreview.Line(profitLabel(p), null, p.getProfitDelta() == 0 ? "stays the same" : UiFormat.signedGp(p.getProfitDelta()),
			Long.signum(p.getProfitDelta())));
		After after = after(scope, s, p);
		if (after.missing > 0)
		{
			lines.add(new ChangePreview.Line("Still without a buy", null, UiFormat.qty(after.missing) + " of " + UiFormat.qty(s.getQty()), -1));
		}
		if (after.others > 0)
		{
			lines.add(new ChangePreview.Line("Also answers", null, after.others + (after.others == 1 ? " other sale" : " other sales"), 1));
		}
		if (after.opened > 0)
		{
			lines.add(new ChangePreview.Line("Sales losing their buy", null, UiFormat.exact(after.opened), -1));
		}
		lines.addAll(stock(s, p));
		return new ChangePreview(lines);
	}

	/** "Profit on Mon 14 Dec" when the whole change lands on one day, as the Profit tab counts it; else "Profit". */
	private String profitLabel(Preview p)
	{
		Map<LocalDate, Long> days = new HashMap<>();
		p.getAdded().stream().filter(t -> t.getProfit() != null).forEach(t -> days.merge(day(t.getClosedAt()), t.getProfit(), Long::sum));
		p.getRemoved().stream().filter(t -> t.getProfit() != null).forEach(t -> days.merge(day(t.getClosedAt()), -t.getProfit(), Long::sum));
		days.values().removeIf(v -> v == 0);
		if (days.size() != 1)
		{
			return "Profit";
		}
		LocalDate day = days.keySet().iterator().next();
		return day.equals(day(opt.getClock().getAsLong())) ? "Profit today" : "Profit on " + UiFormat.day(day);
	}

	private LocalDate day(long ms)
	{
		return java.time.Instant.ofEpochMilli(ms).atZone(opt.getZone()).toLocalDate();
	}

	/** What the answer leaves in each kind of stock, for every item and account it touches. */
	private List<ChangePreview.Line> stock(Suggestion s, Preview p)
	{
		LedgerSnapshot snap = engine.snapshot();
		// each open lot's owner, and how many units of its kind they hold
		Map<String, String> owners = new HashMap<>();
		Map<String, Long> held = new HashMap<>();
		for (Map.Entry<String, Map<Integer, LedgerPosition>> a : snap.getPositions().entrySet())
		{
			for (int item : p.getItems())
			{
				LedgerPosition pos = a.getValue().get(item);
				for (com.flippingutilities.v2.ledger.Ledger.OpenUnits u : pos == null
					? Collections.<com.flippingutilities.v2.ledger.Ledger.OpenUnits>emptyList() : pos.getOpenLots())
				{
					String owner = a.getKey() + "|" + item;
					owners.put(u.ref, owner);
					held.merge(owner + "|" + (u.pool == null ? Pool.FLIP : u.pool).name(), u.qty(), Long::sum);
				}
			}
		}
		Map<String, Long> moved = new java.util.TreeMap<>();
		for (Preview.LotDelta d : p.getLots())
		{
			String owner = owners.getOrDefault(d.getRef(), s.getAccount() + "|" + s.getItemId());
			moved.merge(owner + "|" + (d.getPool() == null ? Pool.FLIP : d.getPool()).name(), d.getQtyAfter() - d.getQtyBefore(), Long::sum);
		}
		List<ChangePreview.Line> out = new ArrayList<>();
		moved.forEach((k, n) ->
		{
			if (n == 0)
			{
				return;
			}
			String[] of = k.split("\\|");
			int item = Integer.parseInt(of[1]);
			String pool = Pool.valueOf(of[2]).label();
			String label = item == s.getItemId() ? pool : opt.getItemNames().apply(item);
			long before = held.getOrDefault(k, 0L);
			out.add(new ChangePreview.Line((of[0].equals(s.getAccount()) ? "" : opt.getAccountNames().apply(of[0]) + "'s ") + label,
				UiFormat.qty(before), UiFormat.qty(before + n), 0));
		});
		return out;
	}

	/** What a previewed choice leaves to answer. */
	static final class After
	{
		/** Units of the answered sale that still have no buy. */
		long missing;
		/** Other open sales it pays in full. */
		int others;
		/** Sales it takes a buy from, that become open. */
		int opened;
	}

	/** The open count of the suggestion's list once a previewed choice is applied. */
	int unresolvedAfter(AccountScope scope, Suggestion s, Preview p)
	{
		After a = after(scope, s, p);
		// the rest of an order that is still selling is asked about when it ends
		boolean stays = a.missing > 0 && !service.isSelling(s);
		return service.suggestions(scope, s.isLive()).size() - (stays ? 0 : 1) - a.others + a.opened;
	}

	private After after(AccountScope scope, Suggestion s, Preview p)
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
		After out = new After();
		Set<String> open = new java.util.HashSet<>();
		for (Suggestion o : service.suggestions(scope, null))
		{
			open.addAll(o.getAnchors());
			if (o.getUncovered() <= 0 || o.isLive() != s.isLive())
			{
				continue;
			}
			long paired = 0;
			for (String a : o.getAnchors())
			{
				paired += net.getOrDefault(a, 0L);
			}
			if (o.getKey().equals(s.getKey()))
			{
				out.missing = Math.max(0, o.getUncovered() - paired);
			}
			else if (paired >= o.getUncovered())
			{
				out.others++;
			}
		}
		for (Map.Entry<String, Long> e : net.entrySet())
		{
			out.opened += e.getValue() < 0 && !open.contains(e.getKey()) ? 1 : 0;
		}
		return out;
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
		List<UnresolvedGroup> out = new ArrayList<>();
		long cost = 0;
		Long worth = null;
		int count = 0, checking = 0;
		for (Map.Entry<String, List<Suggestion>> e : groups.entrySet())
		{
			UnresolvedGroup g = group(e.getKey(), e.getValue()).build();
			out.add(g);
			count += g.getCount();
			checking += g.getChecking();
			cost += g.getAtCost();
			if (g.getWorthNow() != null)
			{
				worth = (worth == null ? 0 : worth) + g.getWorthNow();
			}
		}
		out.sort(Comparator.comparing((UnresolvedGroup g) -> g.getKind().ordinal()).thenComparing(UnresolvedGroup::getKey));
		return OlderSnapshot.builder().count(count).atCost(cost).worthNow(worth).groups(out).checking(checking)
			.progress(statusLine(service.getBulkProgress())).build();
	}

	public static String groupKey(Suggestion s, long now)
	{
		if (s.isLive())
		{
			return s.getKind().name() + "|" + NOW;
		}
		long age = now - s.getAtMs();
		int bucket = age < 90 * DAY ? 0 : age < 365 * DAY ? 1 : 2;
		return s.getKind().name() + "|" + bucket;
	}

	/** The group key's age for the list's own suggestions. */
	static final String NOW = "now";

	@Override
	public UnresolvedGroup group(AccountScope scope, String groupKey)
	{
		List<Suggestion> list = sorted(inGroup(scope, groupKey));
		if (list.isEmpty())
		{
			return null;
		}
		service.requestChecks(scope, list.get(0).isLive());
		// the ones we have a guess for first: they are a click each, and they are what "our guesses" are
		return group(groupKey, list).rows(list.stream().sorted(Comparator.comparing((Suggestion s) -> !s.hasGuess())).limit(GROUP_ROWS).map(s -> row(scope, s)).collect(Collectors.toList())).build();
	}

	@Override
	public ChangePreview previewGroup(AccountScope scope, String groupKey, String answerId)
	{
		List<Suggestion> list = inGroup(scope, groupKey);
		if (list.isEmpty())
		{
			return null;
		}
		List<ChangePreview.Line> lines = new ArrayList<>();
		String refused = lossRefused(list, answerId);
		if (refused != null)
		{
			return null;
		}
		boolean sure = SURE.equals(answerId);
		List<Suggestion> targets = sure ? sureOf(list) : list;
		Function<Suggestion, String> pick = sure ? Suggestion::getGuessChoice : pick(answerId);
		int asked = 0;
		long estimate = 0;
		for (Suggestion s : targets)
		{
			String choice = pick.apply(s);
			if (choice != null)
			{
				asked++;
				Long d = delta(s, choice);
				estimate += d == null ? 0 : d;
			}
		}
		if (AnswerId.LEAVE.equals(answerId))
		{
			lines.add(answers(asked, 0, list.size()));
			lines.add(profitLine(0, ""));
			return new ChangePreview(lines);
		}
		if (targets.size() > PREVIEW_MAX)
		{
			lines.add(answers(asked, 0, list.size()));
			lines.add(profitLine(estimate, "about "));
			return new ChangePreview(lines);
		}
		UnresolvedService.SureBatch b = sure ? service.sureBatch(targets) : null;
		if (b == null)
		{
			b = sure ? service.checkSure(targets) : service.checkBulk(targets, pick);
			b.release();
		}
		if (b.getAccepted().isEmpty())
		{
			return ChangePreview.NONE; // each of them changes another: they are answered one by one
		}
		lines.add(answers(b.getAccepted().size(), b.getInPart(), list.size()));
		lines.add(profitLine(b.getProfitDelta(), ""));
		int left = list.size() - b.getAccepted().size() + b.getInPart();
		if (left > 0)
		{
			lines.add(new ChangePreview.Line("Still to answer", null, UiFormat.exact(left), 0));
		}
		return new ChangePreview(lines);
	}

	private static Long delta(Suggestion s, String choice)
	{
		for (int i = 0; i < s.choiceCount(); i++)
		{
			if (s.choiceId(i).equals(choice))
			{
				return s.choiceDelta(i);
			}
		}
		return null;
	}

	/** @param part how many of the {@code n} it answers for a part of their units only: they count as still to answer */
	private static ChangePreview.Line answers(int n, int part, int of)
	{
		return new ChangePreview.Line("Answers", null, (n - part == of ? "all " + UiFormat.exact(of) : UiFormat.exact(n - part) + " of " + UiFormat.exact(of))
			+ (part == 0 ? "" : ", " + UiFormat.exact(part) + " in part"), 0);
	}

	private static ChangePreview.Line profitLine(long delta, String about)
	{
		return new ChangePreview.Line("Profit", null, delta == 0 ? "stays the same" : about + UiFormat.signedGp(delta), Long.signum(delta));
	}

	private UnresolvedGroup.UnresolvedGroupBuilder group(String key, List<Suggestion> list)
	{
		UnresolvedKind kind = list.get(0).getKind();
		String bucket = key.substring(key.indexOf('|') + 1);
		String age = NOW.equals(bucket) ? null : AGES[Integer.parseInt(bucket)];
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
		List<UnresolvedGroup.Answer> answers = new ArrayList<>();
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
					answers.add(new UnresolvedGroup.Answer(SURE, b.getAccepted().size() == list.size() ? "Yes to each guess"
						: "Yes to the " + b.getAccepted().size() + (b.getAccepted().size() == 1 ? " sure guess" : " sure guesses"),
						b.getProfitDelta(), false));
				}
			}
		}
		if (guesses > 0)
		{
			// the other guesses' effects are the detectors' estimates; the click checks them as a batch (review M21, N5)
			answers.add(new UnresolvedGroup.Answer(GUESS, guesses == list.size() ? "Yes to each guess" : guesses == 1 ? "Yes to our guess" : "Yes to our guesses", guessDelta, true));
		}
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
				// more than the accounts ever made: not a loss the user had, so not one to click (sold or used elsewhere)
				if (Det.lossOutOfScale(-d, allTimeOf(list)))
				{
					continue;
				}
			}
			answers.add(new UnresolvedGroup.Answer(e.getKey(), label, d, d != 0));
		}
		return UnresolvedGroup.builder().key(key).kind(kind).age(age).count(list.size()).atCost(cost).worthNow(worth).sure(sure).checking(checking)
			.answers(answers).examples(String.join(", ", names) + (list.size() > names.size() ? ", …" : ""));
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
	 * Guesses "Yes to each guess" applies: everything but recipe and decant guesses and broken-record deletions (review M21,
	 * M25, N5). Recipe and decant guesses go through "Yes to the sure guesses" only, with its stricter batch check; the
	 * unconfirmed ones use old stock or change other sales, so they are answered one by one.
	 */
	public static boolean bulkGuess(Suggestion s)
	{
		return !Det.BROKEN.equals(s.getDetector()) && !Det.bulkSure(s.getDetector());
	}

	/** The sure recipe and decant guesses of a backlog group ("Yes to the sure guesses"). */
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
				return kind == UnresolvedKind.LONG_HELD ? "Still flipping them all" : kind == UnresolvedKind.REVERSE ? "All regular flips"
					: kind == UnresolvedKind.MISTAKE ? "Every order is real" : "Not flips, or not sure";
			case AnswerId.INVEST:
				return "All investments";
			case AnswerId.KEPT_POOL:
				return "All mine to keep";
			case AnswerId.USED:
				return "All used up or lost";
			case AnswerId.OUTSIDE:
				return "All sold or used elsewhere";
			default:
				return null;
		}
	}

	public List<Suggestion> inGroup(AccountScope scope, String groupKey)
	{
		long now = opt.getClock().getAsLong();
		return service.suggestions(scope, groupKey.endsWith("|" + NOW)).stream().filter(s -> groupKey(s, now).equals(groupKey)).collect(Collectors.toList());
	}

	// ================================================================== resolved this month

	@Override
	public List<ResolvedRow> resolved(AccountScope scope)
	{
		List<ResolvedRow> out = new ArrayList<>();
		for (List<UnresolvedService.Resolved> l : together(service.recentAnswers(scope)))
		{
			List<ResolvedRow> rows = new ArrayList<>();
			for (UnresolvedService.Resolved r : l)
			{
				rows.add(new ResolvedRow(r.getKey(), r.getItemId(), r.getItemName(), r.getWhat(), r.getAt(),
					scope.isAll() ? opt.getAccountNames().apply(r.getAccount()) : null, Collections.emptyList(), r.isInEffect()));
			}
			ResolvedRow first = rows.get(0);
			out.add(rows.size() == 1 ? first : new ResolvedRow(BULK + first.getAtMs(), first.getItemId(),
				UiFormat.exact(rows.size()) + " answers at once", null, first.getAtMs(), null, rows, true));
		}
		return out;
	}

	/** Prefix of a bulk answer's key in the list of answers; its time follows. */
	private static final String BULK = "bulk:";

	/** The answers as they were given: a bulk answer's together, the others alone. */
	private static java.util.Collection<List<UnresolvedService.Resolved>> together(List<UnresolvedService.Resolved> in)
	{
		Map<String, List<UnresolvedService.Resolved>> out = new LinkedHashMap<>();
		for (UnresolvedService.Resolved r : in)
		{
			out.computeIfAbsent(r.isBulk() ? BULK + r.getAt() : r.getKey(), k -> new ArrayList<>()).add(r);
		}
		return out.values();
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
		return "guess: " + Character.toLowerCase(s.getGuessText().charAt(0)) + s.getGuessText().substring(1) + effect;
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
			List<Suggestion> waiting = service.waiting(scope);
			long notCounted = live.stream().mapToLong(UnresolvedSidebar::notCounted).sum()
				+ waiting.stream().mapToLong(UnresolvedSidebar::notCounted).sum();
			int newCount = service.newCount(scope);
			boolean show = !live.isEmpty() || !waiting.isEmpty() || !service.recentAnswers(scope).isEmpty() || !service.suggestions(scope, false).isEmpty();
			return p.toBuilder().showUnresolved(show || p.isShowUnresolved()).unresolvedCount(live.size()).unresolvedNotCounted(notCounted)
				.unresolvedWaiting(waiting.size())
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
				if (s.getItemId() == itemId && s.getUncovered() > 0)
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
					rows.add(s == null ? e : e.toBuilder().fix(new InlineFix(s.getKey(), s.hasGuess() ? s.getGuessText() : null,
						s.hasGuess() ? s.guessDelta() : null, s.hasGuess() ? "Yes" : null, s.hasGuess() ? "Something else…" : "Where did it come from?")).build());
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
		public List<SearchHit> traded(AccountScope scope)
		{
			return d.traded(scope);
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
				String profit = a.getProfitDelta() == 0 ? "" : UiFormat.DOT + "profit " + UiFormat.signedGp(a.getProfitDelta());
				String rule = always && c != null && c.getRule() != null ? UiFormat.DOT + "and from now on" : "";
				return ActionResult.done(service.describe(a) + ": " + s.getItemName() + profit + rule, () -> {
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
		public ActionResult answerGroup(AccountScope scope, String groupKey, String answerId)
		{
			List<Suggestion> group = inGroup(scope, groupKey);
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
			String label = things(group, group.size());
			if (service.runsInBackground(group.size()))
			{
				// the answer runs in the background; its undo works once it is done (review M24), and a failure shows on
				// the status line (the toast is already gone by then)
				String running = "Answering " + label;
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
			return bulk(group, pick, "Answered " + label);
		}

		/** "9 sales", "1 holding": as many of a group. */
		private String things(List<Suggestion> group, int n)
		{
			boolean held = group.get(0).getKind() == UnresolvedKind.LONG_HELD;
			return UiFormat.exact(n) + (held ? n == 1 ? " holding" : " holdings" : n == 1 ? " sale" : " sales");
		}

		private ActionResult bulk(List<Suggestion> group, Function<Suggestion, String> pick, String message)
		{
			try
			{
				UnresolvedService.Applied a = service.bulk(group, pick, message);
				int left = group.size() - a.getSuggestions() + a.getInPart();
				int whole = a.getSuggestions() - a.getInPart();
				String what = whole == 0 && a.getInPart() > 0 ? things(group, a.getInPart()) + " in part"
					: things(group, whole) + (a.getInPart() == 0 ? "" : ", " + UiFormat.exact(a.getInPart()) + " in part");
				return done(a, "Answered " + what, left == 0 ? "" : UiFormat.DOT + UiFormat.exact(left) + " left");
			}
			catch (UnresolvedService.AnswerException e)
			{
				return ActionResult.failed(e.getMessage());
			}
		}

		@Override
		public ActionResult undoResolved(AccountScope scope, String resolvedKey)
		{
			List<UnresolvedService.Resolved> undo = service.recentAnswers(scope).stream()
				.filter(r -> r.getKey().equals(resolvedKey) || r.isBulk() && resolvedKey.equals(BULK + r.getAt())).collect(Collectors.toList());
			if (undo.isEmpty())
			{
				return ActionResult.failed("That answer is gone");
			}
			try
			{
				service.undoResolved(undo);
			}
			catch (UnresolvedService.AnswerException e)
			{
				return ActionResult.failed(e.getMessage());
			}
			return ActionResult.done("Undone: " + (undo.size() == 1 ? undo.get(0).getItemName() + " is" : UiFormat.exact(undo.size()) + " answers are")
				+ " back to review", null);
		}
	}
}
