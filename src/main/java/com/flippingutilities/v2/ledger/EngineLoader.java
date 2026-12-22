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

	EngineLoader(EngineState state, ComponentGraph graph, ComponentBuilder builder, Journal journal,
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
			return openReadable();
		}
		finally
		{
			if (mine)
			{
				journal.earlyVoids = null;
			}
		}
	}

	/**
	 * Opens every account whose journal can be read. One that can't (a file another program locked, a damaged disk) is left
	 * out with the accounts it shares books with, and the others open: {@link LedgerEngine#unreadable} names them. Nothing
	 * may be derived or journaled for an account that was only read in part.
	 */
	private LedgerSnapshot openReadable() throws IOException
	{
		Set<String> left = new TreeSet<>();
		while (true)
		{
			try
			{
				LedgerSnapshot s = doOpenAccounts(left);
				state.unreadable = Collections.unmodifiableSet(left);
				return s;
			}
			catch (IOException | RuntimeException e)
			{
				Set<String> more = unreadableAccounts();
				more.removeAll(left);
				if (more.isEmpty())
				{
					throw e; // every journal reads: the failure is something else
				}
				log.error("the history of {} can't be read; the other accounts open without it", more, e);
				Set<String> shared = graph.cluster(more);
				left.addAll(more);
				left.addAll(shared);
			}
		}
	}

	/** The accounts whose journal doesn't read from start to end (only asked after an open failed). */
	private Set<String> unreadableAccounts() throws IOException
	{
		Set<String> out = new TreeSet<>();
		for (String a : state.store.accounts())
		{
			try
			{
				state.store.loadDerived(a);
				state.store.loadAll(a, s -> { });
			}
			catch (IOException | RuntimeException e)
			{
				out.add(a);
			}
		}
		return out;
	}

	/** @param left accounts that aren't opened */
	private LedgerSnapshot doOpenAccounts(Set<String> left) throws IOException
	{
		publisher.invalidatePositions();
		state.hot = state.newLedger();
		state.index = new IndexMath.Acc();
		state.choices.clear();
		state.tying.clear();
		state.choicesByItem.clear();
		state.itemless.clear();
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
				state.hot.restoreChoice(s.getRecord());
			}
		});
		state.accounts.addAll(state.store.accounts());
		state.accounts.removeAll(left);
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
			todo.removeAll(left);
			for (String a : todo)
			{
				if (!state.accounts.contains(a))
				{
					state.accounts.add(a);
				}
			}
		}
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

	void openAccount(String a, YearMonth hotMonth, Set<String> rebuild, Map<String, Set<Integer>> refresh)
		throws IOException
	{
		Optional<DerivedState> od = state.store.loadDerived(a);
		if (!od.isPresent() || od.get().getEngineVersion() != LedgerEngine.ENGINE_VERSION)
		{
			rebuild.add(a);
			return;
		}
		DerivedState d = od.get();
		try
		{
			state.hot.seedLots(d.getLots());
			for (int[] t : EngineStateCodec.seed(state.hot, d.getEngineState()))
			{
				graph.addTie(t);
			}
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
			LedgerRecord r = s.getRecord();
			boolean isTail = s.getPosition() > d.getPosition();
			if (r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof AccountRecord)
			{
				graph.addChoice(new EngineState.Held(a, s));
				state.hot.restoreChoice(r);
			}
			else if (r instanceof TradeRecord || (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE))
			{
				state.hot.restoreChoice(r);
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
			if (state.settle != null && state.settling.contains(a))
			{
				continue; // half rebuilt: saved once its settle ends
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
				.engineState(EngineStateCodec.encode(state.hot, keys, a, graph.ties)).build();
			state.store.saveDerived(a, d);
			state.dirty.remove(a);
		}
	}

	void doFollow(String a, List<StoredRecord> lines) throws IOException
	{
		settler.settledAll();
		if (!state.accounts.contains(a))
		{
			// an account the writer just created (an upgrade): read it whole
			state.accounts.add(a);
			try
			{
				rebuilds.rebuildCluster(graph.cluster(Collections.singleton(a)));
			}
			catch (IOException | RuntimeException e)
			{
				state.accounts.remove(a); // still unknown: the next try reads it whole too, instead of showing it empty
				throw e;
			}
			return;
		}
		Set<Integer> tail = new TreeSet<>();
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
				state.hot.restoreChoice(r);
				// account records (freeze cutover) and choices on no item concern the whole account
				wide |= r instanceof AccountRecord || s.getItems().length == 0;
			}
			else if (r instanceof TradeRecord || (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE))
			{
				state.hot.restoreChoice(r);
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
}
