package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.Rule;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.unresolved.UnresolvedService.Options;
import com.flippingutilities.v2.unresolved.UnresolvedService.View;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * The published view of the review queue ({@link View}): open suggestions, minus dismissals, "leave unresolved" answers
 * and dismiss rules ({@link Filter}), most at stake first; and the "new since last opened" badge.
 * <p>
 * Threads: {@link #publish} runs on the {@code flipping-unresolved} detector thread (the caller's for an inline
 * service), {@link #hide} on the thread of an answer (the sidebar worker, the bulk thread); the two are synchronized.
 * Readers on any thread get the immutable {@link View} by a volatile read.
 */
final class SuggestionStore
{
	private final Options opt;
	private final Supplier<LedgerSnapshot> ledger;
	private volatile View view = View.EMPTY;
	/** Set once by the service, before any pass. */
	FollowedAnswers followed;
	/** Sales with an answer ({@link Det#saleOfKey}), as of the last publish. */
	private volatile Set<String> answered = Collections.emptySet();
	/** The snapshot of the last publish (a background check republishes with it). */
	volatile LedgerSnapshot lastSnap;
	private final List<Runnable> viewListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
	private final AtomicLong lastSeenLocal = new AtomicLong();
	/** What wasn't asked about yet (it waited for its order to end, or for its buy) when the player last looked, or since. */
	private final Set<String> notShown = java.util.concurrent.ConcurrentHashMap.newKeySet();
	/** What the player has seen since this client started: hidden for a moment (another buy is on its way) it isn't new again. */
	private final Set<String> seen = java.util.concurrent.ConcurrentHashMap.newKeySet();

	SuggestionStore(Options opt, Supplier<LedgerSnapshot> ledger)
	{
		this.opt = opt;
		this.ledger = ledger;
	}

	View view()
	{
		return view;
	}

	/** Called (on the detector thread) whenever the view changes. */
	void addViewListener(Runnable r)
	{
		viewListeners.add(r);
	}

	// ================================================================== the view

	/**
	 * Publishes a new view: {@code rows} (built under this lock: phase 1 with its checks, then phase 2) and the engine's
	 * rematch suggestions, minus what the snapshot's answers hide. {@code complete}: the first full pass has finished;
	 * {@code fullMs}, {@code fullItems}: how the last one went.
	 */
	synchronized void publish(LedgerSnapshot snap, Supplier<List<Suggestion>> rows, boolean complete, long fullMs, int fullItems)
	{
		lastSnap = snap;
		Filter f = new Filter(snap.getAnswers());
		answered = f.explained;
		followed.note(snap.getAnswers());
		List<Suggestion> all = rows.get();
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
		view = new View(view.getGeneration() + 1, Collections.unmodifiableList(open), Collections.unmodifiableMap(sortedKeys), complete,
			fullMs, fullItems);
		changed();
	}

	/** Other questions are shown than before. */
	synchronized void changed()
	{
		noteNotShown();
		for (Runnable r : viewListeners)
		{
			r.run();
		}
	}

	/** Drops answered suggestions from the view right away (the next pass confirms it from the ledger). */
	synchronized void hide(java.util.Collection<String> keys)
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
		Choice c = Choice.builder().id(Det.REMATCH).label("Recalculate").effect("late trades in time order")
			.account(r.getAccount()).records(Collections.singletonList(r.getGuess().toBuilder().id(Guesses.PLACEHOLDER).build()))
			.items(new int[]{r.getItemId()}).build();
		return Suggestion.builder().record(r).kind(Det.kind(Det.REMATCH)).itemName(name).qty(0).atMs(r.getCreatedAt())
			.stake(0).saleLine("late trades").guessText("Recalculate with the late trades")
			.whatWeSaw("Some trades arrived more than a day late, after later sales were already counted.")
			.group("Late trades").guessChoice(Det.REMATCH).choice(c).build();
	}

	/** Dismissals, "leave unresolved" answers and dismiss rules (records.md §10.3). */
	private static final class Filter
	{
		final Set<String> hidden = new HashSet<>();
		/** Sales left as they are ({@link Det#saleOfKey}): no detector asks about them again. */
		final Set<String> sales = new HashSet<>();
		/** Sales the player said where they came from: whether they were sold first and bought back isn't asked after that. */
		final Set<String> explained = new HashSet<>();
		final List<DecisionRecord> rules = new ArrayList<>();

		Filter(List<DecisionRecord> answers)
		{
			for (DecisionRecord d : answers)
			{
				String of = d.getType() == DecisionType.ANSWER && d.getKey() != null ? Det.saleOfKey(d.getKey()) : null;
				if (of != null)
				{
					// not by account: the answer "bought on Alt" is a record of Alt's
					explained.add(of);
				}
				if (d.getType() == DecisionType.DISMISS && d.getKey() != null)
				{
					hidden.add(d.getKey());
					String sale = Det.saleOfKey(d.getKey());
					if (sale != null)
					{
						sales.add(d.getAccount() + "|" + sale);
					}
				}
				else if (d.getType() == DecisionType.ANSWER && d.getKey() != null && d.getOp() == DecisionOp.NONE && of == null)
				{
					// (a cost entered for a sale is for the units sold so far: those that sell after it get their own, FollowedAnswers)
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
			String sale = sales.isEmpty() ? null : Det.saleOfKey(s.getKey());
			if (sale != null && sales.contains(s.getAccount() + "|" + sale))
			{
				return true;
			}
			if (!explained.isEmpty() && Det.REVERSE.equals(s.getDetector())
				&& s.getAnchors().stream().anyMatch(a -> explained.contains(s.getItemId() + ":" + a)))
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

	/**
	 * Open suggestions in scope; {@code live}: 2.0-era only (inbox), {@code false}: pre-2.0 only (backlog). A sale whose buy can
	 * still come isn't among them, nor one that waits for its order to end ({@link #waiting}): every list and count reads this.
	 */
	public List<Suggestion> suggestions(AccountScope scope, Boolean live)
	{
		Set<String> selling = ledger.get().getSelling();
		List<Suggestion> out = new ArrayList<>();
		for (Suggestion s : view.getSuggestions())
		{
			if (scope.covers(s.getAccount()) && (live == null || s.isLive() == live) && !waits(s, selling)
				&& !(s.isLive() && s.getUncovered() > 0 && opt.getBuyMayCome().test(s.getAccount(), s.getItemId(), s.getAtMs())))
			{
				out.add(s);
			}
		}
		return out;
	}

	/**
	 * Sales that were answered while their order was in a slot and have units without a buy again. They are asked about once,
	 * when the order ends, for all of the rest, and not at every part; one that gets the first answer ({@link FollowedAnswers}) isn't
	 * asked about at all. Until then no profit has these units: whatever says how
	 * much isn't counted has to include them.
	 */
	public List<Suggestion> waiting(AccountScope scope)
	{
		Set<String> selling = ledger.get().getSelling();
		List<Suggestion> out = new ArrayList<>();
		for (Suggestion s : view.getSuggestions())
		{
			if (scope.covers(s.getAccount()) && waits(s, selling))
			{
				out.add(s);
			}
		}
		return out;
	}

	private boolean waits(Suggestion s, Set<String> selling)
	{
		return s.getUncovered() > 0 && (isSelling(s, selling) && answered.contains(Det.saleOfKey(s.getKey())) || followed.expects(s));
	}

	/** Whether the order of the sale a question is about is still in a slot. */
	boolean isSelling(Suggestion s)
	{
		return isSelling(s, ledger.get().getSelling());
	}

	private static boolean isSelling(Suggestion s, Set<String> selling)
	{
		String sale = selling.isEmpty() ? null : Det.saleOfKey(s.getKey());
		return sale != null && selling.contains(sale.substring(sale.indexOf(':') + 1));
	}

	/** Live suggestions newer than the last time the Unresolved view was opened, or that it couldn't show then. */
	public int newCount(AccountScope scope)
	{
		long seen = lastSeen();
		int n = 0;
		for (Suggestion s : suggestions(scope, true))
		{
			if (s.getAtMs() > seen || notShown.contains(about(s)))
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
		suggestions(AccountScope.ALL, true).forEach(s -> seen.add(about(s)));
		notShown.clear();
		noteNotShown();
	}

	private void noteNotShown()
	{
		Set<String> selling = ledger.get().getSelling();
		Set<String> shown = new HashSet<>();
		suggestions(AccountScope.ALL, true).forEach(s -> shown.add(s.getKey()));
		for (Suggestion s : view.getSuggestions())
		{
			// (one that waits for its order to end is about units sold since it was answered)
			if (s.isLive() && !shown.contains(s.getKey()) && (waits(s, selling) || !seen.contains(about(s))))
			{
				notShown.add(about(s));
			}
		}
	}

	/** The sale a question is about: the detector that asks can change while more of it sells. */
	private static String about(Suggestion s)
	{
		String sale = Det.saleOfKey(s.getKey());
		return s.getAccount() + "|" + (sale == null ? s.getKey() : sale);
	}

	private long lastSeen()
	{
		return opt.getLastSeen() != null ? Math.max(opt.getLastSeen().getAsLong(), lastSeenLocal.get()) : lastSeenLocal.get();
	}
}
