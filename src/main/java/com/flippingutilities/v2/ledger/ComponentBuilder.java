package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.ledger.ComponentBuilder.Comp;
import com.flippingutilities.v2.ledger.ComponentBuilder.Gathered;
import com.flippingutilities.v2.ledger.ComponentBuilder.JournalLine;
import com.flippingutilities.v2.ledger.ComponentBuilder.State;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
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
		/**
		 * The last version of every engine-made movement the journal has, {@link #lots} included. One that was taken back and is made
		 * again has to say that it is newer, or the site keeps it deleted.
		 */
		final Map<String, MovementRecord> writtenLots;
		/** When the version that counts of each of them arrived ({@link ComponentBuilder#newerLot}). */
		private final Map<String, Long> lotArrivals;
		final long loadMicros;
		final long replayMicros;
		/** When the last line of it is replayed. */
		long lastAt = Long.MIN_VALUE;
		/** The fact replayed last (null: none), and its arrival. */
		LedgerRecord lastFact;
		long lastFactArrived;
		/** The choice edited last (null: none), and the arrival its line carries. */
		LedgerRecord lastChoice;
		long lastChoiceArrived;
		/** Choices that can't apply now: they stay stored, and every replay tries them again. */
		final Map<String, EngineState.NotApplied> waiting = new HashMap<>();
		/** Why each of them can't, by id. */
		final Map<String, String> refused = new LinkedHashMap<>();
		/** Every choice it was replayed with. */
		Set<String> choices = Collections.emptySet();
		/** {@link LastVersions#gone}. */
		Set<String> gone = Collections.emptySet();

		Comp(Ledger l, Set<String> accounts, Set<Integer> items, Reconciler.Reconcile rec, Map<String, TransactionRecord> stored,
			Map<String, int[]> orphanItems, List<MovementRecord> lots, Map<String, MovementRecord> writtenLots, Map<String, Long> lotArrivals,
			long loadMicros, long replayMicros)
		{
			this.l = l;
			this.accounts = accounts;
			this.items = items;
			this.rec = rec;
			this.stored = stored;
			this.orphanItems = orphanItems;
			this.lots = lots;
			this.writtenLots = writtenLots;
			this.lotArrivals = lotArrivals;
			lots.forEach(m -> writtenLots.put(m.getId(), m));
			writtenLots.forEach((id, m) ->
			{
				if (m.isDeleted())
				{
					l.state.retractedLots.add(id);
				}
			});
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

		/** A choice it has now. */
		void noteChoice(LedgerRecord r, long arrivedAt)
		{
			if ((r instanceof DecisionRecord || r instanceof PolicyRecord) && !Edits.neutral(r)
				&& (lastChoice == null || Edits.compare(lastChoice, lastChoiceArrived, Edits.idOf(lastChoice), r, arrivedAt, Edits.idOf(r)) < 0))
			{
				lastChoice = r;
				lastChoiceArrived = arrivedAt;
			}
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
		return replay(gather(accts, items, preloaded));
	}

	Comp replay(Gathered g)
	{
		long[] skipped = {0};
		Comp c = replay(g, state.opt, skipped);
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
		// the last version of a choice, also when it isn't filed under these items any more
		for (JournalLine o : new ArrayList<>(lines))
		{
			LedgerRecord r = o.line.getRecord();
			EngineState.Held h = r instanceof DecisionRecord || r instanceof PolicyRecord ? state.latestChoices.get(Edits.idOf(r)) : null;
			if (h != null && seen.add(h.account + "|" + h.line.getPosition()))
			{
				int idx = order.indexOf(h.account);
				lines.add(new JournalLine(h.account, idx < 0 ? order.size() : idx, h.line));
			}
		}
		lines.sort(BY_ARRIVAL);
		state.stats.componentLines += lines.size();
		return new Gathered(accts, items, lines, new ArrayList<>(state.hot.groups().values()), (System.nanoTime() - t0) / 1000);
	}

	private static final Comparator<JournalLine> BY_ARRIVAL = Comparator.<JournalLine>comparingLong(o -> o.line.getArrivedAt())
		.thenComparingInt(o -> o.order).thenComparingLong(o -> o.line.getPosition());

	/**
	 * The order of facts that arrived in the same millisecond (an import, a sync): by their own time. Their place in the journal differs
	 * from PC to PC.
	 */
	private static int compareFacts(LedgerRecord a, long aArrived, LedgerRecord b, long bArrived)
	{
		int c = Long.compare(aArrived, bArrived);
		if (c == 0)
		{
			// (a result is made from units that are here)
			c = Boolean.compare(a instanceof TransactionRecord, b instanceof TransactionRecord);
		}
		return c != 0 ? c : ownKey(a).compareTo(ownKey(b));
	}

	private static int compareFacts(JournalLine a, JournalLine b)
	{
		return compareFacts(a.line.getRecord(), a.line.getArrivedAt(), b.line.getRecord(), b.line.getArrivedAt());
	}

	private static OKey ownKey(LedgerRecord r)
	{
		if (r instanceof FillRecord)
		{
			FillRecord f = (FillRecord) r;
			return new OKey(f.orderTime(), f.isBuy() ? OKey.INFLOW : OKey.OUTFLOW, 0, f.getTradeId(), f.getSeq());
		}
		if (r instanceof MovementRecord)
		{
			MovementRecord m = (MovementRecord) r;
			return new OKey(m.getAt(), OKey.DECISION, 0, m.getId(), 0);
		}
		if (r instanceof TransactionRecord)
		{
			return new OKey(((TransactionRecord) r).getClosedAt(), OKey.DECISION, 0, ((TransactionRecord) r).getId(), 0);
		}
		return OKey.MIN;
	}

	/** A choice of a replay, and when it is applied. */
	private static final class ChoiceLine
	{
		final JournalLine line;
		final long at;
		/** Of the facts that arrive at that very moment, those of before then go first: what was sold later wasn't there yet. */
		final long factsOfThen;

		ChoiceLine(JournalLine line, long at, long factsOfThen)
		{
			this.line = line;
			this.at = at;
			this.factsOfThen = factsOfThen;
		}

		boolean after(JournalLine fact)
		{
			long arrived = fact.line.getArrivedAt();
			return arrived < at || (arrived == at && ownKey(fact.line.getRecord()).time <= factsOfThen);
		}
	}

	/**
	 * What a replay applies: the last version of everything the player can edit. The PC where it was edited has every version, the
	 * others only the last one, and all of them get the same results.
	 */
	private static final class LastVersions
	{
		/** The trades with their last marks. They go first: what is excluded never counted, whenever it was excluded. */
		final Map<String, JournalLine> trades = new LinkedHashMap<>();
		/** Fills, movements, account records and results of 1.x by arrival. */
		final List<JournalLine> facts = new ArrayList<>();
		/**
		 * Choices when they were last edited ({@link Edits#appliedAt}), but not before the fills and movements they name: another PC's
		 * clock can be behind.
		 */
		final List<ChoiceLine> choices = new ArrayList<>();
		/** The lines of the choices, by id. */
		final Map<String, JournalLine> choiceLines = new HashMap<>();
		/**
		 * Results of 1.x that ended, though nothing else changes them: voided, or one of their trades was deleted (1.x removed it, and the
		 * player had it removed here too; or the site's trade editor). The site has none of a deleted trade either.
		 */
		final Set<String> gone = new HashSet<>();
		/** {@link #backAgain}. */
		final List<JournalLine> again = new ArrayList<>();

		/** @param frozenBefore an account's cutover, or null when 2.0 calculated all of it */
		LastVersions(List<JournalLine> lines, java.util.function.Function<String, Long> frozenBefore)
		{
			Map<String, JournalLine> movements = new HashMap<>();
			Map<String, JournalLine> named = new HashMap<>();
			for (JournalLine o : lines)
			{
				LedgerRecord r = o.line.getRecord();
				if (r instanceof TradeRecord)
				{
					TradeRecord t = (TradeRecord) r;
					JournalLine was = trades.get(t.getId());
					TradeRecord both = was == null ? t : Edits.latest((TradeRecord) was.line.getRecord(), t);
					trades.put(t.getId(), both == t ? o : new JournalLine(o.account, o.order,
						new StoredRecord(o.line.getPosition(), o.line.getArrivedAt(), o.line.getItems(), both)));
				}
				else if (r instanceof DecisionRecord || r instanceof PolicyRecord)
				{
					choiceLines.merge(Edits.idOf(r), o, LastVersions::later);
				}
				else if (Edits.idOf(r) != null)
				{
					movements.merge(Edits.idOf(r), o, LastVersions::later);
				}
			}
			for (JournalLine o : lines)
			{
				LedgerRecord r = o.line.getRecord();
				if (r instanceof VoidRecord)
				{
					gone.add(((VoidRecord) r).getTransactionId());
				}
				else if (ItemTags.isLegacy(r) && hasADeletedTrade((TransactionRecord) r))
				{
					gone.add(((TransactionRecord) r).getId());
				}
			}
			backAgain(lines, frozenBefore);
			for (int i = lines.size() - 1; i >= 0; i--)
			{
				// (a version can be written again behind another one: it arrived with its first line, on every PC)
				JournalLine first = lines.get(i);
				LedgerRecord r = first.line.getRecord();
				if (Edits.idOf(r) != null)
				{
					(r instanceof MovementRecord ? movements : choiceLines).computeIfPresent(Edits.idOf(r),
						(id, last) -> last.line.getRecord().equals(r) ? first : last);
				}
			}
			for (JournalLine o : choiceLines.values())
			{
				if (o.line.getRecord() instanceof DecisionRecord)
				{
					DecisionRecord d = (DecisionRecord) o.line.getRecord();
					if (d.getRef() != null)
					{
						named.put(d.getRef(), null);
					}
					d.getRefs().forEach(x -> named.put(x, null));
				}
			}
			for (JournalLine o : lines)
			{
				LedgerRecord r = o.line.getRecord();
				if (Edits.idOf(r) != null ? movements.get(Edits.idOf(r)) != o : !(applies(r) && !(r instanceof TradeRecord)))
				{
					continue;
				}
				if (r instanceof TransactionRecord && gone.contains(((TransactionRecord) r).getId()))
				{
					continue;
				}
				facts.add(o);
				String ref = named.isEmpty() ? null : r instanceof FillRecord ? ((FillRecord) r).ref()
					: r instanceof MovementRecord ? ((MovementRecord) r).ref() : null;
				if (ref != null && named.containsKey(ref))
				{
					named.put(ref, o);
				}
			}
			facts.addAll(again);
			resultsAfterTheirUnits();
			facts.sort(ComponentBuilder::compareFacts);
			for (JournalLine o : choiceLines.values())
			{
				LedgerRecord r = o.line.getRecord();
				long at = Edits.appliedAt(r, o.line.getArrivedAt()), own = Edits.changedAt(r), then = own > 0 ? Math.min(own, at) : at;
				if (r instanceof DecisionRecord)
				{
					List<String> refs = new ArrayList<>(((DecisionRecord) r).getRefs());
					refs.add(((DecisionRecord) r).getRef());
					for (String x : refs)
					{
						JournalLine f = named.get(x);
						if (f != null)
						{
							at = Math.max(at, f.line.getArrivedAt());
							then = Math.max(then, ownKey(f.line.getRecord()).time);
						}
					}
				}
				choices.add(new ChoiceLine(o, at, then));
			}
			choices.sort(Comparator.<ChoiceLine>comparingLong(x -> x.at).thenComparing((x, y) -> compare(x.line, y.line)));
		}

		/**
		 * A recipe flip of 1.x ended with one of its trades, and that is back. Nothing here could make it again: no answer says what was made
		 * of what. So it is made as 1.x had it, under an id every PC gives it: a line that ended stays so, on the site too. The same for
		 * stock the upgrade closed: it wasn't there any more. From then on it goes like a result of the engine ({@link
		 * TransactionRecord#isMadeAgain}): the account's writer journals it, behind the void of what had its units meanwhile.
		 */
		private void backAgain(List<JournalLine> lines, java.util.function.Function<String, Long> frozenBefore)
		{
			Map<String, JournalLine> ended = new LinkedHashMap<>();
			Set<String> known = new HashSet<>();
			Map<String, List<long[]>> used = new HashMap<>();
			for (JournalLine o : lines)
			{
				if (!ItemTags.isLegacy(o.line.getRecord()))
				{
					continue;
				}
				TransactionRecord x = (TransactionRecord) o.line.getRecord();
				known.add(ownId(x));
				if (!gone.contains(x.getId()))
				{
					legs(x).forEach(l -> used.computeIfAbsent(l.getRef(), k -> new ArrayList<>()).add(new long[]{l.getFrom(), l.getTo()}));
				}
				else if (x.getType() != TxKind.FLIP && !hasADeletedTrade(x) && hasATradeBroughtBack(x, frozenBefore.apply(x.getAccount() == null ? o.account : x.getAccount())))
				{
					ended.put(x.getId(), o);
				}
			}
			for (JournalLine o : ended.values())
			{
				TransactionRecord x = (TransactionRecord) o.line.getRecord();
				String id = TransactionRecord.MADE_AGAIN + java.util.UUID.nameUUIDFromBytes((ownId(x) + "|again").getBytes(java.nio.charset.StandardCharsets.UTF_8));
				// (it was made before, or another result has its units since)
				if (known.add(id) && legs(x).noneMatch(l -> used.getOrDefault(l.getRef(), Collections.emptyList()).stream()
					.anyMatch(u -> u[0] < l.getTo() && l.getFrom() < u[1])))
				{
					again.add(new JournalLine(o.account, o.order, new StoredRecord(o.line.getPosition(), o.line.getArrivedAt(), o.line.getItems(),
						x.toBuilder().id(id).build())));
				}
			}
		}

		/** Without the suffix of a copy that keeps its numbers only, or that was moved to other units (LedgerSync): that is it, too. */
		private static String ownId(TransactionRecord x)
		{
			return x.getId().endsWith(".n") || x.getId().endsWith(".m") ? x.getId().substring(0, x.getId().length() - 2) : x.getId();
		}

		private static java.util.stream.Stream<com.flippingutilities.v2.model.Leg> legs(TransactionRecord x)
		{
			return java.util.stream.Stream.concat(x.getInputs().stream(), x.getOutputs().stream());
		}

		private boolean hasATradeBroughtBack(TransactionRecord x, Long frozenBefore)
		{
			return frozenBefore != null && legs(x).map(l -> Refs.isFill(l.getRef()) ? trades.get(Refs.id(l.getRef())) : null)
				.anyMatch(t -> t != null && KeptSales.broughtBack((TradeRecord) t.line.getRecord(), frozenBefore));
		}

		private boolean hasADeletedTrade(TransactionRecord x)
		{
			for (List<com.flippingutilities.v2.model.Leg> legs : java.util.Arrays.asList(x.getInputs(), x.getOutputs()))
			{
				for (com.flippingutilities.v2.model.Leg l : legs)
				{
					JournalLine t = Refs.isFill(l.getRef()) ? trades.get(Refs.id(l.getRef())) : null;
					if (t != null && (((TradeRecord) t.line.getRecord()).isDeleted() || ((TradeRecord) t.line.getRecord()).isExcluded()))
					{
						return true;
					}
				}
			}
			return false;
		}

		/** A result of 1.x can come before a fill it names: another PC's upgrade had that one later. It waits for the last of them. */
		private void resultsAfterTheirUnits()
		{
			Map<String, Long> arrived = new HashMap<>();
			for (JournalLine o : facts)
			{
				if (o.line.getRecord() instanceof TransactionRecord)
				{
					TransactionRecord x = (TransactionRecord) o.line.getRecord();
					x.getInputs().forEach(l -> arrived.put(l.getRef(), Long.MIN_VALUE));
					x.getOutputs().forEach(l -> arrived.put(l.getRef(), Long.MIN_VALUE));
				}
			}
			if (arrived.isEmpty())
			{
				return;
			}
			for (JournalLine o : facts)
			{
				LedgerRecord r = o.line.getRecord();
				String ref = r instanceof FillRecord ? ((FillRecord) r).ref() : r instanceof MovementRecord ? ((MovementRecord) r).ref() : null;
				if (ref != null)
				{
					arrived.computeIfPresent(ref, (k, at) -> Math.max(at, o.line.getArrivedAt()));
				}
			}
			facts.replaceAll(o ->
			{
				if (!(o.line.getRecord() instanceof TransactionRecord))
				{
					return o;
				}
				TransactionRecord x = (TransactionRecord) o.line.getRecord();
				long at = java.util.stream.Stream.concat(x.getInputs().stream(), x.getOutputs().stream()).mapToLong(l -> arrived.get(l.getRef()))
					.max().orElse(Long.MIN_VALUE);
				return at <= o.line.getArrivedAt() ? o : new JournalLine(o.account, o.order, new StoredRecord(o.line.getPosition(), at, o.line.getItems(), x));
			});
		}

		/** The upgrade's answers that the player's own choices replace ({@link Edits#yields}). */
		Set<LedgerRecord> yielding()
		{
			Map<String, List<LedgerRecord>> own = new HashMap<>();
			boolean any = false;
			for (ChoiceLine c : choices)
			{
				LedgerRecord r = c.line.line.getRecord();
				if (r instanceof DecisionRecord && ((DecisionRecord) r).getRef() != null)
				{
					any |= ((DecisionRecord) r).getOrigin() == Origin.MIGRATION;
					own.computeIfAbsent(((DecisionRecord) r).getRef(), k -> new ArrayList<>()).add(r);
				}
			}
			Set<LedgerRecord> out = Collections.newSetFromMap(new IdentityHashMap<>());
			for (List<LedgerRecord> of : any ? own.values() : Collections.<List<LedgerRecord>>emptyList())
			{
				for (LedgerRecord r : of)
				{
					if (of.stream().anyMatch(x -> Edits.yields(r, x)))
					{
						out.add(r);
					}
				}
			}
			return out;
		}

		/** Which of two versions counts ({@code b} is the later line). Of the same one, the line that was there first. */
		private static JournalLine later(JournalLine a, JournalLine b)
		{
			int c = Long.compare(Edits.changedAt(a.line.getRecord()), Edits.changedAt(b.line.getRecord()));
			return c > 0 || (c == 0 && a.line.getRecord().equals(b.line.getRecord())) ? a : b;
		}

		private static int compare(JournalLine a, JournalLine b)
		{
			return Edits.compare(a.line.getRecord(), a.line.getArrivedAt(), Edits.idOf(a.line.getRecord()), b.line.getRecord(), b.line.getArrivedAt(),
				Edits.idOf(b.line.getRecord()));
		}
	}

	/** What a component has before a command: its results, and the lots they made. */
	private static final class Had
	{
		final Map<String, TransactionRecord> results = new LinkedHashMap<>();
		final Map<String, MovementRecord> lots = new HashMap<>();
		/** {@link Comp#lotArrives} goes on from there. */
		Map<String, Long> lotArrivals;
	}

	/**
	 * Replays gathered lines into a fresh ledger. Static: it reads no engine state, so it runs on any thread (settle
	 * batches and W4 bulk answers replay off the ledger thread, {@link LedgerEngine#prepare}). {@code skipped[0]} counts the choices
	 * that no longer apply.
	 */
	static Comp replay(Gathered g, LedgerEngine.Options opt, long[] skipped)
	{
		return replay(g, null, opt, skipped);
	}

	/** @param had what the results are compared with, or null: with those of the lines */
	private static Comp replay(Gathered g, Had had, LedgerEngine.Options opt, long[] skipped)
	{
		long t1 = System.nanoTime();
		Set<String> accts = g.accounts;
		Set<Integer> items = g.items;
		List<JournalLine> lines = withoutGivenBack(g.lines, accts);
		Ledger l = EngineState.newLedger(opt);
		for (GroupRecord gr : g.groups)
		{
			l.restoreChoice(gr, 0);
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
				l.restoreChoice(r, o.line.getArrivedAt());
			}
		}
		Map<String, TransactionRecord> stored = had != null ? had.results : new LinkedHashMap<>();
		Map<String, StoredRecord> lotLines = new HashMap<>();
		// legacy results claim their units before anything is replayed: a group member's sale replayed earlier in
		// arrival order must not take units v1 already used (review L1)
		LastVersions v = new LastVersions(lines, l.state::freezeOf);
		List<JournalLine> legacy = new ArrayList<>();
		for (JournalLine o : lines)
		{
			LedgerRecord r = o.line.getRecord();
			if (ItemTags.isLegacy(r) && !ItemTags.legless((TransactionRecord) r) && !v.gone.contains(((TransactionRecord) r).getId()))
			{
				legacy.add(o);
			}
		}
		legacy.addAll(v.again);
		KeptSales old = new KeptSales(l.state::freezeOf);
		v.trades.values().forEach(o -> old.add(o.account, o.line.getRecord()));
		for (JournalLine o : lines)
		{
			LedgerRecord r = o.line.getRecord();
			if (r instanceof FillRecord)
			{
				old.add(o.account, r);
			}
			else if (ItemTags.isLegacy(r) && v.gone.contains(((TransactionRecord) r).getId()))
			{
				old.ended((TransactionRecord) r);
			}
			else if (ItemTags.isLegacy(r))
			{
				old.stands((TransactionRecord) r);
			}
		}
		l.state.lostPurchase = old.lost();
		legacy.sort(ComponentBuilder::compareFacts);
		l.claimLegacy(legacy.stream().map(o -> LedgerEngine.withAccount((TransactionRecord) o.line.getRecord(), o.account)).collect(Collectors.toList()));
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
		for (JournalLine o : lines)
		{
			LedgerRecord r = o.line.getRecord();
			if (had != null)
			{
				break;
			}
			if (r instanceof TransactionRecord && !voided.contains(((TransactionRecord) r).getId()))
			{
				stored.put(((TransactionRecord) r).getId(), (TransactionRecord) r);
			}
			else if (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() == Origin.ENGINE)
			{
				lotLines.merge(((MovementRecord) r).getId(), o.line, (x, y) -> newerLot(x, y) ? y : x);
			}
		}
		for (JournalLine o : v.trades.values())
		{
			applyFact(l, o, skipped);
		}
		// consecutive choices of one account are applied together: they share recalculations, as the command that made them did
		List<LedgerRecord> run = new ArrayList<>();
		String runAccount = null;
		long runAt = 0, runFrom = 0;
		Map<LedgerRecord, Refused> waiting = new LinkedHashMap<>();
		Set<LedgerRecord> yielding = v.yielding();
		long lastAt = Long.MIN_VALUE;
		int next = 0;
		for (ChoiceLine c : v.choices)
		{
			LedgerRecord r = c.line.line.getRecord();
			if (yielding.contains(r))
			{
				continue;
			}
			boolean facts = next < v.facts.size() && c.after(v.facts.get(next));
			// (the parts of one answer share their recipe's batches; an answer given later for another part doesn't)
			if (!run.isEmpty() && (facts || !(r instanceof DecisionRecord) || !c.line.account.equals(runAccount)
				|| (((DecisionRecord) r).getOp() == DecisionOp.RECIPE && c.at != runFrom)))
			{
				applyRun(l, v, runAccount, run, runAt, waiting);
			}
			for (; next < v.facts.size() && c.after(v.facts.get(next)); next++)
			{
				applyFact(l, v, v.facts.get(next), waiting, skipped);
			}
			l.arrives(Edits.idOf(r), c.line.line.getArrivedAt());
			if (r instanceof DecisionRecord)
			{
				runFrom = run.isEmpty() ? c.at : runFrom;
				run.add(r);
				runAccount = c.line.account;
				runAt = c.at;
			}
			else
			{
				try
				{
					l.apply(c.line.account, r, c.at);
				}
				catch (LedgerException e)
				{
					waiting.put(r, new Refused(c.line.account, c.at, e));
				}
				tryAgain(l, v, waiting, c.at);
			}
			lastAt = c.at;
		}
		applyRun(l, v, runAccount, run, runAt, waiting);
		for (; next < v.facts.size(); next++)
		{
			applyFact(l, v, v.facts.get(next), waiting, skipped);
			lastAt = Math.max(lastAt, v.facts.get(next).line.getArrivedAt());
		}
		skipped[0] += waiting.size();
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
		Map<String, MovementRecord> storedLots = had != null ? had.lots : new HashMap<>();
		Map<String, Long> lotArrivals = had != null ? had.lotArrivals : new HashMap<>();
		lotLines.forEach((id, s) ->
		{
			storedLots.put(id, (MovementRecord) s.getRecord());
			lotArrivals.put(id, s.getArrivedAt());
		});
		Comp c = new Comp(l, accts, items, rec, stored, orphanItems, lotsToWrite(l, new HashMap<>(storedLots)), storedLots, lotArrivals, g.loadMicros,
			(System.nanoTime() - t1) / 1000);
		c.lastAt = lastAt;
		c.gone = v.gone;
		if (!v.facts.isEmpty())
		{
			c.lastFact = v.facts.get(v.facts.size() - 1).line.getRecord();
			c.lastFactArrived = v.facts.get(v.facts.size() - 1).line.getArrivedAt();
		}
		waiting.forEach((r, why) ->
		{
			int[] its = v.choiceLines.get(Edits.idOf(r)).line.getItems();
			c.waiting.put(Edits.idOf(r), new EngineState.NotApplied(item(r).orElse(its.length > 0 ? its[0] : 0), why.at));
			c.refused.put(Edits.idOf(r), why.message);
		});
		c.choices = v.choiceLines.keySet();
		for (JournalLine o : v.choiceLines.values())
		{
			c.noteChoice(o.line.getRecord(), o.line.getArrivedAt());
		}
		return c;
	}

	/** One of {@link LastVersions#facts}. What came late can make a choice possible. */
	private static void applyFact(Ledger l, LastVersions v, JournalLine o, Map<LedgerRecord, Refused> waiting, long[] skipped)
	{
		LedgerRecord r = o.line.getRecord();
		boolean late = !waiting.isEmpty() && (r instanceof FillRecord || r instanceof MovementRecord)
			&& (l.needsRecalculation(o.account, r) || waiting.values().stream().anyMatch(w -> comesLate(r, w.at)));
		applyFact(l, o, skipped);
		if (late)
		{
			tryAgain(l, v, waiting, o.line.getArrivedAt());
		}
	}

	/** Whether what comes in now is from before a choice was made: the choice may be able to apply with it. */
	static boolean comesLate(LedgerRecord fact, long choiceAt)
	{
		return ownKey(fact).time <= choiceAt;
	}

	/**
	 * A choice that couldn't apply when it was made may be able to now: what was in its way is gone, or what it names is made again. It
	 * applies right there, and not after everything: a sale that comes later would take its units then, but only in a recalculation.
	 */
	private static void tryAgain(Ledger l, LastVersions v, Map<LedgerRecord, Refused> waiting, long at)
	{
		for (boolean any = !waiting.isEmpty(); any; )
		{
			any = false;
			for (Map.Entry<LedgerRecord, Refused> w : new ArrayList<>(waiting.entrySet()))
			{
				if (!l.worthTrying(Edits.idOf(w.getKey())))
				{
					continue;
				}
				try
				{
					l.arrives(Edits.idOf(w.getKey()), v.choiceLines.get(Edits.idOf(w.getKey())).line.getArrivedAt());
					l.apply(w.getValue().account, w.getKey(), at);
					waiting.remove(w.getKey());
					any = !waiting.isEmpty();
				}
				catch (LedgerException e)
				{
					waiting.put(w.getKey(), new Refused(w.getValue().account, w.getValue().at, e));
				}
			}
		}
	}

	/** A result of 1.x can be refused, when another PC's upgrade had one for the same units: it is left out, and the rest goes on. */
	private static void applyFact(Ledger l, JournalLine o, long[] skipped)
	{
		try
		{
			l.apply(o.account, o.line.getRecord(), o.line.getArrivedAt());
		}
		catch (LedgerException e)
		{
			// refused before it changed anything (Ledger.apply guarantees it)
			skipped[0]++;
			log.debug("line of {} left out: {}", o.line.getArrivedAt(), e.getMessage());
		}
	}

	/** A choice that can't apply yet: whose it is, when it was made, and why. */
	private static final class Refused
	{
		final String account;
		final long at;
		final String message;

		Refused(String account, long at, LedgerException e)
		{
			this.account = account;
			this.at = at;
			this.message = e.getMessage();
		}
	}

	/** The item a choice is about, when it says so. A recipe is about what was sold, not about its parts. */
	private static java.util.OptionalInt item(LedgerRecord r)
	{
		Integer own = r instanceof PolicyRecord ? ((PolicyRecord) r).getItemId() : ((DecisionRecord) r).getItemId();
		if (own == null && r instanceof DecisionRecord && ((DecisionRecord) r).getTree() != null)
		{
			own = ((DecisionRecord) r).getTree().getItemId();
		}
		return own == null ? java.util.OptionalInt.empty() : java.util.OptionalInt.of(own);
	}

	/** What a command did to a component: the ledger that has it, what it derived, and the items of what it voided. */
	static final class Applied
	{
		final Comp c;
		final List<LedgerRecord> out;
		final Map<String, int[]> voided;
		final State after;

		private Applied(Comp c, List<LedgerRecord> out, Map<String, int[]> voided)
		{
			this.c = c;
			this.out = out;
			this.voided = voided;
			this.after = State.of(c.l);
		}
	}

	/**
	 * Whether these records come last in a replay of the component with them: then applying them to it is that replay. An undo, a choice
	 * made again or one edited before another PC's (its clock is ahead) isn't, nor is anything while a choice waits to apply.
	 */
	static boolean next(Comp c, List<JournalLine> lines, List<? extends LedgerRecord> rs, long at)
	{
		if (!c.waiting.isEmpty() || at < c.lastAt)
		{
			return false;
		}
		if (c.lastChoice != null && Edits.appliedAt(c.lastChoice, c.lastChoiceArrived) >= at && rs.stream().anyMatch(r -> !(r instanceof DecisionRecord)))
		{
			return false; // what arrives at the moment of a choice can go before it
		}
		Set<String> ids = new HashSet<>();
		LedgerRecord last = c.lastChoice;
		long lastArrived = c.lastChoiceArrived;
		for (LedgerRecord r : rs)
		{
			if ((r instanceof DecisionRecord || r instanceof PolicyRecord) && !Edits.neutral(r))
			{
				if (Edits.appliedAt(r, at) < c.lastAt || (last != null && Edits.compare(last, lastArrived, Edits.idOf(last), r, at, Edits.idOf(r)) >= 0))
				{
					return false;
				}
				last = r;
				lastArrived = at;
			}
			ids.add(r instanceof TradeRecord ? ((TradeRecord) r).getId()
				: r instanceof FillRecord ? ((FillRecord) r).ref() : Edits.idOf(r));
			if ((r instanceof FillRecord || r instanceof MovementRecord) && c.lastFact != null && compareFacts(c.lastFact, c.lastFactArrived, r, at) > 0)
			{
				return false;
			}
			if (r instanceof MovementRecord)
			{
				ids.add(((MovementRecord) r).ref());
			}
		}
		for (JournalLine o : lines)
		{
			LedgerRecord r = o.line.getRecord();
			if (r instanceof TradeRecord ? ids.contains(((TradeRecord) r).getId()) : ids.contains(Edits.idOf(r)))
			{
				return false;
			}
			if (r instanceof DecisionRecord && (ids.contains(((DecisionRecord) r).getRef()) || !Collections.disjoint(((DecisionRecord) r).getRefs(), ids)))
			{
				return false; // made for a trade that wasn't here yet
			}
			if (r instanceof DecisionRecord && rs.stream().anyMatch(x -> Edits.yields(r, x) || Edits.yields(x, r)))
			{
				return false;
			}
		}
		return true;
	}

	/**
	 * Applies a command's records to a component. When they aren't simply {@link #next}, the component is replayed with them, so that it
	 * gets what every other PC and every later recalculation get. Refused ones throw {@link LedgerException} either way.
	 *
	 * @param lines the component's lines, with those of a command before this one that aren't journaled yet
	 */
	static Applied apply(Comp c, List<JournalLine> lines, String account, List<? extends LedgerRecord> rs, long at,
		LedgerEngine.Options opt)
	{
		boolean next = next(c, lines, rs, at);
		Had had = new Had();
		if (!next)
		{
			c.l.activeTxs().forEach(t -> had.results.put(t.id, t.toRecord()));
			had.lots.putAll(c.writtenLots);
			had.lotArrivals = c.lotArrivals;
		}
		List<LedgerRecord> out = c.l.applyAll(account, rs, at, null);
		if (next)
		{
			c.lastAt = at;
			for (LedgerRecord r : out)
			{
				if (r instanceof MovementRecord)
				{
					c.writtenLots.put(((MovementRecord) r).getId(), (MovementRecord) r);
				}
			}
			for (LedgerRecord r : rs)
			{
				c.noteChoice(r, at);
				if (r instanceof FillRecord || r instanceof MovementRecord)
				{
					c.lastFact = r;
					c.lastFactArrived = at;
				}
			}
			return new Applied(c, out, ItemTags.voidedItems(c.l));
		}
		List<JournalLine> all = new ArrayList<>(lines);
		all.addAll(linesOf(account, new ArrayList<>(new TreeSet<>(c.accounts)).indexOf(account), rs, at));
		all.sort(BY_ARRIVAL);
		Comp with = replay(new Gathered(c.accounts, c.items, all, new ArrayList<>(c.l.groups().values()), c.loadMicros), had, opt, new long[1]);
		String why = c.l.state.cmdWhy, by = c.l.state.cmdBy;
		List<LedgerRecord> made = new ArrayList<>();
		for (String id : with.rec.orphanIds)
		{
			if (!ItemTags.isLegacy(had.results.get(id)) || had.results.get(id).isMadeAgain() || with.gone.contains(id))
			{
				made.add(VoidRecord.builder().transactionId(id).at(at).reason(why).by(by).build());
			}
		}
		with.lots.forEach(m -> made.add(CHANGED.equals(m.getModifiedAt()) ? m.toBuilder().modifiedAt(at).build() : m));
		made.addAll(with.rec.missing);
		return new Applied(with, made, new HashMap<>());
	}

	/** A command's records as lines after all others of their arrival. */
	static List<JournalLine> linesOf(String account, int order, List<? extends LedgerRecord> rs, long at)
	{
		List<JournalLine> out = new ArrayList<>();
		for (LedgerRecord r : rs)
		{
			out.add(new JournalLine(account, order, new StoredRecord(Long.MAX_VALUE - rs.size() + out.size(), at, new int[0], r)));
		}
		return out;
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
		Map<String, Map<String, TradeRecord>> marked = new HashMap<>(); // trade -> account -> with its last marks
		for (JournalLine o : lines)
		{
			if (o.line.getRecord() instanceof TradeRecord)
			{
				TradeRecord t = (TradeRecord) o.line.getRecord();
				marked.computeIfAbsent(t.getId(), k -> new HashMap<>()).merge(o.account, t, Edits::latest);
			}
		}
		Map<String, Map<String, Boolean>> givenBack = new HashMap<>();
		marked.forEach((id, by) -> by.forEach((account, t) -> givenBack.computeIfAbsent(id, k -> new HashMap<>()).put(account, t.isGivenBack())));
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
	private static List<MovementRecord> lotsToWrite(Ledger l, Map<String, MovementRecord> storedLots)
	{
		List<MovementRecord> out = new ArrayList<>();
		for (MovementRecord m : l.engineMovements())
		{
			MovementRecord was = storedLots.remove(m.getId());
			if (was == null)
			{
				out.add(m);
			}
			else if (was.isDeleted() || !Reconciler.sameEncoding(m, was.toBuilder().modifiedAt(m.getModifiedAt()).build()))
			{
				out.add(m.toBuilder().modifiedAt(CHANGED).build());
			}
		}
		for (MovementRecord was : storedLots.values())
		{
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

	/**
	 * A run of choices replayed together. One that can't apply changes nothing, as on its own, and waits. While one waits the others go one
	 * by one: each of them can make it possible, and it mustn't matter then which ones come after.
	 */
	private static void applyRun(Ledger l, LastVersions v, String account, List<LedgerRecord> run, long at, Map<LedgerRecord, Refused> waiting)
	{
		for (int i = 0; i < run.size(); )
		{
			if (waiting.isEmpty())
			{
				LedgerRecord[] stopped = {null};
				try
				{
					l.applyAll(account, run.subList(i, run.size()), at, (r, e) ->
					{
						stopped[0] = r;
						throw e;
					});
					break;
				}
				catch (LedgerException e)
				{
					if (stopped[0] == null)
					{
						throw e;
					}
					// (the ledger's copy of it can differ: it fills in the account)
					while (!Edits.idOf(run.get(i)).equals(Edits.idOf(stopped[0])))
					{
						i++;
					}
					waiting.put(run.get(i++), new Refused(account, at, e));
					log.debug("choice doesn't apply yet: {}", e.getMessage());
				}
				continue;
			}
			LedgerRecord r = run.get(i++);
			try
			{
				l.apply(account, r, at);
				tryAgain(l, v, waiting, at);
			}
			catch (LedgerException e)
			{
				waiting.put(r, new Refused(account, at, e));
			}
		}
		run.clear();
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
			boolean deleted = c.gone.contains(id);
			if (x != null && ItemTags.isLegacy(x) && !x.isMadeAgain() && !deleted)
			{
				// frozen v1 results are never voided by a repair (review L1): kept, and reported
				state.stats.keptLegacy++;
				log.warn("ledger repair: legacy result {} is no longer derived; kept as journaled", id);
				continue;
			}
			String a = x != null && x.getAccount() != null ? x.getAccount() : c.accounts.iterator().next();
			// (the trades it was made of can be gone with their account: a void without an item is missing in the item's history)
			byAccount.computeIfAbsent(a, k -> new ArrayList<>()).add(StoredRecord.of(now, ItemTags.itemsOf(x, c.l, null, c.orphanItems.get(id)),
				VoidRecord.builder().transactionId(id).at(now).reason(deleted ? "delete" : "repair").build()));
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
				state.hot.restoreChoice(t, 0);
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
		state.notApplied.keySet().removeAll(c.choices);
		state.notApplied.putAll(c.waiting);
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
	void restoreChoices(List<? extends LedgerRecord> rs, long at)
	{
		for (LedgerRecord x : rs)
		{
			if (x instanceof DecisionRecord || x instanceof PolicyRecord || x instanceof TradeRecord
				|| (x instanceof MovementRecord && ((MovementRecord) x).getOrigin() != Origin.ENGINE))
			{
				state.hot.restoreChoice(x, at);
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
			lines.add(StoredRecord.of(o instanceof MovementRecord ? c.lotArrives(((MovementRecord) o).getId(), at) : at, ItemTags.itemsOf(o, c.l, voided), o));
		}
		return lines;
	}
}
