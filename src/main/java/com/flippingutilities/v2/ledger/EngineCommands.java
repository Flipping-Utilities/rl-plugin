package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.ledger.ComponentBuilder.Comp;
import com.flippingutilities.v2.ledger.ComponentBuilder.State;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.UnknownRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.io.IOException;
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
 * Commands on the ledger thread: appends (facts on the hot ledger when they need no recalculation, else the component
 * path) and choices run on component ledgers, previewed or committed ({@link #doCommands}).
 */
// logs under the engine's name, as before the split
@Slf4j(topic = "com.flippingutilities.v2.ledger.LedgerEngine")
final class EngineCommands
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final EngineState state;
	private final ComponentGraph graph;
	private final ComponentBuilder builder;
	private final Journal journal;
	private final SnapshotPublisher publisher;
	private final Rebuilds rebuilds;
	private final RemoteSettler settler;

	EngineCommands(EngineState state, ComponentGraph graph, ComponentBuilder builder, Journal journal,
		SnapshotPublisher publisher, Rebuilds rebuilds, RemoteSettler settler)
	{
		this.state = state;
		this.graph = graph;
		this.builder = builder;
		this.journal = journal;
		this.publisher = publisher;
		this.rebuilds = rebuilds;
		this.settler = settler;
	}

	List<StoredRecord> doAppend(String account, List<? extends LedgerRecord> records, List<Long> arrivals)
		throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		settler.settled(account);
		if (records.stream().anyMatch(r -> r instanceof DecisionRecord || r instanceof PolicyRecord))
		{
			state.requireHere(account);
		}
		if (!state.accounts.contains(account))
		{
			state.accounts.add(account);
			Set<String> linked = graph.cluster(Collections.singleton(account));
			if (linked.size() > 1)
			{
				// its first line here, and others name it already: what they moved to it was left out when they were opened
				rebuilds.rebuildCluster(linked);
			}
		}
		List<StoredRecord> journaled = new ArrayList<>();
		List<StoredRecord> pending = new ArrayList<>();
		Map<String, List<TransactionRecord>> waiting = new HashMap<>();
		for (int i = 0; i < records.size(); i++)
		{
			LedgerRecord r = records.get(i);
			long at = arrivals == null ? state.now() : arrivals.get(i);
			if (ItemTags.isLegacy(r) && ItemTags.legless((TransactionRecord) r))
			{
				// a numbers-only v1 result: reports only, no lot is touched
				pending.add(StoredRecord.of(at, new int[0], r));
				state.index.add((TransactionRecord) r, 0, +1);
				continue;
			}
			if ((r instanceof TransactionRecord && !ItemTags.isLegacy(r)) || r instanceof VoidRecord)
			{
				throw new IllegalArgumentException("transactions and voids are the engine's output (except legacy results)");
			}
			if (r instanceof UnknownRecord || r instanceof HeaderRecord)
			{
				continue;
			}
			if (r instanceof SuggestionRecord)
			{
				pending.add(StoredRecord.of(at, new int[]{((SuggestionRecord) r).getItemId()}, r));
				continue;
			}
			if (r instanceof GroupRecord)
			{
				journaled.addAll(journal.flushPending(account, pending));
				waiting.clear();
				journaled.addAll(state.store.appendProfile(Collections.singletonList(StoredRecord.of(at, new int[0], r))));
				Set<String> affected = graph.cluster(Collections.singleton(account));
				affected.addAll(((GroupRecord) r).getMembers());
				Set<String> before = graph.cluster(affected);
				graph.noteGroup((GroupRecord) r);
				state.hot.restoreChoice(r);
				before.addAll(graph.cluster(affected));
				rebuilds.rebuildCluster(before);
				continue;
			}
			if (r instanceof AccountRecord)
			{
				AccountRecord old = state.hot.accounts().get(((AccountRecord) r).getId());
				Long before = old == null ? null : old.getFrozenBefore();
				state.hot.restoreChoice(r);
				pending.add(StoredRecord.of(at, new int[0], r));
				AccountRecord now = state.hot.accounts().get(((AccountRecord) r).getId());
				if (!java.util.Objects.equals(before, now == null ? null : now.getFrozenBefore()))
				{
					// a new freeze cutover changes which outflows the engine matches: recalculate the accounts
					journaled.addAll(journal.flushPending(account, pending));
					waiting.clear();
					rebuilds.rebuildCluster(graph.cluster(Collections.singleton(account)));
				}
				continue;
			}
			boolean recalc = r instanceof DecisionRecord || r instanceof PolicyRecord || state.hot.needsRecalculation(account, r)
				|| soldBeforeTheHotWindow(r);
			if (!recalc)
			{
				try
				{
					List<LedgerRecord> out = state.hot.apply(account, r, at);
					state.stats.hotCommands++;
					IndexMath.addLastCommand(state.index, state.hot);
					countParts(state.hot.lastAdded(), waiting);
					countParts(state.hot.lastLegacy(), waiting);
					int[] tags = ItemTags.itemsOf(r, state.hot, null);
					pending.add(StoredRecord.of(at, tags, r));
					graph.noteTie(r, tags);
					publisher.touched(tags);
					Map<String, int[]> voided = ItemTags.voidedItems(state.hot);
					for (LedgerRecord o : out)
					{
						int[] oi = ItemTags.itemsOf(o, state.hot, voided);
						publisher.touched(oi);
						pending.add(StoredRecord.of(at, oi, o));
					}
					continue;
				}
				catch (IllegalStateException e)
				{
					if (e.getMessage() == null || !e.getMessage().startsWith(LedgerEngine.STUB_RECALC))
					{
						throw e;
					}
					// the hot path needed a recalculation after all: the component path re-seeds the touched books
				}
			}
			journaled.addAll(journal.flushPending(account, pending));
			waiting.clear();
			doCommand(account, r, at, true, null);
			journaled.addAll(journal.lastJournaled);
		}
		journaled.addAll(journal.flushPending(account, pending));
		publisher.publish();
		return journaled;
	}

	/**
	 * Counts the new results of sales that have others as parts of the same sale.
	 *
	 * @param waiting results by sale that no line is written for yet
	 */
	private void countParts(List<Tx> made, Map<String, List<TransactionRecord>> waiting)
	{
		for (Tx t : made)
		{
			String sale = IndexMath.saleOf(t);
			if (sale == null)
			{
				continue;
			}
			// (what was sold first and bought back later can have the start of a sale)
			if (IndexMath.furtherPart(t) || t.kind == TxKind.REVERSE)
			{
				List<TransactionRecord> known = partsOf(sale, IndexMath.itemOf(t));
				known.addAll(waiting.getOrDefault(sale, Collections.emptyList()));
				state.index.addPart(sale, t, known);
			}
			waiting.computeIfAbsent(sale, k -> new ArrayList<>(1)).add(t.toRecord());
		}
	}

	/** The results with a known profit of a sale that are in memory. */
	private List<TransactionRecord> partsOf(String sale, int item)
	{
		List<TransactionRecord> out = new ArrayList<>();
		for (String id : state.hotByItem.getOrDefault(item, Collections.emptySet()))
		{
			TransactionRecord x = state.hotTx.get(id);
			if (x != null && x.getProfit() != null && PeriodTotals.isSale(x.getType()) && sale.equals(PeriodTotals.saleOf(x)))
			{
				out.add(x);
			}
		}
		return out;
	}

	/**
	 * Whether a fill goes on with a sale whose results so far aren't in memory: an order placed months ago. The months count a sale
	 * once, so its item is read.
	 */
	private boolean soldBeforeTheHotWindow(LedgerRecord r)
	{
		if (!(r instanceof FillRecord) || ((FillRecord) r).isBuy() || ((FillRecord) r).getSeq() == 0)
		{
			return false;
		}
		TradeRecord t = state.hot.trades().get(((FillRecord) r).getTradeId());
		return t != null && t.getCreatedAt() < state.hotStart && partsOf(t.getId(), t.getItemId()).isEmpty();
	}

	/**
	 * Runs one command on component ledgers. Facts and item-scoped choices run on one component; choices that concern
	 * no item (account-wide policies and rules) run on every component of the cluster.
	 */
	Preview doCommand(String account, LedgerRecord r, long at, boolean commit, int[] hint) throws IOException
	{
		settler.settled(account);
		return doCommands(account, Collections.singletonList(r), at, commit, hint);
	}

	/**
	 * Several choices of one account applied together, in order, on each component ledger they concern: one load and
	 * replay per component, so a preview of the batch is exactly what applying it does (review M17). All or nothing
	 * (see {@link #doCommands}).
	 */
	Preview doBatch(String account, List<? extends LedgerRecord> rs, long at, boolean commit, int[] hint)
		throws IOException
	{
		settler.settled(account);
		return doCommands(account, rs, at, commit, hint);
	}

	/**
	 * Moves, write-offs and transfers are replayed by the time they were made ({@link DecisionIndex#decisionKey}), on every PC. A
	 * new one on units an earlier one has comes after that one, also within the same millisecond and when the PC's clock was set
	 * back meanwhile: its time is moved behind it. A changed one (undone, redone) keeps its time. Only the user's own edits, which
	 * mean "from now on": an answer about a sale is dated before that sale on purpose.
	 */
	private List<LedgerRecord> afterWhatTheySaw(List<? extends LedgerRecord> rs)
	{
		List<LedgerRecord> out = new ArrayList<>(rs.size());
		for (LedgerRecord r : rs)
		{
			if (!(r instanceof DecisionRecord) || ((DecisionRecord) r).getType() != DecisionType.EDIT || !onUnits((DecisionRecord) r))
			{
				out.add(r);
				continue;
			}
			DecisionRecord d = (DecisionRecord) r;
			Map<String, DecisionRecord> known = new LinkedHashMap<>();
			for (int item : ItemTags.itemsOf(d, state.hot, null))
			{
				for (EngineState.Held h : state.choicesByItem.getOrDefault(item, Collections.emptyList()))
				{
					noteOnSameUnits(known, h.line.getRecord(), d);
				}
			}
			out.forEach(x -> noteOnSameUnits(known, x, d));
			DecisionRecord same = known.remove(d.getId());
			long at = same != null ? same.getMadeAt() : known.values().stream().filter(DecisionRecord::isActive)
				.mapToLong(DecisionRecord::getMadeAt).filter(t -> t >= d.getMadeAt()).max().orElse(d.getMadeAt() - 1) + 1;
			out.add(at == d.getMadeAt() ? d : d.toBuilder().madeAt(at).build());
		}
		return out;
	}

	private static boolean onUnits(DecisionRecord d)
	{
		return DecisionIndex.isEventOp(d.getOp()) && d.getRef() != null && d.getFrom() != null && d.getTo() != null;
	}

	/** The latest version of each choice on units of {@code d}. */
	private static void noteOnSameUnits(Map<String, DecisionRecord> known, LedgerRecord r, DecisionRecord d)
	{
		if (r instanceof DecisionRecord && onUnits((DecisionRecord) r) && ((DecisionRecord) r).getRef().equals(d.getRef())
			&& ((DecisionRecord) r).getFrom() < d.getTo() && d.getFrom() < ((DecisionRecord) r).getTo())
		{
			known.put(((DecisionRecord) r).getId(), (DecisionRecord) r);
		}
	}

	/**
	 * Runs choices (or one fact) on component ledgers.
	 * <ul>
	 *   <li>Facts and item-scoped choices: one component ledger holding all their items; the choices and what they derive
	 *   are journaled in one batch after every choice applied.</li>
	 *   <li>Choices that concern no item (account-wide policies and rules): every component of the cluster, each choice
	 *   applied to every component (an item-scoped choice of the same batch to its own component only). What each
	 *   component derives is journaled as it goes and the choices themselves last, once every component applied; if one
	 *   fails, the components already done are rebuilt without the choices (their journal gets the repair) and nothing
	 *   of the batch stays in force (review B3).</li>
	 * </ul>
	 */
	private Preview doCommands(String account, List<? extends LedgerRecord> rs, long at, boolean commit, int[] hint)
		throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		state.requireHere(account);
		rs = afterWhatTheySaw(rs);
		Set<String> accts = graph.cluster(Collections.singleton(account));
		Set<Integer> items = new TreeSet<>();
		List<int[]> recItems = new ArrayList<>(rs.size());
		boolean anyWide = false;
		for (LedgerRecord x : rs)
		{
			if (x instanceof DecisionRecord && ((DecisionRecord) x).getToAccount() != null)
			{
				accts.add(((DecisionRecord) x).getToAccount());
				accts = graph.cluster(accts);
			}
			int[] its = ItemTags.itemsOf(x, state.hot, null);
			recItems.add(its);
			anyWide |= its.length == 0;
			for (int i : its)
			{
				items.add(i);
			}
		}
		boolean hinted = hint != null && hint.length > 0;
		if (hinted)
		{
			for (int i : hint)
			{
				items.add(i);
			}
		}
		// wide: no item known up front (or account-wide choices mixed with item choices, without a hint)
		boolean wide = items.isEmpty() || (anyWide && !hinted && rs.size() > 1);
		List<Set<Integer>> comps;
		if (wide)
		{
			// every component may change: the next snapshot rebuilds every open lot (an item command re-seeds only its own)
			publisher.invalidatePositions();
			state.stats.wideCommands++;
			Set<Integer> all = graph.scanItems(accts);
			all.addAll(items);
			comps = graph.components(accts, all);
			// an item-scoped choice of the batch may tie components together
			for (int[] its : recItems)
			{
				if (its.length > 1)
				{
					comps = mergeTouching(comps, its);
				}
			}
		}
		else
		{
			// one ledger: the choice itself may tie items that were separate so far
			Set<Integer> u = new TreeSet<>();
			for (Set<Integer> c : graph.components(accts, items))
			{
				u.addAll(c);
			}
			comps = Collections.singletonList(u);
		}
		int[] tag = wide ? new int[0] : items.stream().mapToInt(Integer::intValue).toArray();
		List<StoredRecord> journaled = new ArrayList<>();
		List<LedgerRecord> records = new ArrayList<>();
		List<TransactionRecord> added = new ArrayList<>();
		List<TransactionRecord> removed = new ArrayList<>();
		Map<String, Preview.LotDelta> lots = new TreeMap<>();
		long profit = 0, uq = 0, uv = 0, load = 0, replay = 0, apply = 0;
		Set<Integer> allItems = new TreeSet<>();
		// wide commit: the choice lines (tags known once a component resolved them), journaled after every component
		StoredRecord[] choiceLines = new StoredRecord[rs.size()];
		List<Set<Integer>> done = new ArrayList<>();
		Map<String, Long> merchStart = commit && wide ? new HashMap<>(state.hot.merchProgress()) : null;
		boolean[] listed = new boolean[rs.size()];
		try
		{
			for (Set<Integer> comp : comps)
			{
				allItems.addAll(comp);
				Comp c = builder.buildComponent(accts, comp);
				load += c.loadMicros;
				replay += c.replayMicros;
				if (commit)
				{
					builder.repair(c);
				}
				long t0 = System.nanoTime();
				State before = State.of(c.l);
				List<LedgerRecord> mine = new ArrayList<>(rs.size());
				for (int k = 0; k < rs.size(); k++)
				{
					if (wide && recItems.get(k).length > 0 && !intersects(comp, recItems.get(k)))
					{
						continue; // an item choice of a wide batch: its own component only
					}
					mine.add(rs.get(k));
				}
				// the batch's choices in order, as one command: decisions that can share a recalculation share it
				List<LedgerRecord> out = c.l.applyAll(account, mine, at, null);
				// items of every transaction the batch voided, including one an earlier record of the same batch created: a
				// void journaled without its items is invisible to per-item loads
				Map<String, int[]> voided = ItemTags.voidedItems(c.l);
				for (int k = 0; k < rs.size(); k++)
				{
					LedgerRecord x = rs.get(k);
					if (listed[k] || (wide && recItems.get(k).length > 0 && !intersects(comp, recItems.get(k))))
					{
						continue;
					}
					records.add(x);
					listed[k] = true;
					if (commit && wide)
					{
						choiceLines[k] = StoredRecord.of(at, recItems.get(k).length == 0 ? new int[0] : ItemTags.itemsOf(x, c.l, null), x);
					}
				}
				State after = State.of(c.l);
				apply += (System.nanoTime() - t0) / 1000;
				records.addAll(out);
				long[] sums = {profit, uq, uv};
				ComponentBuilder.sumEffect(before, after, out, added, removed, lots, sums);
				profit = sums[0];
				uq = sums[1];
				uv = sums[2];
				if (commit)
				{
					journaled.addAll(journal.journal(account, ComponentBuilder.runLines(c, before, out, voided, wide ? null : rs, tag, at)));
					builder.adopt(c, before, after);
					done.add(comp);
				}
			}
			if (commit && wide)
			{
				List<StoredRecord> lines = new ArrayList<>();
				for (int k = 0; k < rs.size(); k++)
				{
					lines.add(choiceLines[k] != null ? choiceLines[k]
						: StoredRecord.of(at, recItems.get(k).length == 0 ? new int[0] : recItems.get(k), rs.get(k)));
				}
				journaled.addAll(journal.journal(account, lines));
			}
		}
		catch (RuntimeException | IOException e)
		{
			if (commit && wide && !done.isEmpty())
			{
				rollback(accts, done, merchStart);
			}
			throw e;
		}
		if (commit)
		{
			builder.restoreChoices(rs);
			journal.lastJournaled = journaled;
		}
		return new Preview(records, added, removed, profit, uq, uv, new ArrayList<>(lots.values()),
			new ArrayList<>(allItems), new ArrayList<>(new TreeSet<>(accts)), load, replay, apply);
	}

	/**
	 * Undoes the components a failed wide command already journaled: the choices aren't journaled, so rebuilding those
	 * components from the journal re-derives what was in force before (the difference is journaled as a repair).
	 */
	private void rollback(Set<String> accts, List<Set<Integer>> done, Map<String, Long> merchStart)
	{
		for (Set<Integer> comp : done)
		{
			try
			{
				Comp c = builder.buildComponent(accts, comp);
				builder.repair(c);
				builder.reseed(c);
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("rolling back a failed account-wide choice failed for items {}; rebuild the account", comp, e);
			}
		}
		if (merchStart != null)
		{
			for (Map.Entry<String, Long> e : merchStart.entrySet())
			{
				state.hot.seedMerchProgress(e.getKey(), e.getValue());
			}
		}
	}

	private static boolean intersects(Set<Integer> comp, int[] its)
	{
		for (int i : its)
		{
			if (comp.contains(i))
			{
				return true;
			}
		}
		return false;
	}

	/** Components with the ones holding any of {@code its} merged into one. */
	private static List<Set<Integer>> mergeTouching(List<Set<Integer>> comps, int[] its)
	{
		List<Set<Integer>> out = new ArrayList<>();
		Set<Integer> merged = null;
		for (Set<Integer> c : comps)
		{
			if (intersects(c, its))
			{
				if (merged == null)
				{
					merged = new TreeSet<>(c);
					out.add(merged);
				}
				else
				{
					merged.addAll(c);
				}
			}
			else
			{
				out.add(c);
			}
		}
		return out;
	}
}
