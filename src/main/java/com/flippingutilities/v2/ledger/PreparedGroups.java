package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.ledger.ComponentBuilder.Comp;
import com.flippingutilities.v2.ledger.ComponentBuilder.Gathered;
import com.flippingutilities.v2.ledger.ComponentBuilder.JournalLine;
import com.flippingutilities.v2.ledger.ComponentBuilder.State;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The ledger-thread and replay halves of prepared groups (W4 bulk answers, {@link LedgerEngine#prepare} and
 * {@link LedgerEngine#commit}): reading the groups' journal lines a slice at a time, replaying and previewing a group,
 * and writing the groups a slice per ledger-thread task.
 */
final class PreparedGroups
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final EngineState state;
	private final ComponentGraph graph;
	private final ComponentBuilder builder;
	private final Journal journal;
	private final SnapshotPublisher publisher;
	private final EngineCommands commands;

	/** Longest a prepare or commit holds the ledger thread at a time before letting queued work (a trade) run. */
	static final long SLICE_NANOS = 40_000_000L;
	/** Snapshots published while a long commit runs, at least this far apart (it always publishes at its end). */
	static final long PUBLISH_EVERY_NANOS = 500_000_000L;
	/** Groups whose journal lines are read in one pass over the months ({@link #readTogether}). */
	static final int GATHER_BATCH = 16;

	PreparedGroups(EngineState state, ComponentGraph graph, ComponentBuilder builder, Journal journal,
		SnapshotPublisher publisher, EngineCommands commands)
	{
		this.state = state;
		this.graph = graph;
		this.builder = builder;
		this.journal = journal;
		this.publisher = publisher;
		this.commands = commands;
	}

	/** A group and its gathered lines (null when it has none to replay: wide, or failed). */
	static final class GroupLines
	{
		final LedgerEngine.Group group;
		final Gathered lines;

		GroupLines(LedgerEngine.Group group, Gathered lines)
		{
			this.group = group;
			this.lines = lines;
		}
	}

	/** Ledger thread: reads the journal lines of the next groups, for about {@link #SLICE_NANOS} (at least one group). */
	List<GroupLines> gatherSlice(List<LedgerEngine.Group> groups, int from)
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		long t0 = System.nanoTime();
		List<GroupLines> out = new ArrayList<>();
		int k = from;
		while (k < groups.size() && (out.isEmpty() || System.nanoTime() - t0 < SLICE_NANOS))
		{
			List<LedgerEngine.Group> batch = new ArrayList<>();
			for (; k < groups.size() && batch.size() < GATHER_BATCH; k++)
			{
				LedgerEngine.Group g = groups.get(k);
				g.release();
				g.preview = null;
				g.error = null;
				batch.add(g);
			}
			Map<LedgerEngine.Group, List<JournalLine>> read = readTogether(batch);
			for (LedgerEngine.Group g : batch)
			{
				try
				{
					Gathered ga = g.error == null && (read.containsKey(g) || setUp(g)) ? builder.gather(g.accts, g.comp, read.get(g)) : null;
					g.lines = ga == null ? 0 : ga.lines.size();
					out.add(new GroupLines(g, ga));
				}
				catch (IOException | RuntimeException e)
				{
					g.error = e instanceof RuntimeException ? (RuntimeException) e : new UncheckedIOException((IOException) e);
					out.add(new GroupLines(g, null));
				}
			}
		}
		return out;
	}

	/**
	 * Ledger thread: the journal lines of several groups' items read together, one pass over each account's months for
	 * the whole batch (as a rebuild reads them, {@link Rebuilds#rebuildBatch}) instead of one per item: a month without an item
	 * index (the current ones) is scanned once per batch, not once per item. The groups set up here (not wide, on the
	 * same accounts as the first) map to their lines, exactly what {@link ComponentBuilder#gather} would read for each; the others are
	 * left to read their own.
	 */
	private Map<LedgerEngine.Group, List<JournalLine>> readTogether(List<LedgerEngine.Group> batch)
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		Map<LedgerEngine.Group, List<JournalLine>> out = new LinkedHashMap<>();
		Set<String> accts = null;
		Map<Integer, List<LedgerEngine.Group>> byItem = new HashMap<>();
		for (LedgerEngine.Group g : batch)
		{
			try
			{
				if (!setUp(g) || (accts != null && !accts.equals(g.accts)))
				{
					continue;
				}
			}
			catch (RuntimeException e)
			{
				g.error = e;
				continue;
			}
			accts = g.accts;
			out.put(g, new ArrayList<>());
			for (int i : g.comp)
			{
				byItem.computeIfAbsent(i, x -> new ArrayList<>()).add(g);
			}
		}
		if (out.size() < 2)
		{
			// one group: nothing to share; it reads its own lines
			return Collections.emptyMap();
		}
		List<String> order = new ArrayList<>(new TreeSet<>(accts));
		try
		{
			for (int ai = 0; ai < order.size(); ai++)
			{
				String a = order.get(ai);
				int idx = ai;
				state.store.loadItems(a, byItem.keySet(), s -> {
					if (s.getRecord() instanceof HeaderRecord)
					{
						return;
					}
					LedgerEngine.Group last = null;
					for (int i : s.getItems())
					{
						for (LedgerEngine.Group g : byItem.getOrDefault(i, Collections.emptyList()))
						{
							List<JournalLine> mine = out.get(g);
							// a line of several of a group's items once (a group dedups by position anyway)
							if (g != last && (mine.isEmpty() || mine.get(mine.size() - 1).line != s))
							{
								mine.add(new JournalLine(a, idx, s));
							}
							last = g;
						}
					}
				});
			}
		}
		catch (IOException | RuntimeException e)
		{
			// each group reads its own lines (and reports its own error)
			return Collections.emptyMap();
		}
		return out;
	}

	/** One month of one account to read for a component (every month at once when the store doesn't list them). */
	static final class ReadStep
	{
		private final String account;
		private final int order;
		private final YearMonth month;

		private ReadStep(String account, int order, YearMonth month)
		{
			this.account = account;
			this.order = order;
			this.month = month;
		}
	}

	/**
	 * Ledger thread: how to read a group's component in steps ({@link #read}, then {@link #gathered}) that give the lines
	 * {@link ComponentBuilder#gather} reads at once. Null for a wide group.
	 */
	List<ReadStep> readSteps(LedgerEngine.Group g) throws IOException
	{
		if (!setUp(g))
		{
			return null;
		}
		List<ReadStep> out = new ArrayList<>();
		int order = 0;
		for (String a : new TreeSet<>(g.accts))
		{
			List<YearMonth> months = state.store.months(a);
			if (months == null)
			{
				out.add(new ReadStep(a, order, null));
			}
			else
			{
				for (YearMonth m : months)
				{
					out.add(new ReadStep(a, order, m));
				}
			}
			order++;
		}
		return out;
	}

	/** Ledger thread: reads one step; false when the component changed since {@link #readSteps}. */
	boolean read(LedgerEngine.Group g, ReadStep s, List<JournalLine> into) throws IOException
	{
		if (stale(g))
		{
			return false;
		}
		LedgerStore.RecordSink sink = line -> into.add(new JournalLine(s.account, s.order, line));
		if (s.month == null)
		{
			state.store.loadItems(s.account, g.comp, sink);
		}
		else
		{
			state.store.loadItemsMonth(s.account, s.month, g.comp, sink);
		}
		return true;
	}

	/** Ledger thread: the component from the lines of every step; null when it changed since {@link #readSteps}. */
	Gathered gathered(LedgerEngine.Group g, List<JournalLine> lines) throws IOException
	{
		return stale(g) ? null : builder.gather(g.accts, g.comp, lines);
	}

	/** Its items changed, or its account was linked to another one, since it was set up. */
	private boolean stale(LedgerEngine.Group g)
	{
		return !publisher.unchangedSince(g.seqAt, g.comp) || !accountsOf(g).equals(g.accts);
	}

	/** Ledger thread: a group's accounts, component and arrival, found as {@link EngineCommands#doCommands} does. False when wide. */
	private boolean setUp(LedgerEngine.Group g)
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		state.requireHere(g.account);
		Set<String> accts = accountsOf(g);
		Set<Integer> items = new TreeSet<>();
		boolean anyWide = false;
		for (LedgerRecord x : g.records)
		{
			int[] its = ItemTags.itemsOf(x, state.hot, null);
			anyWide |= its.length == 0;
			for (int i : its)
			{
				items.add(i);
			}
		}
		for (int i : g.hint)
		{
			items.add(i);
		}
		g.accts = accts;
		g.records = Collections.unmodifiableList(new EditTimes(state).after(g.records));
		g.wide = items.isEmpty() || (anyWide && g.hint.length == 0 && g.records.size() > 1);
		if (g.wide)
		{
			return false;
		}
		Set<Integer> u = new TreeSet<>();
		for (Set<Integer> c : graph.components(accts, items))
		{
			u.addAll(c);
		}
		g.comp = u;
		g.tag = items.stream().mapToInt(Integer::intValue).toArray();
		g.at = state.now();
		g.seqAt = state.seq;
		return true;
	}

	/** Ledger thread: the accounts a group's component spans (its account's cluster, and where it transfers to). */
	private Set<String> accountsOf(LedgerEngine.Group g)
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		Set<String> accts = graph.cluster(Collections.singleton(g.account));
		for (LedgerRecord x : g.records)
		{
			if (x instanceof DecisionRecord && ((DecisionRecord) x).getToAccount() != null)
			{
				accts.add(((DecisionRecord) x).getToAccount());
				accts = graph.cluster(accts);
			}
		}
		return accts;
	}

	/** Any thread: replays a group's component, applies its choices and sums the preview, as {@link EngineCommands#doCommands} does. */
	void prepareOne(LedgerEngine.Group g, Gathered ga, boolean keep)
	{
		// (the undo of a cost the player entered comes after that version of it, whatever this PC's clock says)
		g.records = Collections.unmodifiableList(EditTimes.after(g.records, ga.lines));
		long[] skipped = {0};
		Comp c = ComponentBuilder.replay(ga, state.opt, skipped);
		g.recalculations++;
		long t0 = System.nanoTime();
		State before = State.of(c.l);
		ComponentBuilder.Applied did;
		try
		{
			did = ComponentBuilder.apply(c, ga.lines, g.account, g.records, g.at, state.opt);
		}
		catch (RuntimeException e)
		{
			g.error = e;
			return;
		}
		List<LedgerRecord> out = did.out;
		State after = did.after;
		List<LedgerRecord> records = new ArrayList<>(g.records);
		records.addAll(out);
		List<TransactionRecord> added = new ArrayList<>();
		List<TransactionRecord> removed = new ArrayList<>();
		Map<String, Preview.LotDelta> lots = new TreeMap<>();
		long[] sums = new long[3];
		ComponentBuilder.sumEffect(before, after, out, added, removed, lots, sums);
		g.preview = new Preview(records, added, removed, sums[0], sums[1], sums[2], new ArrayList<>(lots.values()),
			new ArrayList<>(g.comp), new ArrayList<>(new TreeSet<>(g.accts)), c.loadMicros, c.replayMicros,
			(System.nanoTime() - t0) / 1000);
		g.skipped = skipped[0];
		if (keep)
		{
			g.was = c;
			g.c = did.c;
			g.before = before;
			g.after = after;
			g.out = out;
			g.voided = did.voided;
		}
	}

	/** Ledger thread: commits the next groups for about {@link #SLICE_NANOS}; returns how many it went through. */
	int commitSlice(List<LedgerEngine.Group> todo, int from, List<LedgerEngine.Group> stale, long[] published) throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		long t0 = System.nanoTime();
		int k = from;
		boolean any = false;
		while (k < todo.size() && (k == from || System.nanoTime() - t0 < SLICE_NANOS))
		{
			LedgerEngine.Group g = todo.get(k++);
			if (g.neutral())
			{
				state.ensureWritable();
				commitNeutral(g);
				any = true;
				continue;
			}
			// stale: its items changed, or an earlier group (a transfer) linked its account to another one
			if (g.c == null || g.wide || stale(g))
			{
				g.release();
				stale.add(g);
				continue;
			}
			state.ensureWritable();
			commitPrepared(g);
			any = true;
		}
		// a snapshot costs the size of the profile: spaced so that it stays a small part of the commit
		long now = System.nanoTime();
		if (any && (k == todo.size() || now - published[0] >= Math.max(PUBLISH_EVERY_NANOS, 4 * published[1])))
		{
			publisher.publish();
			published[0] = System.nanoTime();
			published[1] = published[0] - now;
		}
		return k - from;
	}

	/** Ledger thread: journals a prepared group and takes its component in (the commit half of {@link EngineCommands#doCommands}). */
	private void commitPrepared(LedgerEngine.Group g) throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		Comp c = g.c;
		builder.repair(g.was);
		journal.journal(g.account, ComponentBuilder.runLines(c, g.before, g.out, g.voided, g.records, g.tag, g.at));
		builder.adopt(c, g.before, g.after);
		builder.restoreChoices(g.records, g.at);
		state.stats.skippedChoices += g.skipped;
		g.committed = true;
		g.release();
	}

	/** Ledger thread: journals a group of dismissals (no ledger state changes: nothing to recalculate or reseed). */
	private void commitNeutral(LedgerEngine.Group g) throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		state.requireHere(g.account);
		long at = state.now();
		List<StoredRecord> lines = new ArrayList<>();
		for (LedgerRecord r : g.records)
		{
			int[] its = ItemTags.itemsOf(r, state.hot, null);
			lines.add(StoredRecord.of(at, its.length > 0 ? its : g.hint, r));
		}
		journal.journal(g.account, lines);
		builder.restoreChoices(g.records, at);
		g.committed = true;
	}

	/** Ledger thread: the last resort of {@link LedgerEngine#commit}, a group checked and written in one task. */
	void commitNow(LedgerEngine.Group g, Preview expected) throws IOException
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		try
		{
			state.ensureWritable();
			if (expected != null)
			{
				Preview now = commands.doBatch(g.account, g.records, state.now(), false, g.hint);
				g.recalculations++;
				if (!expected.sameEffect(now))
				{
					g.error = new LedgerException("changed since it was checked");
					return;
				}
			}
			g.preview = commands.doBatch(g.account, g.records, state.now(), true, g.hint);
			g.recalculations++;
			g.committed = true;
		}
		catch (RuntimeException e)
		{
			g.error = e;
		}
	}
}
