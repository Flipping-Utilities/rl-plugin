package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.ledger.ComponentBuilder.Comp;
import com.flippingutilities.v2.ledger.ComponentBuilder.JournalLine;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Whole-cluster rebuilds: drops the hot state of a set of accounts (closed under groups and transfers), scans their
 * journals for items and choices, then replays the components, one at a time or in batches read together. The settle
 * runs the same scan in slices ({@link ScanState}, {@link #scanLine}).
 */
final class Rebuilds
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final EngineState state;
	private final ComponentGraph graph;
	private final ComponentBuilder builder;
	private final Journal journal;
	private final SnapshotPublisher publisher;
	private final RebuildAnswers answers;

	/** Lines (estimated from the scan) a batched rebuild holds in memory at once. */
	private static final long BATCH_LINES = 25_000;
	/** Lines per item seen by the last scan (sizes the rebuild batches). */
	Map<Integer, Integer> scanCounts = new HashMap<>();

	Rebuilds(EngineState state, ComponentGraph graph, ComponentBuilder builder, Journal journal,
		SnapshotPublisher publisher, RebuildAnswers answers)
	{
		this.state = state;
		this.graph = graph;
		this.builder = builder;
		this.journal = journal;
		this.publisher = publisher;
		this.answers = answers;
	}

	/**
	 * Rebuilds the whole state of a set of accounts (closed under groups and transfers): drops their books, choices,
	 * index rows and hot transactions, scans their journals for items and choices, then replays one component at a time.
	 */
	void rebuildCluster(Set<String> seed) throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		boolean mine = journal.earlyVoids == null;
		if (mine)
		{
			journal.earlyVoids = new HashSet<>();
		}
		try
		{
			rebuildClusterScan(seed);
		}
		finally
		{
			if (mine)
			{
				journal.earlyVoids = null;
			}
		}
	}

	private void rebuildClusterScan(Set<String> seed) throws IOException
	{
		publisher.invalidatePositions();
		Set<String> accts = new LinkedHashSet<>();
		Set<String> todo = new LinkedHashSet<>(seed);
		Set<Integer> items = new TreeSet<>();
		scanCounts.clear();
		List<StoredRecord> foreign = new ArrayList<>();
		while (!todo.isEmpty())
		{
			dropAccountState(todo);
			for (String a : todo)
			{
				scanAccount(a, items, foreign);
			}
			accts.addAll(todo);
			// choices just loaded may link more accounts (transfers)
			todo = graph.cluster(accts);
			todo.removeAll(accts);
		}
		// another account's transactions in these journals (derived from a fact of a group member): listed only when that
		// account is rebuilt here; otherwise its own state stands (its void may sit in a journal not read here)
		for (StoredRecord s : foreign)
		{
			if (accts.contains(((TransactionRecord) s.getRecord()).getAccount()))
			{
				journal.noteJournaled(s.getRecord(), s.getItems());
			}
		}
		state.stats.rebuiltAccounts += accts.size();
		List<Set<Integer>> comps = graph.components(accts, items);
		if (comps.size() <= 2)
		{
			for (Set<Integer> comp : comps)
			{
				Comp c = builder.buildComponent(accts, comp);
				builder.repair(c);
				answers.takeInRebuilt(c);
			}
			return;
		}
		// many components (a whole account after a conversion): read each batch of components with one pass over the
		// months instead of one per item and month (W3: hundreds of items × every month); batches stay small enough
		// for the memory budget
		List<Set<Integer>> batch = new ArrayList<>();
		long budget = 0;
		for (Set<Integer> comp : comps)
		{
			batch.add(comp);
			for (int i : comp)
			{
				budget += scanCounts.getOrDefault(i, 0);
			}
			if (budget >= BATCH_LINES)
			{
				rebuildBatch(accts, batch);
				batch = new ArrayList<>();
				budget = 0;
			}
		}
		if (!batch.isEmpty())
		{
			rebuildBatch(accts, batch);
		}
		scanCounts.clear();
	}

	private void rebuildBatch(Set<String> accts, List<Set<Integer>> comps) throws IOException
	{
		Map<Integer, Integer> compOf = new HashMap<>();
		List<List<JournalLine>> lines = new ArrayList<>();
		for (int c = 0; c < comps.size(); c++)
		{
			for (int i : comps.get(c))
			{
				compOf.put(i, c);
			}
			lines.add(new ArrayList<>());
		}
		List<String> order = new ArrayList<>(new TreeSet<>(accts));
		for (int ai = 0; ai < order.size(); ai++)
		{
			String a = order.get(ai);
			int idx = ai;
			Set<Integer> union = new HashSet<>(compOf.keySet());
			state.store.loadItems(a, union, s -> {
				if (s.getRecord() instanceof HeaderRecord)
				{
					return;
				}
				int last = -1;
				for (int i : s.getItems())
				{
					Integer c = compOf.get(i);
					if (c != null && c != last)
					{
						lines.get(c).add(new JournalLine(a, idx, s));
						last = c;
					}
				}
			});
		}
		for (int c = 0; c < comps.size(); c++)
		{
			List<JournalLine> mine = lines.get(c);
			lines.set(c, null);
			Comp built = builder.buildComponent(accts, comps.get(c), mine);
			builder.repair(built);
			answers.takeInRebuilt(built);
		}
	}

	/** Forgets everything the hot state holds for some accounts (before rescanning their journals). */
	void dropAccountState(Set<String> accts)
	{
		publisher.invalidatePositions();
		Set<String> scopes = new HashSet<>();
		for (String a : accts)
		{
			scopes.add(state.hot.scopeFor(a));
		}
		// books of a scope no account has any more go too: a group change moves its members' units to the group's
		// scope, and the books under their old scope would otherwise stay (held twice, sold from the wrong one)
		Set<String> current = new HashSet<>();
		for (String a : state.accounts)
		{
			current.add(state.hot.scopeFor(a));
		}
		Set<String> keys = new HashSet<>();
		for (Book b : state.hot.books().values())
		{
			if (scopes.contains(b.scope) || !current.contains(b.scope))
			{
				keys.add(b.key());
			}
		}
		state.hot.dropBooks(keys);
		state.latestChoices.values().removeIf(h -> {
			if (!accts.contains(h.account))
			{
				return false;
			}
			String id = Edits.idOf(h.line.getRecord());
			state.hot.forgetChoice(id);
			state.notApplied.remove(id);
			return true;
		});
		state.choices.removeIf(h -> accts.contains(h.account));
		state.tying.removeIf(h -> accts.contains(h.account));
		state.itemless.removeIf(h -> accts.contains(h.account));
		state.choicesByItem.values().removeIf(l -> {
			l.removeIf(h -> accts.contains(h.account));
			return l.isEmpty();
		});
		state.dropAnswers();
		state.hotTx.values().removeIf(x -> accts.contains(x.getAccount()));
		state.hotSorted = null;
		for (String id : new ArrayList<>(state.hotItem.keySet()))
		{
			if (!state.hotTx.containsKey(id))
			{
				publisher.hotItemRemove(id);
			}
		}
		state.index.dropAccounts(accts);
	}

	/** Streams an account's journal: choices, hot-window trades and transactions, and the items it concerns. */
	private void scanAccount(String a, Set<Integer> items, List<StoredRecord> foreign) throws IOException
	{
		ScanState st = new ScanState(a, state.lastPosition.getOrDefault(a, 0L));
		state.store.loadAll(a, s -> scanLine(st, s, items, foreign));
		finishScan(st);
	}

	/** What a scan of one account's journal gathers as it goes (it may run over several tasks: a settle). */
	static final class ScanState
	{
		final String a;
		long maxPos;
		final Map<String, TransactionRecord> legless = new LinkedHashMap<>();
		/** The account's record as this journal has it. */
		AccountRecord account;

		ScanState(String a, long maxPos)
		{
			this.a = a;
			this.maxPos = maxPos;
		}
	}

	void scanLine(ScanState st, StoredRecord s, Set<Integer> items, List<StoredRecord> foreign)
	{
		String a = st.a;
		Map<String, TransactionRecord> legless = st.legless;
		{
			LedgerRecord r = s.getRecord();
			for (int i : s.getItems())
			{
				scanCounts.merge(i, 1, Integer::sum);
			}
			if (ItemTags.isLegacy(r))
			{
				if (ItemTags.legless((TransactionRecord) r))
				{
					legless.put(((TransactionRecord) r).getId(), (TransactionRecord) r);
				}
				graph.noteTie(r, s.getItems());
			}
			else if (r instanceof VoidRecord)
			{
				legless.remove(((VoidRecord) r).getTransactionId());
			}
			if (r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof AccountRecord)
			{
				graph.addChoice(new EngineState.Held(a, s));
				state.hot.restoreChoice(r, s.getArrivedAt());
				if (r instanceof AccountRecord && a.equals(((AccountRecord) r).getId()))
				{
					st.account = LegacyFreeze.latest((AccountRecord) r, st.account);
				}
			}
			else if (r instanceof TradeRecord || (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE))
			{
				if (!(r instanceof TradeRecord) || s.getArrivedAt() >= state.hotStart)
				{
					// (1.x's orders don't repeat the account, and the slots are asked for by it: EngineLoader.openAccount)
					state.hot.restoreChoice(LedgerEngine.withAccount(s, a).getRecord(), s.getArrivedAt());
				}
				for (int i : s.getItems())
				{
					items.add(i);
				}
			}
			else if (r instanceof FillRecord)
			{
				for (int i : s.getItems())
				{
					items.add(i);
				}
			}
			if (r instanceof TransactionRecord && ((TransactionRecord) r).getAccount() != null
				&& !((TransactionRecord) r).getAccount().equals(a))
			{
				if (((TransactionRecord) r).getClosedAt() >= state.hotStart)
				{
					foreign.add(s); // only the hot window is listed
				}
			}
			else
			{
				journal.noteJournaled(r, s.getItems());
			}
			st.maxPos = Math.max(st.maxPos, s.getPosition());
		}
	}

	void finishScan(ScanState st)
	{
		String a = st.a;
		if (!state.store.isHere(a))
		{
			return; // another account's choice names it (EngineLoader.openAccount)
		}
		state.lastPosition.put(a, st.maxPos);
		state.dirty.add(a);
		if (st.account != null)
		{
			// (one that isn't in the journal any more, as osrs.cloud had the account first, would win by its time)
			state.hot.accountIs(st.account);
		}
		if (!state.accounts.contains(a))
		{
			state.accounts.add(a);
		}
		for (TransactionRecord x : st.legless.values())
		{
			state.index.add(x, 0, +1);
		}
	}
}
