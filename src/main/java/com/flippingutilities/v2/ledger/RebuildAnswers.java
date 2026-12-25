package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.ledger.ComponentBuilder.Comp;
import com.flippingutilities.v2.ledger.ComponentBuilder.State;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import java.io.IOException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import lombok.extern.slf4j.Slf4j;

/**
 * Choices made during a rebuild ({@link LedgerEngine#answerOnRebuild}, the W4 upgrade answer): each component a rebuild
 * derives is offered to the {@link LedgerEngine.RebuildAnswer}, its choices are applied on the component at the time
 * it was derived, and kept pending until {@link #finish} journals them all or takes them back.
 */
// logs under the engine's name, as before the split
@Slf4j(topic = "com.flippingutilities.v2.ledger.LedgerEngine")
final class RebuildAnswers
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final EngineState state;
	private final ComponentBuilder builder;
	private final SnapshotPublisher publisher;
	private final Journal journal;

	LedgerEngine.RebuildAnswer rebuildAnswer;
	final List<PendingAnswer> pendingAnswers = new ArrayList<>();
	/** Time spent on the rebuild answer (choosing, applying, journaling or taking back). */
	long rebuildAnswerNanos;

	RebuildAnswers(EngineState state, ComponentBuilder builder, SnapshotPublisher publisher, Journal journal)
	{
		this.state = state;
		this.builder = builder;
		this.publisher = publisher;
		this.journal = journal;
	}

	/** {@link LedgerEngine#answerOnRebuild}, once a settle has finished. */
	void start(LedgerEngine.RebuildAnswer a)
	{
		rebuildAnswer = a;
		pendingAnswers.clear();
		rebuildAnswerNanos = 0;
	}

	/** {@link LedgerEngine#finishRebuildAnswer}, once a settle has finished. */
	List<LedgerRecord> finish(boolean keep) throws IOException
	{
		long t0 = System.nanoTime();
		rebuildAnswer = null;
		List<LedgerRecord> done = new ArrayList<>();
		try
		{
			// one append per account (one write and sync), the components' lines in the order they were derived
			Map<String, List<StoredRecord>> lines = new LinkedHashMap<>();
			for (PendingAnswer p : pendingAnswers)
			{
				if (keep)
				{
					lines.computeIfAbsent(p.account, k -> new ArrayList<>()).addAll(p.lines);
				}
			}
			for (Map.Entry<String, List<StoredRecord>> e : lines.entrySet())
			{
				// split where the arrival month changes (an upgrade across a month's end): a batch goes to one month
				List<StoredRecord> all = e.getValue();
				int from = 0;
				for (int i = 1; i <= all.size(); i++)
				{
					if (i == all.size() || !LedgerEngine.monthOf(all.get(i).getArrivedAt()).equals(LedgerEngine.monthOf(all.get(from).getArrivedAt())))
					{
						journal.journal(e.getKey(), all.subList(from, i));
						from = i;
					}
				}
			}
			for (PendingAnswer p : pendingAnswers)
			{
				if (keep)
				{
					builder.restoreChoices(p.records, p.at);
					done.addAll(p.records);
				}
				else if (p.items != null)
				{
					Comp c = builder.buildComponent(p.accounts, p.items);
					builder.repair(c);
					builder.reseed(c);
					for (Map.Entry<String, Long> e : p.merchDelta.entrySet())
					{
						state.hot.seedMerchProgress(e.getKey(), state.hot.merchProgress().getOrDefault(e.getKey(), 0L) - e.getValue());
					}
				}
			}
		}
		finally
		{
			pendingAnswers.clear();
			rebuildAnswerNanos += System.nanoTime() - t0;
		}
		publisher.publish();
		return done;
	}

	/** Time spent on the rebuild answer since {@link #start}, in ms. */
	long millis()
	{
		return rebuildAnswerNanos / 1_000_000;
	}

	/** One component's answer, waiting for {@link LedgerEngine#finishRebuildAnswer}: its lines, and how to take it back. */
	private static final class PendingAnswer
	{
		final String account;
		final long at;
		final List<StoredRecord> lines;
		final List<LedgerRecord> records;
		/** The component, when the answer changed its ledger (null for dismissals only). */
		final Set<String> accounts;
		final Set<Integer> items;
		/** Merchant progress the answer moved (taken back with it). */
		final Map<String, Long> merchDelta;

		PendingAnswer(String account, long at, List<StoredRecord> lines, List<LedgerRecord> records, Set<String> accounts,
			Set<Integer> items, Map<String, Long> merchDelta)
		{
			this.account = account;
			this.at = at;
			this.lines = lines;
			this.records = records;
			this.accounts = accounts;
			this.items = items;
			this.merchDelta = merchDelta;
		}
	}

	/** A rebuilt component into the hot state, with the rebuild's answer when there is one. */
	void takeInRebuilt(Comp c) throws IOException
	{
		if (rebuildAnswer == null || state.readOnly)
		{
			builder.reseed(c);
			return;
		}
		long t0 = System.nanoTime();
		try
		{
			answerRebuilt(c);
		}
		finally
		{
			rebuildAnswerNanos += System.nanoTime() - t0;
		}
	}

	/** The answer on one rebuilt component: applied like a commit of its choices on it ({@link PreparedGroups#commitPrepared}). */
	private void answerRebuilt(Comp c) throws IOException
	{
		State before = null;
		List<PendingAnswer> mine = new ArrayList<>();
		// this component's lines, read only when an answer doesn't simply come next, and what was answered so far
		List<ComponentBuilder.JournalLine> lines = null;
		List<ComponentBuilder.JournalLine> answered = new ArrayList<>();
		for (String a : new TreeSet<>(c.accounts))
		{
			List<LedgerPosition> positions = positionsOf(c.l, a);
			List<LedgerRecord> rs = positions.isEmpty() ? Collections.emptyList() : rebuildAnswer.answer(a, positions);
			if (rs == null || rs.isEmpty())
			{
				continue;
			}
			rs = new EditTimes(state).after(rs);
			long at = state.now();
			Set<Integer> tagged = new TreeSet<>();
			for (LedgerRecord r : rs)
			{
				for (int i : ItemTags.itemsOf(r, c.l, null))
				{
					tagged.add(i);
				}
				// the items answered, as a bulk answer's group names them (its hint)
				if (r instanceof DecisionRecord && c.items.contains(((DecisionRecord) r).getItemId()))
				{
					tagged.add(((DecisionRecord) r).getItemId());
				}
			}
			int[] tag = tagged.stream().mapToInt(Integer::intValue).toArray();
			if (new LedgerEngine.Group(a, rs).neutral())
			{
				// dismissals: journaled as a commit writes them ({@link PreparedGroups#commitNeutral}), nothing to apply
				List<StoredRecord> notes = new ArrayList<>();
				for (LedgerRecord r : rs)
				{
					int[] its = ItemTags.itemsOf(r, c.l, null);
					notes.add(StoredRecord.of(at, its.length > 0 ? its : tag, r));
				}
				mine.add(new PendingAnswer(a, at, notes, rs, null, null, null));
				continue;
			}
			State b = State.of(c.l);
			if (before == null)
			{
				before = b;
			}
			if (lines == null && !ComponentBuilder.next(c, Collections.emptyList(), rs, at))
			{
				lines = builder.gather(c.accounts, c.items, null).lines;
			}
			List<ComponentBuilder.JournalLine> all = new ArrayList<>(lines == null ? Collections.emptyList() : lines);
			all.addAll(answered);
			ComponentBuilder.Applied did;
			try
			{
				did = ComponentBuilder.apply(c, all, a, rs, at, state.opt);
			}
			catch (RuntimeException e)
			{
				// refused: the component stays unanswered (its rows wait in Unresolved), derived again without the choices
				log.warn("rebuild answer not written for items {}: {}", c.items, e.getMessage());
				Comp again = builder.buildComponent(c.accounts, c.items);
				builder.repair(again);
				builder.reseed(again);
				for (PendingAnswer p : mine)
				{
					if (p.items == null)
					{
						pendingAnswers.add(p);
					}
				}
				return;
			}
			c = did.c;
			answered.addAll(ComponentBuilder.linesOf(a, answered.size(), rs, at));
			mine.add(new PendingAnswer(a, at, ComponentBuilder.runLines(c, b, did.out, did.voided, rs, tag, at), rs, c.accounts, c.items,
				Collections.emptyMap()));
		}
		if (before == null)
		{
			builder.reseed(c);
			pendingAnswers.addAll(mine);
			return;
		}
		State after = State.of(c.l);
		Map<String, Long> merch = new HashMap<>();
		for (Map.Entry<String, Long> e : after.merch.entrySet())
		{
			long delta = e.getValue() - before.merch.getOrDefault(e.getKey(), 0L);
			if (delta != 0)
			{
				merch.put(e.getKey(), delta);
			}
		}
		builder.adopt(c, before, after);
		boolean first = true;
		for (PendingAnswer p : mine)
		{
			if (p.items != null && first)
			{
				// the component is taken back once: its first answer carries the merchant progress it moved
				p = new PendingAnswer(p.account, p.at, p.lines, p.records, p.accounts, p.items, merch);
				first = false;
			}
			else if (p.items != null)
			{
				p = new PendingAnswer(p.account, p.at, p.lines, p.records, null, null, null);
			}
			pendingAnswers.add(p);
		}
	}

	/** An account's positions in a component ledger as a snapshot lists them: open lots in snapshot order, last fact. */
	private static List<LedgerPosition> positionsOf(Ledger l, String account)
	{
		Map<Integer, List<Ledger.OpenUnits>> byItem = new TreeMap<>();
		for (Ledger.OpenUnits u : l.openLots())
		{
			if (account.equals(u.account))
			{
				byItem.computeIfAbsent(u.itemId, k -> new ArrayList<>()).add(u);
			}
		}
		List<LedgerPosition> out = new ArrayList<>();
		for (Map.Entry<Integer, List<Ledger.OpenUnits>> e : byItem.entrySet())
		{
			List<Ledger.OpenUnits> lots = e.getValue();
			lots.sort(SnapshotPublisher.LOT_ORDER);
			out.add(LedgerPosition.builder().accountId(account).itemId(e.getKey())
				.openLots(Collections.unmodifiableList(lots)).lastFactAt(SnapshotPublisher.lastFactAt(l, account, e.getKey(), lots)).build());
		}
		return out;
	}

}
