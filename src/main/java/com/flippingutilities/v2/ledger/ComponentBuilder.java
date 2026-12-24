package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.ledger.ComponentBuilder.Comp;
import com.flippingutilities.v2.ledger.ComponentBuilder.Gathered;
import com.flippingutilities.v2.ledger.ComponentBuilder.JournalLine;
import com.flippingutilities.v2.ledger.ComponentBuilder.State;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.UnknownRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;

/**
 * The component path: a recalculation loads the full history of the affected items across the accounts that tie them
 * ({@link #gather}), replays it on a fresh {@link Ledger} ({@link #replay}, static: it reads no engine state, so it
 * runs on any thread), maps the rebuilt transactions to the stored ids by content and journals any divergence as a
 * repair ({@link #repair}), then re-seeds the hot ledger's books for those items from it ({@link #reseed}). A preview
 * does the same on a ledger it throws away. {@link State} is what a preview compares before and after a command.
 */
// logs under the engine's name, as before the split
@Slf4j(topic = "com.flippingutilities.v2.ledger.LedgerEngine")
final class ComponentBuilder
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final EngineState state;
	private final SyncRoles sync;
	private final ComponentGraph graph;
	private final SnapshotPublisher publisher;
	private final Journal journal;

	ComponentBuilder(EngineState state, SyncRoles sync, ComponentGraph graph, SnapshotPublisher publisher,
		Journal journal)
	{
		this.state = state;
		this.sync = sync;
		this.graph = graph;
		this.publisher = publisher;
		this.journal = journal;
	}

	/** A ledger rebuilt from the full history of some items of some accounts. */
	static final class Comp
	{
		final Ledger l;
		final Set<String> accounts;
		final Set<Integer> items;
		final Reconciler.Reconcile rec;
		final Map<String, TransactionRecord> stored;
		/** The items of the stored transactions that nothing gives any more, as their lines say. */
		final Map<String, int[]> orphanItems;
		/** Engine-made movements the journal lacks ({@link ComponentBuilder#lotsToWrite}). */
		final List<MovementRecord> lots;
		/** Id of each choice whose last version doesn't apply -> why. */
		final Map<String, String> refused;
		/** When the version that counts of each engine-made movement arrived ({@link ComponentBuilder#newerLot}). */
		private final Map<String, Long> lotArrivals;
		final long loadMicros;
		final long replayMicros;

		Comp(Ledger l, Set<String> accounts, Set<Integer> items, Reconciler.Reconcile rec, Map<String, TransactionRecord> stored,
			Map<String, int[]> orphanItems, List<MovementRecord> lots, Map<String, Long> lotArrivals, Map<String, String> refused, long loadMicros,
			long replayMicros)
		{
			this.l = l;
			this.accounts = accounts;
			this.items = items;
			this.rec = rec;
			this.stored = stored;
			this.orphanItems = orphanItems;
			this.lots = lots;
			this.refused = refused;
			this.lotArrivals = lotArrivals;
			this.loadMicros = loadMicros;
			this.replayMicros = replayMicros;
		}

		/**
		 * The arrival of a version of a lot that is written at {@code at}. It has to come after the version it replaces, also when another
		 * PC's clock was ahead, or this one's was set back: else the older one goes on counting. One millisecond after is enough, so the
		 * clock catches up however often the lot is written.
		 */
		long lotArrives(String id, long at)
		{
			return lotArrivals.merge(id, at, (was, now) -> Math.max(was + 1, now));
		}
	}

	/**
	 * A journal line gathered for a component: its account, that account's place in the cluster order (which breaks ties
	 * between lines of one arrival time), and the line.
	 */
	static final class JournalLine
	{
		final String account;
		final int order;
		final StoredRecord line;

		JournalLine(String account, int order, StoredRecord line)
		{
			this.account = account;
			this.order = order;
			this.line = line;
		}
	}

	/** A component's journal lines in replay order, and the groups in force: what {@link #replay} needs. */
	static final class Gathered
	{
		final Set<String> accounts;
		final Set<Integer> items;
		final List<JournalLine> lines;
		final List<GroupRecord> groups;
		final long loadMicros;

		Gathered(Set<String> accounts, Set<Integer> items, List<JournalLine> lines, List<GroupRecord> groups, long loadMicros)
		{
			this.accounts = accounts;
			this.items = items;
			this.lines = lines;
			this.groups = groups;
			this.loadMicros = loadMicros;
		}
	}

	/** What a preview compares: transactions, profit, unresolved units and open lots of a ledger. */
	static final class State
	{
		/** Active transactions by id (objects: a voided one keeps its content, so records are made only for the diff). */
		final Map<String, Tx> tx = new HashMap<>();
		long profit;
		long unresolvedQty;
		long unresolvedValue;
		final Map<String, Long> lots = new HashMap<>();
		final Map<String, Long> merch;

		private State(Ledger l)
		{
			for (Tx t : l.activeTxs())
			{
				tx.put(t.id, t);
			}
			profit = l.profit();
			for (Ledger.OpenUnits u : l.unfunded())
			{
				unresolvedQty += u.qty();
				Long v = u.value();
				unresolvedValue += v == null ? 0 : v;
			}
			for (Ledger.OpenUnits u : l.openLots())
			{
				lots.merge(u.ref + "|" + (u.pool == null ? "" : u.pool.wire()), u.qty(), Long::sum);
			}
			merch = new HashMap<>(l.merchProgress());
		}

		static State of(Ledger l)
		{
			return new State(l);
		}
	}

	Comp buildComponent(Set<String> accts, Set<Integer> items) throws IOException
	{
		return buildComponent(accts, items, null);
	}

	/** @param preloaded the component's journal lines already read ({@code {account, account index, line}}), or null */
	Comp buildComponent(Set<String> accts, Set<Integer> items, List<JournalLine> preloaded) throws IOException
	{
		long[] skipped = {0};
		Comp c = replay(gather(accts, items, preloaded), state.opt, skipped);
		state.stats.skippedChoices += skipped[0];
		return c;
	}

	/** Reads a component's journal lines (ledger thread: storage and the choices list). */
	Gathered gather(Set<String> accts, Set<Integer> items, List<JournalLine> preloaded) throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		long t0 = System.nanoTime();
		state.stats.componentBuilds++;
		List<String> order = new ArrayList<>(new TreeSet<>(accts));
		List<JournalLine> lines = preloaded != null ? preloaded : new ArrayList<>();
		Set<String> seen = new HashSet<>();
		if (preloaded != null)
		{
			for (JournalLine o : preloaded)
			{
				seen.add(o.account + "|" + o.line.getPosition());
			}
		}
		for (int ai = 0; preloaded == null && ai < order.size(); ai++)
		{
			String a = order.get(ai);
			int idx = ai;
			for (int item : items)
			{
				state.store.loadItem(a, item, s -> {
					if (seen.add(a + "|" + s.getPosition()))
					{
						lines.add(new JournalLine(a, idx, s));
					}
				});
			}
		}
		Set<EngineState.Held> candidates = Collections.newSetFromMap(new IdentityHashMap<>());
		candidates.addAll(state.itemless);
		for (int item : items)
		{
			candidates.addAll(state.choicesByItem.getOrDefault(item, Collections.emptyList()));
		}
		for (EngineState.Held h : candidates)
		{
			if (relevant(h, accts, items) && seen.add(h.account + "|" + h.line.getPosition()))
			{
				int idx = order.indexOf(h.account);
				lines.add(new JournalLine(h.account, idx < 0 ? order.size() : idx, h.line));
			}
		}
		// accounts that were linked with these before a group changed: their journals may hold these accounts'
		// transactions (derived from a former member's fact) and voids of them. The stored transactions are the same
		// whichever accounts are grouped now, or a rebuild adopts a voided id, or writes a copy of a live one.
		List<String> former = new ArrayList<>(new TreeSet<>(graph.formerlyLinked(accts)));
		for (int fi = 0; fi < former.size(); fi++)
		{
			String a = former.get(fi);
			int idx = order.size() + 1 + fi;
			for (int item : items)
			{
				state.store.loadItem(a, item, s -> {
					LedgerRecord r = s.getRecord();
					boolean ours = r instanceof VoidRecord || (r instanceof TransactionRecord && !ItemTags.isLegacy(r)
						&& accts.contains(((TransactionRecord) r).getAccount()));
					if (ours && seen.add(a + "|" + s.getPosition()))
					{
						lines.add(new JournalLine(a, idx, s));
					}
				});
			}
		}
		lines.sort(Comparator.<JournalLine>comparingLong(o -> o.line.getArrivedAt())
			.thenComparingInt(o -> o.order).thenComparingLong(o -> o.line.getPosition()));
		state.stats.componentLines += lines.size();
		return new Gathered(accts, items, lines, new ArrayList<>(state.hot.groups().values()), (System.nanoTime() - t0) / 1000);
	}

	/**
	 * Replays gathered lines into a fresh ledger. Static: it reads no engine state, so it runs on any thread (settle
	 * batches and W4 bulk answers replay off the ledger thread, {@link LedgerEngine#prepare}). {@code skipped[0]} counts the choices
	 * that no longer apply.
	 */
	static Comp replay(Gathered g, LedgerEngine.Options opt, long[] skipped)
	{
		long t1 = System.nanoTime();
		Set<String> accts = g.accounts;
		Set<Integer> items = g.items;
		List<JournalLine> lines = withoutGivenBack(g.lines, accts);
		Ledger l = EngineState.newLedger(opt);
		for (GroupRecord gr : g.groups)
		{
			l.restoreChoice(gr);
		}
		// account records (their freeze cutover) before anything: a hybrid upgrade journals its own at the start of the
		// history, but a PC that pulled the account has the site's copy only, which arrived at the cutover. The 1.x sales
		// before it must be frozen on both, or the follower's replay matches them against carried units (writer ≠
		// follower). Applied again at their arrival, which changes nothing.
		for (JournalLine o : lines)
		{
			LedgerRecord r = o.line.getRecord();
			if (r instanceof AccountRecord)
			{
				l.restoreChoice(r);
			}
		}
		Map<String, TransactionRecord> stored = new LinkedHashMap<>();
		Map<String, StoredRecord> storedLots = new java.util.HashMap<>();
		// legacy results claim their units before anything is replayed: a group member's sale replayed earlier in
		// arrival order must not take units v1 already used (review L1)
		List<TransactionRecord> legacy = new ArrayList<>();
		for (JournalLine o : lines)
		{
			LedgerRecord r = o.line.getRecord();
			if (ItemTags.isLegacy(r) && !ItemTags.legless((TransactionRecord) r))
			{
				legacy.add(LedgerEngine.withAccount((TransactionRecord) r, o.account));
			}
		}
		l.claimLegacy(legacy);
		// a void ends its transaction whatever the order: the replay goes by arrival time, and a void journaled after its
		// transaction can carry an earlier arrival (the late fact that caused it), or sit in another account's journal
		Set<String> voided = new HashSet<>();
		for (JournalLine o : lines)
		{
			LedgerRecord r = o.line.getRecord();
			if (r instanceof VoidRecord)
			{
				voided.add(((VoidRecord) r).getTransactionId());
			}
		}
		Map<String, String> refused = new LinkedHashMap<>();
		// consecutive choices of one account and arrival (one command's batch) are applied together, as the command did
		List<LedgerRecord> run = new ArrayList<>();
		String runAccount = null;
		long runAt = 0;
		for (JournalLine o : lines)
		{
			String a = o.account;
			StoredRecord s = o.line;
			LedgerRecord r = s.getRecord();
			if (!run.isEmpty() && (!(r instanceof DecisionRecord) || !a.equals(runAccount) || s.getArrivedAt() != runAt)
				&& applies(r))
			{
				applyRun(l, runAccount, run, runAt, skipped, refused);
			}
			if (r instanceof TransactionRecord)
			{
				if (!voided.contains(((TransactionRecord) r).getId()))
				{
					stored.put(((TransactionRecord) r).getId(), (TransactionRecord) r);
				}
				if (!ItemTags.isLegacy(r))
				{
					continue;
				}
			}
			if (r instanceof VoidRecord)
			{
				continue;
			}
			if (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() == Origin.ENGINE)
			{
				storedLots.merge(((MovementRecord) r).getId(), s, (x, y) -> newerLot(x, y) ? y : x);
				continue;
			}
			if (r instanceof SuggestionRecord || r instanceof UnknownRecord || r instanceof HeaderRecord || r instanceof GroupRecord)
			{
				continue;
			}
			if (r instanceof DecisionRecord)
			{
				run.add(r);
				refused.remove(((DecisionRecord) r).getId());
				runAccount = a;
				runAt = s.getArrivedAt();
				continue;
			}
			try
			{
				l.apply(a, r, s.getArrivedAt());
			}
			catch (LedgerException e)
			{
				// refused before it changed anything (Ledger.apply guarantees it): the line is skipped
				skipped[0]++;
				if (r instanceof PolicyRecord)
				{
					refused.put(((PolicyRecord) r).getId(), e.getMessage());
				}
				log.debug("choice {} no longer applies: {}", r, e.getMessage());
			}
		}
		applyRun(l, runAccount, run, runAt, skipped, refused);
		l.releaseClaims();
		Reconciler.Reconcile rec = l.adoptStoredIds(stored.values());
		Map<String, int[]> orphanItems = new HashMap<>();
		if (!rec.orphanIds.isEmpty())
		{
			Set<String> orphans = new HashSet<>(rec.orphanIds);
			for (JournalLine o : lines)
			{
				if (o.line.getRecord() instanceof TransactionRecord && orphans.contains(((TransactionRecord) o.line.getRecord()).getId()))
				{
					orphanItems.put(((TransactionRecord) o.line.getRecord()).getId(), o.line.getItems());
				}
			}
		}
		Map<String, Long> lotArrivals = new HashMap<>();
		storedLots.forEach((id, s) -> lotArrivals.put(id, s.getArrivedAt()));
		return new Comp(l, accts, items, rec, stored, orphanItems, lotsToWrite(l, storedLots), lotArrivals, refused, g.loadMicros,
			(System.nanoTime() - t1) / 1000);
	}

	/**
	 * The lines without the trades one of these accounts gave back and another one has now (a claimed 1.x file, taken by the wrong account
	 * first): a trade is there once, and it is the other's. Accounts stay linked after a choice between them is taken back.
	 */
	private static List<JournalLine> withoutGivenBack(List<JournalLine> lines, Set<String> accts)
	{
		if (accts.size() < 2 || lines.stream().noneMatch(o -> o.line.getRecord() instanceof TradeRecord && ((TradeRecord) o.line.getRecord()).isGivenBack()))
		{
			return lines;
		}
		Map<String, Map<String, Boolean>> givenBack = new HashMap<>(); // trade -> account -> as its last line says
		for (JournalLine o : lines)
		{
			if (o.line.getRecord() instanceof TradeRecord)
			{
				TradeRecord t = (TradeRecord) o.line.getRecord();
				givenBack.computeIfAbsent(t.getId(), k -> new HashMap<>()).put(o.account, t.isGivenBack());
			}
		}
		givenBack.values().removeIf(by -> !by.containsValue(true) || !by.containsValue(false));
		return givenBack.isEmpty() ? lines : lines.stream().filter(o ->
		{
			LedgerRecord r = o.line.getRecord();
			String trade = r instanceof TradeRecord ? ((TradeRecord) r).getId() : r instanceof FillRecord ? ((FillRecord) r).getTradeId() : null;
			return trade == null || !givenBack.getOrDefault(trade, Collections.emptyMap()).getOrDefault(o.account, false);
		}).collect(Collectors.toList());
	}

	/**
	 * The engine-made movements (the lots recipes make, legs of transfers) that the journal doesn't have as this derivation does:
	 * a result refers to them, so whoever gets it needs them too. One written before has to say when it changed, or the site keeps
	 * the version it has.
	 */
	private static List<MovementRecord> lotsToWrite(Ledger l, Map<String, StoredRecord> storedLots)
	{
		List<MovementRecord> out = new ArrayList<>();
		for (MovementRecord m : l.engineMovements())
		{
			StoredRecord line = storedLots.remove(m.getId());
			MovementRecord was = line == null ? null : (MovementRecord) line.getRecord();
			if (was == null)
			{
				out.add(m);
			}
			else if (was.isDeleted() || !Reconciler.sameEncoding(m, was.toBuilder().modifiedAt(m.getModifiedAt()).build()))
			{
				out.add(m.toBuilder().modifiedAt(CHANGED).build());
			}
		}
		for (StoredRecord line : storedLots.values())
		{
			MovementRecord was = (MovementRecord) line.getRecord();
			if (!was.isDeleted())
			{
				out.add(was.toBuilder().deleted(true).modifiedAt(CHANGED).build()); // nothing makes it any more
			}
		}
		return out;
	}

	/**
	 * Whether {@code b} replaces {@code a}, both lines of the same lot of the engine: the one that arrived later, then the later line. Not
	 * the line order alone: a pull can bring another PC's version after this PC calculated the lot again. The sync sends the version that
	 * counts by this rule, and no other.
	 */
	public static boolean newerLot(StoredRecord a, StoredRecord b)
	{
		return newerLot(a.getArrivedAt(), a.getPosition(), b.getArrivedAt(), b.getPosition());
	}

	public static boolean newerLot(long aArrived, long aPosition, long bArrived, long bPosition)
	{
		return bArrived != aArrived ? bArrived > aArrived : bPosition > aPosition;
	}

	/** Stands for the time a repair is written, which a replay (on another thread) doesn't know. */
	private static final Long CHANGED = -1L;

	/** Whether a component replay applies the line to its ledger (the others are derived or informational). */
	private static boolean applies(LedgerRecord r)
	{
		return !(r instanceof VoidRecord || r instanceof SuggestionRecord || r instanceof UnknownRecord
			|| r instanceof HeaderRecord || r instanceof GroupRecord
			|| (r instanceof TransactionRecord && !ItemTags.isLegacy(r))
			|| (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() == Origin.ENGINE));
	}

	/** A run of choices replayed together; a choice that no longer applies is skipped, as on its own. */
	private static void applyRun(Ledger l, String account, List<LedgerRecord> run, long at, long[] skipped, Map<String, String> refused)
	{
		if (run.isEmpty())
		{
			return;
		}
		// (two versions of a choice can have the same arrival: the last one tells)
		Map<String, LedgerRecord> last = new java.util.HashMap<>();
		run.forEach(r -> last.put(((DecisionRecord) r).getId(), anyAccount(r)));
		l.applyAll(account, run, at, (r, e) -> {
			// refused before it changed anything: the line is skipped
			skipped[0]++;
			String id = ((DecisionRecord) r).getId();
			if (anyAccount(r).equals(last.get(id)))
			{
				refused.put(id, e.getMessage());
			}
			log.debug("choice no longer applies: {}", e.getMessage());
		});
		run.clear();
	}

	/** (the ledger fills in the account a line lacks) */
	private static DecisionRecord anyAccount(LedgerRecord r)
	{
		return ((DecisionRecord) r).toBuilder().account(null).build();
	}

	private static boolean relevant(EngineState.Held h, Set<String> accts, Set<Integer> items)
	{
		LedgerRecord r = h.line.getRecord();
		boolean everyAccount = r instanceof DecisionRecord && ((DecisionRecord) r).getAccount() == null;
		if (!everyAccount && !accts.contains(h.account))
		{
			return false;
		}
		if (r instanceof AccountRecord)
		{
			return true;
		}
		int[] its = h.line.getItems();
		if (its.length == 0)
		{
			return true;
		}
		for (int i : its)
		{
			if (items.contains(i))
			{
				return true;
			}
		}
		return false;
	}

	/** Journals the repair of divergences between a rebuilt component and the stored transactions. */
	void repair(Comp c) throws IOException
	{
		if (state.refused != null)
		{
			state.refused.putAll(c.refused);
		}
		boolean lots = !c.lots.isEmpty();
		if (c.rec.orphanIds.isEmpty() && c.rec.missing.isEmpty() && (!lots || state.readOnly))
		{
			if (sync.syncFollow)
			{
				sync.waitDone(c.accounts, c.items);
			}
			return;
		}
		if (sync.syncFollow && !state.readOnly && leftToTheirWriters(c))
		{
			return;
		}
		if (state.readOnly)
		{
			// the writer journals the repair (or already did, in lines not followed yet): this view shows the derivation
			state.readOnlyDivergences++;

			log.debug("read-only: {} stored transactions not derived, {} missing, items {}", c.rec.orphanIds.size(),
				c.rec.missing.size(), c.items);
			return;
		}
		state.stats.repairs += c.rec.orphanIds.size() + c.rec.missing.size();
		if (c.stored.isEmpty() || (c.rec.orphanIds.isEmpty() && c.rec.missing.isEmpty()))
		{
			// nothing stored yet (a converted journal's first open): the first derivation, not a divergence
			log.debug("ledger: {} transactions derived for the first time, items {}", c.rec.missing.size(), c.items);
		}
		else
		{
			log.warn("ledger repair: {} stored transactions no longer derived, {} missing, items {}", c.rec.orphanIds.size(),
				c.rec.missing.size(), c.items);
		}
		long now = state.now();
		Map<String, List<StoredRecord>> byAccount = new LinkedHashMap<>();
		for (String id : c.rec.orphanIds)
		{
			TransactionRecord x = c.stored.get(id);
			if (x != null && ItemTags.isLegacy(x))
			{
				// frozen v1 results are never voided by a repair (review L1): kept, and reported
				state.stats.keptLegacy++;
				log.warn("ledger repair: legacy result {} is no longer derived; kept as journaled", id);
				continue;
			}
			String a = x != null && x.getAccount() != null ? x.getAccount() : c.accounts.iterator().next();
			// (the trades it was made of can be gone with their account: a void without an item is missing in the item's history)
			byAccount.computeIfAbsent(a, k -> new ArrayList<>()).add(StoredRecord.of(now, ItemTags.itemsOf(x, c.l, null, c.orphanItems.get(id)),
				VoidRecord.builder().transactionId(id).at(now).reason("repair").build()));
		}
		for (MovementRecord m : c.lots)
		{
			// before the results that refer to them
			MovementRecord x = CHANGED.equals(m.getModifiedAt()) ? m.toBuilder().modifiedAt(now).build() : m;
			String a = x.getAccount() != null ? x.getAccount() : c.accounts.iterator().next();
			byAccount.computeIfAbsent(a, k -> new ArrayList<>()).add(StoredRecord.of(c.lotArrives(x.getId(), now), ItemTags.itemsOf(x, c.l, null), x));
		}
		for (TransactionRecord x : c.rec.missing)
		{
			String a = x.getAccount() != null ? x.getAccount() : c.accounts.iterator().next();
			byAccount.computeIfAbsent(a, k -> new ArrayList<>()).add(StoredRecord.of(now, ItemTags.itemsOf(x, c.l, null), x));
		}
		for (Map.Entry<String, List<StoredRecord>> e : byAccount.entrySet())
		{
			String to = journalFor(e.getKey(), c.accounts);
			if (to != null)
			{
				journal.journal(to, e.getValue());
			}
		}
	}

	/**
	 * Sync v2: takes out of a repair what other PCs write, the holders of those accounts' leases; until they do, this derivation only
	 * shows.
	 *
	 * @return whether nothing is left for this PC to write
	 */
	private boolean leftToTheirWriters(Comp c)
	{
		int[] items = c.items.stream().mapToInt(Integer::intValue).toArray();
		Set<String> waiting = new HashSet<>();
		boolean ask = sync.changedElsewhere(c.accounts, c.items);
		java.util.function.Predicate<String> theirs = owner -> {
			String a = owner != null ? owner : c.accounts.iterator().next();
			if (sync.writesResults(a))
			{
				return false;
			}
			if (waiting.add(a))
			{
				sync.resultsWait(a, items, ask);
			}
			return true;
		};
		c.rec.orphanIds.removeIf(id -> theirs.test(c.stored.containsKey(id) ? c.stored.get(id).getAccount() : null));
		c.rec.missing.removeIf(x -> theirs.test(x.getAccount()));
		c.lots.removeIf(m -> theirs.test(m.getAccount()));
		Set<String> done = new HashSet<>(c.accounts);
		waiting.forEach(a -> done.removeAll(graph.group(a)));
		sync.waitDone(done, c.items);
		return c.rec.orphanIds.isEmpty() && c.rec.missing.isEmpty() && c.lots.isEmpty();
	}

	/**
	 * The journal a repair writes an account's lines to: its own. Flips of an account whose folder isn't here can be in the journals
	 * of others, and nothing derives them then; writing about them would make an empty folder for it. One that was deleted: they
	 * are gone, and one of the others says so. One whose folder is away for a moment (it is made again, or restored): they aren't
	 * gone, and it is calculated when it is back.
	 *
	 * @return null: nothing is written
	 */
	private String journalFor(String account, Set<String> linked)
	{
		if (state.store.isHere(account))
		{
			return account;
		}
		return state.store.isAway(account) ? null : linked.stream().filter(state.store::isHere).findFirst().orElse(null);
	}

	/** Replaces the hot ledger's books (and index rows) for a component with the component ledger's state. */
	void reseed(Comp c)
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		Set<String> scopes = new HashSet<>();
		for (String a : c.accounts)
		{
			scopes.add(state.hot.scopeFor(a));
		}
		Set<String> keys = new HashSet<>(c.l.books().keySet());
		for (String s : scopes)
		{
			for (int item : c.items)
			{
				String k = Book.key(s, item);
				if (state.hot.books().containsKey(k))
				{
					keys.add(k);
				}
			}
		}
		// only these books change: the next snapshot redoes their items' open lots, not every lot of the profile
		Set<Integer> its = new HashSet<>(c.items);
		for (String k : keys)
		{
			Book b = state.hot.books().get(k);
			if (b != null)
			{
				its.add(b.item);
			}
		}
		for (Book b : c.l.books().values())
		{
			its.add(b.item);
		}
		if (publisher.openCache != null)
		{
			publisher.openDirty.addAll(its);
		}
		publisher.bumpItems(its);
		state.hot.dropBooks(keys);
		state.hot.seedLots(c.l.exportLots(keys));
		for (Ledger.ShortState s : c.l.exportShorts(keys))
		{
			state.hot.seedShort(s.tx, s.saleRef, s.account, s.item, s.qty, s.total, s.tax, s.orderTime, s.tieCreated);
		}
		for (Book b : c.l.exportBooks(keys))
		{
			state.hot.seedBook(b.scope, b.item, b.lastOutflow, b.lateFrom, b.lateAnchors);
		}
		for (TradeRecord t : c.l.trades().values())
		{
			if (t.getState() == com.flippingutilities.v2.model.TradeState.ACTIVE)
			{
				state.hot.restoreChoice(t);
			}
		}
		state.index.dropItems(c.accounts, c.items);
		IndexMath.addLedger(state.index, c.l, c.items, c.accounts);
		// the component read every journal line of its items (former group members' included): what it doesn't hold as
		// stored or derive is voided, even when the void sits in a journal a scan of the current group didn't read
		Set<String> derived = new HashSet<>();
		for (Tx t : c.l.activeTxs())
		{
			derived.add(t.id);
		}
		// the hot window stays sorted (hotPut / hotRemove): a snapshot after a recalculation doesn't sort it again
		// (read-only, or a sync v2 follower: only stored transactions are listed)
		Set<String> storedOnly = new HashSet<>(c.accounts);
		storedOnly.removeIf(a -> !state.readOnly && sync.writesResults(a));
		List<String> gone = new ArrayList<>();
		for (int item : c.items)
		{
			for (String id : state.hotByItem.getOrDefault(item, Collections.emptySet()))
			{
				TransactionRecord x = state.hotTx.get(id);
				if (x != null && c.accounts.contains(x.getAccount()) && !c.stored.containsKey(id)
					&& (storedOnly.contains(x.getAccount()) || !derived.contains(id)))
				{
					gone.add(id);
				}
			}
		}
		for (String id : gone)
		{
			publisher.hotRemove(id);
			publisher.hotItemRemove(id);
		}
		for (Tx t : c.l.activeTxs())
		{
			// read-only: only what the writer journaled is listed (it journals its own result of a divergence, with
			// other ids); held items and totals still come from this derivation
			if (t.closedAt >= state.hotStart && (!storedOnly.contains(t.account) || c.stored.containsKey(t.id)))
			{
				publisher.hotPut(t.toRecord());
				publisher.hotItemPut(t.id, ItemTags.mainItem(t));
			}
		}
		state.dirty.addAll(c.accounts);
	}

	/** Takes a journaled component run in: its books, then the merchant progress it changed. */
	void adopt(Comp c, State before, State after)
	{
		Map<String, Long> merchBefore = new HashMap<>(state.hot.merchProgress());
		reseed(c);
		for (Map.Entry<String, Long> e : after.merch.entrySet())
		{
			long delta = e.getValue() - before.merch.getOrDefault(e.getKey(), 0L);
			if (delta != 0)
			{
				state.hot.seedMerchProgress(e.getKey(), merchBefore.getOrDefault(e.getKey(), 0L) + delta);
			}
		}
	}

	/** A command's choices, once journaled, in the hot ledger's record of choices. */
	void restoreChoices(List<? extends LedgerRecord> rs)
	{
		for (LedgerRecord x : rs)
		{
			if (x instanceof DecisionRecord || x instanceof PolicyRecord || x instanceof TradeRecord
				|| (x instanceof MovementRecord && ((MovementRecord) x).getOrigin() != Origin.ENGINE))
			{
				state.hot.restoreChoice(x);
			}
		}
	}

	/** Adds what a component run did to a preview being summed: transactions added and removed, profit, unresolved, lots. */
	static void sumEffect(State before, State after, List<LedgerRecord> out, List<TransactionRecord> added,
		List<TransactionRecord> removed, Map<String, Preview.LotDelta> lots, long[] sums)
	{
		// a transaction one record of the batch wrote and a later one replaced isn't there afterwards
		Set<String> voided = new HashSet<>();
		for (LedgerRecord o : out)
		{
			if (o instanceof VoidRecord)
			{
				voided.add(((VoidRecord) o).getTransactionId());
			}
		}
		for (LedgerRecord o : out)
		{
			if (o instanceof TransactionRecord && !voided.contains(((TransactionRecord) o).getId()))
			{
				added.add((TransactionRecord) o);
			}
			else if (o instanceof VoidRecord)
			{
				Tx x = before.tx.get(((VoidRecord) o).getTransactionId());
				if (x != null)
				{
					removed.add(x.toRecord());
				}
			}
		}
		sums[0] += after.profit - before.profit;
		sums[1] += after.unresolvedQty - before.unresolvedQty;
		sums[2] += after.unresolvedValue - before.unresolvedValue;
		Set<String> keys = new TreeSet<>(before.lots.keySet());
		keys.addAll(after.lots.keySet());
		for (String k : keys)
		{
			long b = before.lots.getOrDefault(k, 0L);
			long a = after.lots.getOrDefault(k, 0L);
			if (a != b)
			{
				int bar = k.lastIndexOf('|');
				String p = k.substring(bar + 1);
				lots.put(k, new Preview.LotDelta(k.substring(0, bar), p.isEmpty() ? null : Pool.fromWire(p), b, a));
			}
		}
	}

	/**
	 * The lines a component run journals: an item command's choices first ({@code choices}; null for a wide command,
	 * which journals them once every component applied), then what they derived.
	 */
	static List<StoredRecord> runLines(Comp c, State before, List<LedgerRecord> out, Map<String, int[]> voided,
		List<? extends LedgerRecord> choices, int[] tag, long at)
	{
		List<StoredRecord> lines = new ArrayList<>();
		// a void the last command doesn't list (its source was deleted, e.g. a movement): index it under the voided
		// transaction's items from before the command, or per-item loads keep the transaction alive
		for (LedgerRecord o : out)
		{
			if (o instanceof VoidRecord && !voided.containsKey(((VoidRecord) o).getTransactionId()))
			{
				Tx x = before.tx.get(((VoidRecord) o).getTransactionId());
				if (x != null)
				{
					voided.put(x.id, ItemTags.itemsOfTx(x));
				}
			}
		}
		// the choices, then what they derived (a replay applies the run of choices together again)
		for (int k = 0; choices != null && k < choices.size(); k++)
		{
			lines.add(StoredRecord.of(at, ItemTags.itemsOf(choices.get(k), c.l, null, tag), choices.get(k)));
		}
		for (LedgerRecord o : out)
		{
			// (of what a run derives, only lots are written again under their id)
			lines.add(StoredRecord.of(o instanceof MovementRecord ? c.lotArrives(((MovementRecord) o).getId(), at) : at, ItemTags.itemsOf(o, c.l, voided), o));
		}
		return lines;
	}
}
