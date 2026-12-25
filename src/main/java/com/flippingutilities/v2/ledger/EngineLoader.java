package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.ledger.ComponentBuilder.Comp;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.UnknownRecord;
import java.io.IOException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import lombok.extern.slf4j.Slf4j;

/**
 * The engine's state on disk: opening (seeding each account from its saved derived state and the journal tail past
 * it, or rebuilding it), flushing (saving the derived state of the dirty accounts) and following the lines another PC
 * journaled (sync v2 follower).
 */
// logs under the engine's name, as before the split
@Slf4j(topic = "com.flippingutilities.v2.ledger.LedgerEngine")
final class EngineLoader
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final EngineState state;
	private final ComponentGraph graph;
	private final ComponentBuilder builder;
	private final Journal journal;
	private final SnapshotPublisher publisher;
	private final Rebuilds rebuilds;
	private final RemoteSettler settler;
	private final SyncRoles sync;

	EngineLoader(EngineState state, ComponentGraph graph, ComponentBuilder builder, Journal journal,
		SnapshotPublisher publisher, Rebuilds rebuilds, RemoteSettler settler, SyncRoles sync)
	{
		this.state = state;
		this.graph = graph;
		this.builder = builder;
		this.journal = journal;
		this.publisher = publisher;
		this.rebuilds = rebuilds;
		this.settler = settler;
		this.sync = sync;
	}

	LedgerSnapshot doOpen() throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		settler.settledAll();
		journal.followVoids.clear(); // an open reads every journal
		boolean mine = journal.earlyVoids == null;
		if (mine)
		{
			journal.earlyVoids = new HashSet<>();
		}
		try
		{
			return doOpenAccounts();
		}
		finally
		{
			if (mine)
			{
				journal.earlyVoids = null;
			}
		}
	}

	private LedgerSnapshot doOpenAccounts() throws IOException
	{
		savedWith.clear();
		publisher.invalidatePositions();
		state.hot = state.newLedger();
		state.index = new IndexMath.Acc();
		state.choices.clear();
		state.tying.clear();
		state.choicesByItem.clear();
		state.itemless.clear();
		state.latestChoices.clear();
		state.dropAnswers();
		state.hotTx.clear();
		state.hotSorted = null;
		state.hotItem.clear();
		state.hotByItem.clear();
		state.lastPosition.clear();
		state.dirty.clear();
		state.accounts.clear();
		long now = state.now();
		state.sessionStart = now;
		YearMonth hotMonth = YearMonth.from(Instant.ofEpochMilli(now).atOffset(ZoneOffset.UTC)).minusMonths(state.opt.getHotMonths() - 1);
		state.hotStart = hotMonth.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
		graph.groupedOnce.clear();
		state.store.loadProfile(s -> {
			if (s.getRecord() instanceof GroupRecord)
			{
				graph.noteGroup((GroupRecord) s.getRecord());
				state.hot.restoreChoice(s.getRecord(), s.getArrivedAt());
			}
		});
		state.accounts.addAll(state.store.accounts());
		Set<String> rebuild = new LinkedHashSet<>();
		Map<String, Set<Integer>> refresh = new LinkedHashMap<>();
		Set<String> opened = new LinkedHashSet<>();
		List<String> todo = new ArrayList<>(state.accounts);
		while (!todo.isEmpty())
		{
			for (String a : todo)
			{
				if (opened.add(a))
				{
					openAccount(a, hotMonth, rebuild, refresh);
				}
			}
			// accounts without a journal of their own (a transfer's target, a group member) still have derived state
			todo = new ArrayList<>(graph.cluster(opened));
			todo.removeAll(opened);
			for (String a : todo)
			{
				if (!state.accounts.contains(a))
				{
					state.accounts.add(a);
				}
			}
		}
		// deleted or brought back since the figures were saved, by a client that didn't get to calculate them again, or by the writer
		// while this one follows
		savedWith.forEach((a, with) ->
		{
			if (!with.equals(linkedWith(a)))
			{
				rebuild.add(a);
			}
		});
		if (!rebuild.isEmpty())
		{
			rebuilds.rebuildCluster(graph.cluster(rebuild));
		}
		for (Map.Entry<String, Set<Integer>> e : refresh.entrySet())
		{
			if (!rebuild.contains(e.getKey()))
			{
				Set<String> accts = graph.cluster(Collections.singleton(e.getKey()));
				for (Set<Integer> comp : graph.components(accts, e.getValue()))
				{
					Comp c = builder.buildComponent(accts, comp);
					builder.repair(c);
					builder.reseed(c);
				}
				state.dirty.add(e.getKey());
			}
		}
		return publisher.publish();
	}

	/** The linked accounts that were here when each account's state was saved, while all are opened. */
	private final Map<String, Set<String>> savedWith = new LinkedHashMap<>();

	/** The other accounts here whose journals can have some of this one's results: its figures depend on them. */
	private Set<String> linkedWith(String a)
	{
		Set<String> out = graph.everLinked(Collections.singleton(a));
		out.remove(a);
		return out;
	}

	void openAccount(String a, YearMonth hotMonth, Set<String> rebuild, Map<String, Set<Integer>> refresh)
		throws IOException
	{
		if (!state.store.isHere(a))
		{
			// another account's choice names it (deleted, or on another PC): nothing of it is shown. When it comes, it is read with
			// the accounts it is linked with: units can have been moved to it (EngineCommands.doAppend, LedgerEngine.load)
			state.accounts.remove(a);
			return;
		}
		Optional<DerivedState> od = state.store.loadDerived(a);
		if (!od.isPresent() || od.get().getEngineVersion() != LedgerEngine.ENGINE_VERSION)
		{
			rebuild.add(a);
			return;
		}
		DerivedState d = od.get();
		SyncRoles.Waiting[] waits = {null};
		try
		{
			state.hot.seedLots(d.getLots());
			EngineStateCodec.Seeded seeded = EngineStateCodec.seed(state.hot, d.getEngineState());
			waits[0] = seeded.waits == null ? null : SyncRoles.Waiting.of(seeded.waits);
			state.notApplied.putAll(seeded.notApplied);
			for (int[] t : seeded.ties)
			{
				graph.addTie(t);
			}
			savedWith.put(a, seeded.linked);
		}
		catch (RuntimeException e)
		{
			log.warn("unreadable derived state, rebuilding", e);
			rebuild.add(a);
			return;
		}
		state.index.addRows(d.getIndex());
		long[] maxPos = {d.getPosition()};
		Set<Integer> tail = new HashSet<>();
		boolean[] wide = {false};
		state.store.loadHot(a, hotMonth, s -> {
			// converted and imported 1.x lines don't repeat the account: without it their trades would belong to nobody
			LedgerRecord r = LedgerEngine.withAccount(s, a).getRecord();
			boolean isTail = s.getPosition() > d.getPosition();
			if (r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof AccountRecord)
			{
				graph.addChoice(new EngineState.Held(a, s));
				state.hot.restoreChoice(r, s.getArrivedAt());
			}
			else if (r instanceof TradeRecord || (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE))
			{
				state.hot.restoreChoice(r, s.getArrivedAt());
			}
			journal.noteJournaled(r, s.getItems());
			if (isTail)
			{
				if (s.getItems().length == 0 && (r instanceof DecisionRecord || r instanceof PolicyRecord))
				{
					wide[0] = true;
				}
				for (int i : s.getItems())
				{
					tail.add(i);
				}
			}
			maxPos[0] = Math.max(maxPos[0], s.getPosition());
		});
		state.lastPosition.put(a, maxPos[0]);
		if (waits[0] != null)
		{
			// results held back for a writer before the restart
			if (sync.writes(a))
			{
				wide[0] |= waits[0].wide; // (sync is off now)
				tail.addAll(waits[0].items);
			}
			else
			{
				sync.restoreWaiting(a, waits[0]);
			}
		}
		if (wide[0])
		{
			rebuild.add(a);
		}
		else if (!tail.isEmpty())
		{
			refresh.put(a, tail);
		}
	}

	void doFlush() throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		if (state.readOnly)
		{
			// the writer client saves derived state; this one rebuilds its view from the journal on open
			state.dirty.clear();
			return;
		}
		// a group shares its books: a member's sale (journaled in the seller's account only) consumes another member's
		// lots, so every account of a dirty account's scope saves its lots again, or a fresh open seeds units sold since
		Set<String> scopes = new HashSet<>();
		for (String a : state.dirty)
		{
			scopes.add(state.hot.scopeFor(a));
		}
		for (String a : state.accounts)
		{
			if (scopes.contains(state.hot.scopeFor(a)))
			{
				state.dirty.add(a);
			}
		}
		for (String a : new ArrayList<>(state.dirty))
		{
			if (settler.isWaiting(a) || (state.settle != null && state.settling.contains(a)))
			{
				continue; // not taken in yet, or half rebuilt: saved once its settle ends
			}
			String scope = state.hot.scopeFor(a);
			Set<String> keys = new HashSet<>();
			for (Book b : state.hot.books().values())
			{
				if (b.scope.equals(scope))
				{
					keys.add(b.key());
				}
			}
			List<DerivedState.OpenLot> lots = new ArrayList<>();
			for (DerivedState.OpenLot l : state.hot.exportLots(keys))
			{
				if (l.getAccount().equals(a))
				{
					lots.add(l);
				}
			}
			DerivedState d = DerivedState.builder().engineVersion(LedgerEngine.ENGINE_VERSION)
				.position(state.lastPosition.getOrDefault(a, 0L)).savedAt(state.now()).lots(lots).index(state.index.build(a))
				.engineState(EngineStateCodec.encode(state.hot, keys, a, graph.ties, linkedWith(a), notApplied(a), sync.saveWaiting(a))).build();
			state.store.saveDerived(a, d);
			state.dirty.remove(a);
		}
	}

	/** @param changed items whose lines another client replaced ({@code JournalLedgerStore.replacedElsewhere}) */
	void doFollow(String a, List<StoredRecord> lines, Collection<Integer> changed) throws IOException
	{
		settler.settledAll();
		if (!state.accounts.contains(a))
		{
			// an account the writer just created (an upgrade): read it whole
			state.accounts.add(a);
			rebuilds.rebuildCluster(graph.cluster(Collections.singleton(a)));
			return;
		}
		Set<Integer> tail = new TreeSet<>(changed);
		publisher.bumpItems(changed);
		boolean wide = false;
		long maxPos = state.lastPosition.getOrDefault(a, 0L);
		Set<Long> held = null;
		for (StoredRecord s : lines)
		{
			LedgerRecord r = s.getRecord();
			if (r instanceof HeaderRecord || r instanceof UnknownRecord)
			{
				continue;
			}
			if (r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof AccountRecord)
			{
				if (held == null)
				{
					held = new HashSet<>();
					for (EngineState.Held h : state.choices)
					{
						if (h.account.equals(a))
						{
							held.add(h.line.getPosition());
						}
					}
				}
				// a group change followed first may have rebuilt the account from disk, this line included
				if (held.add(s.getPosition()))
				{
					graph.addChoice(new EngineState.Held(a, s));
				}
				state.hot.restoreChoice(r, s.getArrivedAt());
				// account records (freeze cutover) and choices on no item concern the whole account
				wide |= r instanceof AccountRecord || s.getItems().length == 0;
			}
			else if (r instanceof TradeRecord || (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE))
			{
				// a line of an imported 1.x order doesn't repeat its account
				state.hot.restoreChoice(LedgerEngine.withAccount(s, a).getRecord(), s.getArrivedAt());
			}
			graph.noteTie(r, s.getItems());
			journal.noteJournaled(r, s.getItems());
			publisher.bumpItems(s.getItems());
			for (int i : s.getItems())
			{
				tail.add(i);
			}
			maxPos = Math.max(maxPos, s.getPosition());
		}
		state.lastPosition.put(a, maxPos);
		Set<String> accts = graph.cluster(Collections.singleton(a));
		if (wide)
		{
			rebuilds.rebuildCluster(accts);
			return;
		}
		if (tail.isEmpty())
		{
			return;
		}
		for (Set<Integer> comp : graph.components(accts, tail))
		{
			Comp c = builder.buildComponent(accts, comp);
			builder.repair(c);
			builder.reseed(c);
		}
	}

	/** {@link EngineState#notApplied} of an account. */
	private Map<String, EngineState.NotApplied> notApplied(String account)
	{
		Map<String, EngineState.NotApplied> out = new java.util.TreeMap<>(state.notApplied);
		out.keySet().removeIf(id -> !state.latestChoices.containsKey(id) || !account.equals(state.latestChoices.get(id).account));
		return out;
	}
}
