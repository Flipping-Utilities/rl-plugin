package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.Tax;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.UnknownRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import lombok.Builder;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

/**
 * The ledger engine: one ledger thread is the single writer of a profile's journals; readers get immutable
 * {@link LedgerSnapshot}s (docs/v2/records.md §15).
 *
 * <h3>Memory: hot ledger + component ledgers</h3>
 * <ul>
 *   <li>The <b>hot ledger</b> holds only what continuing in order needs: open lots and open shorts (seeded from
 *   {@code lots.json}), book watermarks, running trades, every choice, and the hot window's transactions as records.
 *   In-order facts (the normal live case) take its fast path and are journaled with their transactions.</li>
 *   <li>Anything that needs a recalculation (late data, a decision, a policy, a trade's flags, a movement edit) runs
 *   on a <b>component ledger</b>: a fresh {@link Ledger} replaying the full history of the affected items (closed under
 *   the decisions that tie items together, across the accounts of a group), loaded with
 *   {@link LedgerStore#loadItem}. Its rebuilt transactions adopt the stored ids by content, the command is applied, and
 *   the hot ledger's books for those items are re-seeded from it. Previews do the same on a ledger that is thrown
 *   away, so a preview is exactly what an apply journals.</li>
 *   <li>A full rebuild (no or stale derived state) goes one component at a time, so the peak is one item's history,
 *   not the account's.</li>
 * </ul>
 *
 * <h3>Threading</h3>
 * Every command returns a future completed on the ledger thread; listeners are called on it after each publish and
 * must hand UI work elsewhere. {@link #snapshot()} is safe from any thread.
 */
@Slf4j
public final class LedgerEngine implements AutoCloseable
{
	/** Bump when derived state written by an older engine must be rebuilt. */
	public static final int ENGINE_VERSION = 1;

	private static final String STUB_RECALC = "recalculation on a book seeded";

	@Value
	@Builder
	public static class Options
	{
		@Builder.Default
		long autoRematchWindowMs = Ledger.DAY_MS;
		/** Arrival months kept in memory: the current one and the previous ones (transactions list, trades). */
		@Builder.Default
		int hotMonths = 2;
		@Builder.Default
		IdSource ids = IdSource.random();
		@Builder.Default
		PriceSource prices = PriceSource.NONE;
		@Builder.Default
		LongSupplier clock = System::currentTimeMillis;
		/** Run commands on the caller's thread (tests) instead of the ledger thread. */
		@Builder.Default
		boolean inline = false;
	}

	/** Counters for tests and the debug panel. */
	public static final class Stats
	{
		public long hotCommands;
		public long componentBuilds;
		public long componentLines;
		public long repairs;
		public long rebuiltAccounts;
		public long skippedChoices;
		public long wideCommands;
		/** Legacy results a rebuild no longer derived, kept instead of voided. */
		public long keptLegacy;
	}

	private final LedgerStore store;
	private final Options opt;
	private final ExecutorService thread;
	/** The ledger thread itself: commands issued from it run inline (W3 runs storage work there and calls back in). */
	private volatile Thread ledgerThread;
	private final List<Consumer<LedgerSnapshot>> listeners = new CopyOnWriteArrayList<>();
	private volatile LedgerSnapshot snapshot = LedgerSnapshot.EMPTY;
	public final Stats stats = new Stats();

	/**
	 * Read-only: another RuneLite client writes this profile's journals (docs/v2/multi-client.md). The engine then
	 * journals nothing and saves no derived state: it follows the writer's lines ({@link #follow}) and derives what it
	 * shows from them. Commands that journal ask the {@link WriteGate} first, which may make this client the writer.
	 */
	private volatile boolean readOnly;
	private volatile WriteGate gate;
	/** Recalculations that found a divergence while read-only (lines the writer hasn't journaled yet, or a crash). */
	private long readOnlyDivergences;

	/**
	 * Asked on the ledger thread before a command journals while the engine is read-only: returns once this client may
	 * write (after {@link #setReadOnly}{@code (false)}), or throws why it can't.
	 */
	public interface WriteGate
	{
		void acquire() throws IOException;
	}

	// ------------------------------------------------------------------ ledger-thread state

	private Ledger hot;
	private IndexMath.Acc index;
	/** Every choice (d, pol, acct) with its journal account, in arrival order. */
	private final List<Held> choices = new ArrayList<>();
	/** {@link #answers()} folded over the first {@code answersSeen} choices (reset when choices are dropped). */
	private final Map<String, DecisionRecord> latestAnswers = new LinkedHashMap<>();
	private int answersSeen;
	/** Active transactions closed in the hot window, by id. */
	private final Map<String, TransactionRecord> hotTx = new HashMap<>();
	/**
	 * {@link #hotTx} in snapshot order ({@link #HOT_ORDER}), null when a bulk change needs a fresh sort. A trade's own
	 * transactions are placed one by one, so a publish after each command does not sort the whole hot window again.
	 */
	private List<TransactionRecord> hotSorted;
	private static final Comparator<TransactionRecord> HOT_ORDER =
		Comparator.comparingLong(TransactionRecord::getClosedAt).thenComparing(TransactionRecord::getId);
	/**
	 * Item of each {@link #hotTx} transaction, taken when it entered (from the journal line's item tags or the ledger
	 * that made it): after a reopen the hot ledger has no source for a closed sale (review M16).
	 */
	private final Map<String, Integer> hotItem = new HashMap<>();
	private final Map<String, Long> lastPosition = new HashMap<>();
	private final Set<String> dirty = new HashSet<>();
	private final List<String> accounts = new ArrayList<>();
	private long hotStart;
	private long sessionStart;
	private long generation;

	private static final class Held
	{
		final String account;
		final StoredRecord line;

		Held(String account, StoredRecord line)
		{
			this.account = account;
			this.line = line;
		}
	}

	public LedgerEngine(LedgerStore store, Options options)
	{
		this.store = store;
		this.opt = options;
		this.thread = options.isInline() ? null : Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "flipping-ledger");
			t.setDaemon(true);
			ledgerThread = t;
			return t;
		});
	}

	// ================================================================== public API

	public LedgerSnapshot snapshot()
	{
		return snapshot;
	}

	/** See {@link #readOnly}. Ledger thread, or before the engine opens. */
	public void setReadOnly(boolean readOnly)
	{
		this.readOnly = readOnly;
	}

	public boolean isReadOnly()
	{
		return readOnly;
	}

	public void setWriteGate(WriteGate gate)
	{
		this.gate = gate;
	}

	/** Recalculations that found stored transactions to repair while read-only (status, tests). */
	public long readOnlyDivergences()
	{
		return readOnlyDivergences;
	}

	/**
	 * Lines another client journaled in an account (read by {@code AccountStore.poll}), applied without journaling
	 * anything: choices and trades are restored, transactions taken as stored, and the books of the items they concern
	 * recalculated from the journal (the open path's refresh, so the result equals a fresh open). An account this
	 * engine doesn't know yet (just upgraded by the writer) is read whole.
	 */
	public CompletableFuture<LedgerSnapshot> follow(String account, List<StoredRecord> lines)
	{
		return run(() -> {
			doFollow(account, lines);
			return publish();
		});
	}

	/**
	 * {@link #follow} for every account of one poll round, in one go: a void read in one account's lines and its
	 * transaction in another's are matched whatever the order.
	 */
	public CompletableFuture<LedgerSnapshot> followAll(Map<String, List<StoredRecord>> lines)
	{
		return run(() -> {
			if (followVoids.size() > 50_000)
			{
				followVoids.clear(); // voids of transactions older than the hot window: never read
			}
			earlyVoids = followVoids;
			try
			{
				for (Map.Entry<String, List<StoredRecord>> e : lines.entrySet())
				{
					doFollow(e.getKey(), e.getValue());
				}
			}
			finally
			{
				earlyVoids = null;
			}
			return publish();
		});
	}

	/** Group records another client journaled in the profile journal (see {@link #follow}). */
	public CompletableFuture<LedgerSnapshot> followProfile(List<StoredRecord> lines)
	{
		return run(() -> {
			Set<String> affected = new LinkedHashSet<>();
			for (StoredRecord s : lines)
			{
				if (s.getRecord() instanceof GroupRecord)
				{
					GroupRecord g = (GroupRecord) s.getRecord();
					affected.addAll(g.getMembers());
					affected.addAll(cluster(g.getMembers()));
					noteGroup(g);
					hot.restoreChoice(g);
					affected.addAll(cluster(affected));
				}
			}
			affected.retainAll(accounts);
			if (!affected.isEmpty())
			{
				rebuildCluster(affected);
			}
			return publish();
		});
	}

	/**
	 * Journals facts that were recorded elsewhere with their own arrival times (an account's inbox: the player client
	 * recorded them, this client writes the journal), in order, and applies them like {@link #append}.
	 */
	public CompletableFuture<List<StoredRecord>> appendAt(String account, List<? extends LedgerRecord> records,
		List<Long> arrivals)
	{
		return run(() -> {
			ensureWritable();
			return doAppend(account, records, arrivals, null);
		});
	}

	public void addListener(Consumer<LedgerSnapshot> l)
	{
		listeners.add(l);
	}

	public void removeListener(Consumer<LedgerSnapshot> l)
	{
		listeners.remove(l);
	}

	/**
	 * Loads the profile: derived state (open lots, index, engine state) plus the hot window, then refreshes the items
	 * touched by lines journaled after the derived state was saved (a crash, or another device's lines). Accounts
	 * without usable derived state are rebuilt one component at a time.
	 */
	public CompletableFuture<LedgerSnapshot> open()
	{
		return run(this::doOpen);
	}

	/**
	 * Journals facts (and choices) of an account in order and applies them. Returns the journaled lines (each input
	 * followed by what the engine derived from it).
	 */
	public CompletableFuture<List<StoredRecord>> append(String account, List<? extends LedgerRecord> records)
	{
		return run(() -> {
			ensureWritable();
			return doAppend(account, records, null, null);
		});
	}

	/**
	 * Lines pulled from another device (W7): facts and choices are applied with their original arrival time;
	 * transactions are re-derived here and adopt the remote ids when the content matches, so both journals converge.
	 */
	public CompletableFuture<List<StoredRecord>> appendRemote(String account, List<StoredRecord> lines)
	{
		return run(() -> {
			ensureWritable();
			Map<String, String> remote = new HashMap<>();
			List<LedgerRecord> recs = new ArrayList<>();
			List<Long> arrivals = new ArrayList<>();
			for (StoredRecord s : lines)
			{
				if (s.getRecord() instanceof TransactionRecord && !isLegacy(s.getRecord()))
				{
					remote.put(Ledger.signature((TransactionRecord) s.getRecord()), ((TransactionRecord) s.getRecord()).getId());
				}
				else if (!(s.getRecord() instanceof VoidRecord))
				{
					recs.add(s.getRecord());
					arrivals.add(s.getArrivedAt());
				}
			}
			return doAppend(account, recs, arrivals, remote);
		});
	}

	/** What a choice would do, without journaling it. {@code items}: items the choice concerns (UI knows them). */
	public CompletableFuture<Preview> preview(String account, LedgerRecord choice, int... items)
	{
		return run(() -> doCommand(account, choice, now(), false, items, null));
	}

	/** Applies and journals a choice; the returned preview is what it did. Fails with {@link LedgerException}. */
	public CompletableFuture<Preview> apply(String account, LedgerRecord choice, int... items)
	{
		return run(() -> {
			ensureWritable();
			Preview p = doCommand(account, choice, now(), true, items, null);
			publish();
			return p;
		});
	}

	/**
	 * What several choices of one account would do together (W4: "Accept N sure guesses", bulk answers), without
	 * journaling them. {@code items}: the items they concern.
	 */
	public CompletableFuture<Preview> previewAll(String account, List<? extends LedgerRecord> choices, int... items)
	{
		return run(() -> doBatch(account, choices, now(), false, items));
	}

	/**
	 * Applies several choices of one account in one recalculation and one journal batch (all or nothing for choices
	 * on known items). Keep batches to items that belong together: the component ledger holds all of their history.
	 */
	public CompletableFuture<Preview> applyAll(String account, List<? extends LedgerRecord> choices, int... items)
	{
		return run(() -> {
			ensureWritable();
			Preview p = doBatch(account, choices, now(), true, items);
			publish();
			return p;
		});
	}

	/** Saves derived state of the accounts changed since the last flush. */
	/**
	 * The engine components (items recalculated together, closed over the choices that tie items) of some items of an
	 * account's cluster. Choices on items of different components never change each other's result, so each component
	 * can be previewed and applied on its own and the results add up.
	 */
	public CompletableFuture<List<Set<Integer>>> components(String account, Collection<Integer> items)
	{
		return run(() -> components(cluster(Collections.singleton(account)), new TreeSet<>(items)));
	}

	public CompletableFuture<Void> flush()
	{
		return run(() -> {
			doFlush();
			return null;
		});
	}

	/** Recomputes an account's (cluster's) whole state from its journal, one component at a time. */
	/**
	 * Takes in an account that just got a journal of its own (an upgrade) from the derived state saved with it, as an
	 * open does: its open lots and totals are seeded, lines after the state's position are refreshed. Without usable
	 * derived state, or when the account shares books with others (a group, a transfer), it is {@link #rebuild}t from
	 * its journal. The upgrade saves its first derivation's state (Migrator), so the account isn't derived twice.
	 */
	public CompletableFuture<Void> load(String account)
	{
		return run(() -> {
			Set<String> cl = cluster(Collections.singleton(account));
			Optional<DerivedState> d = cl.size() == 1 && !hot.scopeFor(account).startsWith("g:") ? store.loadDerived(account)
				: Optional.empty();
			if (!d.isPresent() || d.get().getEngineVersion() != ENGINE_VERSION)
			{
				rebuildCluster(cl);
				publish();
				return null;
			}
			boolean mine = earlyVoids == null;
			if (mine)
			{
				earlyVoids = new HashSet<>();
			}
			try
			{
				dropAccountState(cl);
				lastPosition.remove(account);
				if (!accounts.contains(account))
				{
					accounts.add(account);
				}
				Set<String> rebuild = new LinkedHashSet<>();
				Map<String, Set<Integer>> refresh = new LinkedHashMap<>();
				openAccount(account, YearMonth.from(Instant.ofEpochMilli(hotStart).atOffset(ZoneOffset.UTC)), rebuild, refresh);
				if (!rebuild.isEmpty())
				{
					rebuildCluster(cluster(rebuild));
				}
				else if (refresh.containsKey(account))
				{
					for (Set<Integer> comp : components(cl, refresh.get(account)))
					{
						Comp c = buildComponent(cl, comp);
						repair(c);
						reseed(c);
					}
					dirty.add(account);
				}
			}
			finally
			{
				if (mine)
				{
					earlyVoids = null;
				}
			}
			publish();
			return null;
		});
	}

	public CompletableFuture<Void> rebuild(String account)
	{
		return run(() -> {
			rebuildCluster(cluster(Collections.singleton(account)));
			publish();
			return null;
		});
	}

	/** Totals of {@code [fromMs, toMs)} for the given accounts (null = all), from saved transactions only. */
	/** Upper bound for period totals (2200-01-01): later {@code toMs} values mean "all time". */
	public static final long MAX_TOTALS_MS = 7_258_118_400_000L;

	public CompletableFuture<PeriodTotals> totals(long fromMs, long toMs, Set<String> accts)
	{
		// "all time" callers pass Long.MAX_VALUE: clamp to a date the month math can hold (year 2200)
		long from = Math.max(0, fromMs), to = Math.min(toMs, MAX_TOTALS_MS);
		return run(() -> doTotals(from, Math.max(from, to), accts));
	}

	/** Every journal line concerning an item of an account (its group), plus its active transactions. */
	public CompletableFuture<ItemHistory> itemHistory(String account, int itemId)
	{
		return run(() -> {
			List<StoredRecord> lines = new ArrayList<>();
			Map<String, TransactionRecord> tx = new LinkedHashMap<>();
			for (String a : cluster(Collections.singleton(account)))
			{
				store.loadItem(a, itemId, line -> {
					StoredRecord s = withAccount(line, a);
					LedgerRecord r = s.getRecord();
					if (r instanceof TransactionRecord)
					{
						tx.put(((TransactionRecord) r).getId(), (TransactionRecord) r);
					}
					else if (r instanceof VoidRecord)
					{
						tx.remove(((VoidRecord) r).getTransactionId());
					}
					else
					{
						lines.add(s);
					}
				});
			}
			return new ItemHistory(lines, new ArrayList<>(tx.values()));
		});
	}

	/**
	 * A journal line with its account filled in: converted v1 history doesn't repeat the account on every trade, fill
	 * and movement (the journal is the account's), while readers of {@link #itemHistory} compare accounts.
	 */
	static StoredRecord withAccount(StoredRecord s, String account)
	{
		LedgerRecord r = s.getRecord();
		LedgerRecord out = r;
		if (r instanceof FillRecord && ((FillRecord) r).getAccount() == null)
		{
			out = ((FillRecord) r).toBuilder().account(account).build();
		}
		else if (r instanceof TradeRecord && ((TradeRecord) r).getAccount() == null)
		{
			out = ((TradeRecord) r).toBuilder().account(account).build();
		}
		else if (r instanceof MovementRecord && ((MovementRecord) r).getAccount() == null)
		{
			out = ((MovementRecord) r).toBuilder().account(account).build();
		}
		else if (r instanceof TransactionRecord && ((TransactionRecord) r).getAccount() == null)
		{
			out = ((TransactionRecord) r).toBuilder().account(account).build();
		}
		return out == r ? s : new StoredRecord(s.getPosition(), s.getArrivedAt(), s.getItems(), out);
	}

	private static TransactionRecord withAccount(TransactionRecord x, String account)
	{
		return x.getAccount() != null || account == null ? x : x.toBuilder().account(account).build();
	}

	@Value
	public static class ItemHistory
	{
		List<StoredRecord> facts;
		List<TransactionRecord> transactions;
	}

	@Override
	public void close()
	{
		try
		{
			flush().get(60, TimeUnit.SECONDS);
		}
		catch (Exception e)
		{
			log.warn("ledger flush on close failed", e);
		}
		if (thread != null)
		{
			thread.shutdown();
		}
	}

	/** Test hook for a killed process: the ledger thread stops now, nothing is saved. */
	public void abandonForTest()
	{
		if (thread != null)
		{
			thread.shutdownNow();
		}
	}

	/**
	 * Runs any work on the ledger thread (the single writer of the profile's journals, records.md §15): W3 runs its
	 * storage calls (fill coalescing, v1 dual-write, migration) here. Engine commands called from inside run inline.
	 */
	public <T> CompletableFuture<T> submit(Callable<T> c)
	{
		return run(c);
	}

	/** True on the ledger thread (or always, for an inline engine). */
	public boolean onLedgerThread()
	{
		return thread == null || Thread.currentThread() == ledgerThread;
	}

	/** Latest version of every answer, dismissal and rule decision, active ones only, in arrival order. */
	private List<DecisionRecord> answers()
	{
		// choices are appended in arrival order (and only dropped wholesale): fold in the new ones only, a publish after
		// every command scanned the whole journal's choices
		if (answersSeen > choices.size())
		{
			dropAnswers();
		}
		Map<String, DecisionRecord> latest = latestAnswers;
		for (int i = answersSeen; i < choices.size(); i++)
		{
			Held h = choices.get(i);
			if (h.line.getRecord() instanceof DecisionRecord)
			{
				DecisionRecord d = (DecisionRecord) h.line.getRecord();
				if (d.getType() == DecisionType.ANSWER || d.getType() == DecisionType.DISMISS || d.getType() == DecisionType.RULE)
				{
					latest.remove(d.getId());
					latest.put(d.getId(), d);
				}
			}
		}
		answersSeen = choices.size();
		List<DecisionRecord> out = new ArrayList<>(latest.size());
		for (DecisionRecord d : latest.values())
		{
			if (d.isActive())
			{
				out.add(d);
			}
		}
		return Collections.unmodifiableList(out);
	}

	private void dropAnswers()
	{
		latestAnswers.clear();
		answersSeen = 0;
	}

	/** Before a command that journals: a read-only engine asks the gate (which may make this client the writer). */
	private void ensureWritable() throws IOException
	{
		if (!readOnly)
		{
			return;
		}
		WriteGate g = gate;
		if (g != null)
		{
			g.acquire();
		}
		if (readOnly)
		{
			throw new IllegalStateException("another RuneLite client writes this profile's history; try again in a moment");
		}
	}

	private <T> CompletableFuture<T> run(Callable<T> c)
	{
		if (thread == null || Thread.currentThread() == ledgerThread)
		{
			CompletableFuture<T> f = new CompletableFuture<>();
			try
			{
				f.complete(c.call());
			}
			catch (Throwable e)
			{
				f.completeExceptionally(e);
			}
			return f;
		}
		return CompletableFuture.supplyAsync(() -> {
			try
			{
				return c.call();
			}
			catch (RuntimeException e)
			{
				throw e;
			}
			catch (IOException e)
			{
				throw new UncheckedIOException(e);
			}
			catch (Exception e)
			{
				throw new IllegalStateException(e);
			}
		}, thread);
	}

	private long now()
	{
		return opt.getClock().getAsLong();
	}

	private Ledger newLedger()
	{
		return new Ledger(opt.getAutoRematchWindowMs(), opt.getIds(), opt.getPrices());
	}

	// ================================================================== open / flush / rebuild

	private LedgerSnapshot doOpen() throws IOException
	{
		followVoids.clear(); // an open reads every journal
		boolean mine = earlyVoids == null;
		if (mine)
		{
			earlyVoids = new HashSet<>();
		}
		try
		{
			return doOpenAccounts();
		}
		finally
		{
			if (mine)
			{
				earlyVoids = null;
			}
		}
	}

	private LedgerSnapshot doOpenAccounts() throws IOException
	{
		invalidatePositions();
		hot = newLedger();
		index = new IndexMath.Acc();
		choices.clear();
		dropAnswers();
		hotTx.clear();
		hotSorted = null;
		hotItem.clear();
		lastPosition.clear();
		dirty.clear();
		accounts.clear();
		long now = now();
		sessionStart = now;
		YearMonth hotMonth = YearMonth.from(Instant.ofEpochMilli(now).atOffset(ZoneOffset.UTC)).minusMonths(opt.getHotMonths() - 1);
		hotStart = hotMonth.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
		groupedOnce.clear();
		store.loadProfile(s -> {
			if (s.getRecord() instanceof GroupRecord)
			{
				noteGroup((GroupRecord) s.getRecord());
				hot.restoreChoice(s.getRecord());
			}
		});
		accounts.addAll(store.accounts());
		Set<String> rebuild = new LinkedHashSet<>();
		Map<String, Set<Integer>> refresh = new LinkedHashMap<>();
		Set<String> opened = new LinkedHashSet<>();
		List<String> todo = new ArrayList<>(accounts);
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
			todo = new ArrayList<>(cluster(opened));
			todo.removeAll(opened);
			for (String a : todo)
			{
				if (!accounts.contains(a))
				{
					accounts.add(a);
				}
			}
		}
		if (!rebuild.isEmpty())
		{
			rebuildCluster(cluster(rebuild));
		}
		for (Map.Entry<String, Set<Integer>> e : refresh.entrySet())
		{
			if (!rebuild.contains(e.getKey()))
			{
				Set<String> accts = cluster(Collections.singleton(e.getKey()));
				for (Set<Integer> comp : components(accts, e.getValue()))
				{
					Comp c = buildComponent(accts, comp);
					repair(c);
					reseed(c);
				}
				dirty.add(e.getKey());
			}
		}
		return publish();
	}

	private void openAccount(String a, YearMonth hotMonth, Set<String> rebuild, Map<String, Set<Integer>> refresh)
		throws IOException
	{
		Optional<DerivedState> od = store.loadDerived(a);
		if (!od.isPresent() || od.get().getEngineVersion() != ENGINE_VERSION)
		{
			rebuild.add(a);
			return;
		}
		DerivedState d = od.get();
		try
		{
			hot.seedLots(d.getLots());
			for (int[] t : EngineStateCodec.seed(hot, d.getEngineState()))
			{
				addTie(t);
			}
		}
		catch (RuntimeException e)
		{
			log.warn("unreadable derived state, rebuilding", e);
			rebuild.add(a);
			return;
		}
		index.addRows(d.getIndex());
		long[] maxPos = {d.getPosition()};
		Set<Integer> tail = new HashSet<>();
		boolean[] wide = {false};
		store.loadHot(a, hotMonth, s -> {
			LedgerRecord r = s.getRecord();
			boolean isTail = s.getPosition() > d.getPosition();
			if (r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof AccountRecord)
			{
				choices.add(new Held(a, s));
				hot.restoreChoice(r);
			}
			else if (r instanceof TradeRecord || (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE))
			{
				hot.restoreChoice(r);
			}
			noteJournaled(r, s.getItems());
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
		lastPosition.put(a, maxPos[0]);
		if (wide[0])
		{
			rebuild.add(a);
		}
		else if (!tail.isEmpty())
		{
			refresh.put(a, tail);
		}
	}

	private void doFlush() throws IOException
	{
		if (readOnly)
		{
			// the writer client saves derived state; this one rebuilds its view from the journal on open
			dirty.clear();
			return;
		}
		// a group shares its books: a member's sale (journaled in the seller's account only) consumes another member's
		// lots, so every account of a dirty account's scope saves its lots again, or a fresh open seeds units sold since
		Set<String> scopes = new HashSet<>();
		for (String a : dirty)
		{
			scopes.add(hot.scopeFor(a));
		}
		for (String a : accounts)
		{
			if (scopes.contains(hot.scopeFor(a)))
			{
				dirty.add(a);
			}
		}
		for (String a : new ArrayList<>(dirty))
		{
			String scope = hot.scopeFor(a);
			Set<String> keys = new HashSet<>();
			for (Book b : hot.books().values())
			{
				if (b.scope.equals(scope))
				{
					keys.add(b.key());
				}
			}
			List<DerivedState.OpenLot> lots = new ArrayList<>();
			for (DerivedState.OpenLot l : hot.exportLots(keys))
			{
				if (l.getAccount().equals(a))
				{
					lots.add(l);
				}
			}
			DerivedState d = DerivedState.builder().engineVersion(ENGINE_VERSION)
				.position(lastPosition.getOrDefault(a, 0L)).savedAt(now()).lots(lots).index(index.build(a))
				.engineState(EngineStateCodec.encode(hot, keys, a, ties)).build();
			store.saveDerived(a, d);
			dirty.remove(a);
		}
	}

	private void doFollow(String a, List<StoredRecord> lines) throws IOException
	{
		if (!accounts.contains(a))
		{
			// an account the writer just created (an upgrade): read it whole
			accounts.add(a);
			rebuildCluster(cluster(Collections.singleton(a)));
			return;
		}
		Set<Integer> tail = new TreeSet<>();
		boolean wide = false;
		long maxPos = lastPosition.getOrDefault(a, 0L);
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
					for (Held h : choices)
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
					choices.add(new Held(a, s));
				}
				hot.restoreChoice(r);
				// account records (freeze cutover) and choices on no item concern the whole account
				wide |= r instanceof AccountRecord || s.getItems().length == 0;
			}
			else if (r instanceof TradeRecord || (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE))
			{
				hot.restoreChoice(r);
			}
			noteTie(r, s.getItems());
			noteJournaled(r, s.getItems());
			for (int i : s.getItems())
			{
				tail.add(i);
			}
			maxPos = Math.max(maxPos, s.getPosition());
		}
		lastPosition.put(a, maxPos);
		Set<String> accts = cluster(Collections.singleton(a));
		if (wide)
		{
			rebuildCluster(accts);
			return;
		}
		if (tail.isEmpty())
		{
			return;
		}
		for (Set<Integer> comp : components(accts, tail))
		{
			Comp c = buildComponent(accts, comp);
			repair(c);
			reseed(c);
		}
	}

	/**
	 * Rebuilds the whole state of a set of accounts (closed under groups and transfers): drops their books, choices,
	 * index rows and hot transactions, scans their journals for items and choices, then replays one component at a time.
	 */
	private void rebuildCluster(Set<String> seed) throws IOException
	{
		boolean mine = earlyVoids == null;
		if (mine)
		{
			earlyVoids = new HashSet<>();
		}
		try
		{
			rebuildClusterScan(seed);
		}
		finally
		{
			if (mine)
			{
				earlyVoids = null;
			}
		}
	}

	private void rebuildClusterScan(Set<String> seed) throws IOException
	{
		invalidatePositions();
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
			todo = cluster(accts);
			todo.removeAll(accts);
		}
		// another account's transactions in these journals (derived from a fact of a group member): listed only when that
		// account is rebuilt here; otherwise its own state stands (its void may sit in a journal not read here)
		for (StoredRecord s : foreign)
		{
			if (accts.contains(((TransactionRecord) s.getRecord()).getAccount()))
			{
				noteJournaled(s.getRecord(), s.getItems());
			}
		}
		stats.rebuiltAccounts += accts.size();
		List<Set<Integer>> comps = components(accts, items);
		if (comps.size() <= 2)
		{
			for (Set<Integer> comp : comps)
			{
				Comp c = buildComponent(accts, comp);
				repair(c);
				reseed(c);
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

	/** Lines (estimated from the scan) a batched rebuild holds in memory at once. */
	private static final long BATCH_LINES = 25_000;
	/** Lines per item seen by the last scan (sizes the rebuild batches). */
	private final Map<Integer, Integer> scanCounts = new HashMap<>();

	private void rebuildBatch(Set<String> accts, List<Set<Integer>> comps) throws IOException
	{
		Map<Integer, Integer> compOf = new HashMap<>();
		List<List<Object[]>> lines = new ArrayList<>();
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
			store.loadItems(a, union, s -> {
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
						lines.get(c).add(new Object[]{a, idx, s});
						last = c;
					}
				}
			});
		}
		for (int c = 0; c < comps.size(); c++)
		{
			List<Object[]> mine = lines.get(c);
			lines.set(c, null);
			Comp built = buildComponent(accts, comps.get(c), mine);
			repair(built);
			reseed(built);
		}
	}

	/** Forgets everything the hot state holds for some accounts (before rescanning their journals). */
	private void dropAccountState(Set<String> accts)
	{
		invalidatePositions();
		Set<String> scopes = new HashSet<>();
		for (String a : accts)
		{
			scopes.add(hot.scopeFor(a));
		}
		// books of a scope no account has any more go too: a group change moves its members' units to the group's
		// scope, and the books under their old scope would otherwise stay (held twice, sold from the wrong one)
		Set<String> current = new HashSet<>();
		for (String a : accounts)
		{
			current.add(hot.scopeFor(a));
		}
		Set<String> keys = new HashSet<>();
		for (Book b : hot.books().values())
		{
			if (scopes.contains(b.scope) || !current.contains(b.scope))
			{
				keys.add(b.key());
			}
		}
		hot.dropBooks(keys);
		choices.removeIf(h -> accts.contains(h.account));
		dropAnswers();
		hotTx.values().removeIf(x -> accts.contains(x.getAccount()));
		hotSorted = null;
		hotItem.keySet().retainAll(hotTx.keySet());
		index.dropAccounts(accts);
	}

	/** Streams an account's journal: choices, hot-window trades and transactions, and the items it concerns. */
	private void scanAccount(String a, Set<Integer> items, List<StoredRecord> foreign) throws IOException
	{
		long[] maxPos = {lastPosition.getOrDefault(a, 0L)};
		Map<String, TransactionRecord> legless = new LinkedHashMap<>();
		store.loadAll(a, s -> {
			LedgerRecord r = s.getRecord();
			for (int i : s.getItems())
			{
				scanCounts.merge(i, 1, Integer::sum);
			}
			if (isLegacy(r))
			{
				if (legless((TransactionRecord) r))
				{
					legless.put(((TransactionRecord) r).getId(), (TransactionRecord) r);
				}
				noteTie(r, s.getItems());
			}
			else if (r instanceof VoidRecord)
			{
				legless.remove(((VoidRecord) r).getTransactionId());
			}
			if (r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof AccountRecord)
			{
				choices.add(new Held(a, s));
				hot.restoreChoice(r);
			}
			else if (r instanceof TradeRecord || (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE))
			{
				if (!(r instanceof TradeRecord) || s.getArrivedAt() >= hotStart)
				{
					hot.restoreChoice(r);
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
				if (((TransactionRecord) r).getClosedAt() >= hotStart)
				{
					foreign.add(s); // only the hot window is listed
				}
			}
			else
			{
				noteJournaled(r, s.getItems());
			}
			maxPos[0] = Math.max(maxPos[0], s.getPosition());
		});
		lastPosition.put(a, maxPos[0]);
		dirty.add(a);
		if (!accounts.contains(a))
		{
			accounts.add(a);
		}
		for (TransactionRecord x : legless.values())
		{
			index.add(x, 0, +1);
		}
	}

	// ------------------------------------------------------------------ legacy results (hybrid migration)

	/** Item sets tied together by multi-item legacy results (persisted in the engine state). */
	private final List<int[]> ties = new ArrayList<>();
	private final Set<String> tieKeys = new HashSet<>();

	private static boolean isLegacy(LedgerRecord r)
	{
		return r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() == com.flippingutilities.v2.model.Method.LEGACY;
	}

	private static boolean legless(TransactionRecord x)
	{
		return x.getInputs().isEmpty() && x.getOutputs().isEmpty() && x.getMakes().isEmpty();
	}

	private void noteTie(LedgerRecord r, int[] items)
	{
		if (isLegacy(r) && items.length > 1)
		{
			addTie(items);
		}
	}

	private void addTie(int[] items)
	{
		int[] t = items.clone();
		Arrays.sort(t);
		if (tieKeys.add(Arrays.toString(t)))
		{
			ties.add(t);
		}
	}

	// ================================================================== append

	private List<StoredRecord> doAppend(String account, List<? extends LedgerRecord> records, List<Long> arrivals,
		Map<String, String> remote) throws IOException
	{
		if (!accounts.contains(account))
		{
			accounts.add(account);
		}
		List<StoredRecord> journaled = new ArrayList<>();
		List<StoredRecord> pending = new ArrayList<>();
		for (int i = 0; i < records.size(); i++)
		{
			LedgerRecord r = records.get(i);
			long at = arrivals == null ? now() : arrivals.get(i);
			if (isLegacy(r) && legless((TransactionRecord) r))
			{
				// a numbers-only v1 result: reports only, no lot is touched
				pending.add(StoredRecord.of(at, new int[0], r));
				index.add((TransactionRecord) r, 0, +1);
				continue;
			}
			if ((r instanceof TransactionRecord && !isLegacy(r)) || r instanceof VoidRecord)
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
				journaled.addAll(flushPending(account, pending));
				journaled.addAll(store.appendProfile(Collections.singletonList(StoredRecord.of(at, new int[0], r))));
				Set<String> affected = cluster(Collections.singleton(account));
				affected.addAll(((GroupRecord) r).getMembers());
				Set<String> before = cluster(affected);
				noteGroup((GroupRecord) r);
				hot.restoreChoice(r);
				before.addAll(cluster(affected));
				rebuildCluster(before);
				continue;
			}
			if (r instanceof AccountRecord)
			{
				AccountRecord old = hot.accounts().get(((AccountRecord) r).getId());
				Long before = old == null ? null : old.getFrozenBefore();
				hot.restoreChoice(r);
				pending.add(StoredRecord.of(at, new int[0], r));
				if (!java.util.Objects.equals(before, ((AccountRecord) r).getFrozenBefore()))
				{
					// a new freeze cutover changes which outflows the engine matches: recalculate the accounts
					journaled.addAll(flushPending(account, pending));
					rebuildCluster(cluster(Collections.singleton(account)));
				}
				continue;
			}
			boolean recalc = r instanceof DecisionRecord || r instanceof PolicyRecord || hot.needsRecalculation(account, r);
			if (!recalc)
			{
				try
				{
					List<LedgerRecord> out = hot.apply(account, r, at);
					stats.hotCommands++;
					IndexMath.addLastCommand(index, hot);
					if (remote != null)
					{
						out = adoptRemote(hot, out, remote);
					}
					int[] tags = itemsOf(r, hot, null);
					pending.add(StoredRecord.of(at, tags, r));
					noteTie(r, tags);
					touched(tags);
					Map<String, int[]> voided = voidedItems(hot);
					for (LedgerRecord o : out)
					{
						int[] oi = itemsOf(o, hot, voided);
						touched(oi);
						pending.add(StoredRecord.of(at, oi, o));
					}
					continue;
				}
				catch (IllegalStateException e)
				{
					if (e.getMessage() == null || !e.getMessage().startsWith(STUB_RECALC))
					{
						throw e;
					}
					// the hot path needed a recalculation after all: the component path re-seeds the touched books
				}
			}
			journaled.addAll(flushPending(account, pending));
			doCommand(account, r, at, true, null, remote);
			journaled.addAll(lastJournaled);
		}
		journaled.addAll(flushPending(account, pending));
		publish();
		return journaled;
	}

	private List<StoredRecord> lastJournaled = Collections.emptyList();

	private List<StoredRecord> flushPending(String account, List<StoredRecord> pending) throws IOException
	{
		if (pending.isEmpty())
		{
			return Collections.emptyList();
		}
		List<StoredRecord> done = journal(account, new ArrayList<>(pending));
		pending.clear();
		return done;
	}

	private List<StoredRecord> journal(String account, List<StoredRecord> lines) throws IOException
	{
		if (lines.isEmpty())
		{
			return lines;
		}
		if (readOnly)
		{
			throw new IllegalStateException("read-only: another RuneLite client writes this profile's history");
		}
		List<StoredRecord> done = store.append(account, lines);
		for (StoredRecord s : done)
		{
			LedgerRecord r = s.getRecord();
			if (r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof AccountRecord)
			{
				choices.add(new Held(account, s));
			}
			noteJournaled(r, s.getItems());
			lastPosition.merge(account, s.getPosition(), Math::max);
		}
		dirty.add(account);
		return done;
	}

	/**
	 * While accounts are read one after the other (open, a cluster rebuild, a follow round): voids whose transaction
	 * wasn't read yet. A transaction derived from a group member's fact is journaled in that member's journal, and its
	 * repair voids it in the transaction's own account: read in the wrong order, the void would come first.
	 */
	private Set<String> earlyVoids;
	/**
	 * Following: voids read before their transaction, kept across rounds (a follower can read the void's journal after
	 * the writer appended it and the transaction's journal just before the writer appended that).
	 */
	private final Set<String> followVoids = new HashSet<>();

	private void noteJournaled(LedgerRecord r, int[] tags)
	{
		if (r instanceof TransactionRecord)
		{
			TransactionRecord x = (TransactionRecord) r;
			if (earlyVoids != null && earlyVoids.remove(x.getId()))
			{
				return; // voided in a journal read earlier
			}
			if (x.getClosedAt() >= hotStart)
			{
				hotPut(x);
				hotItem.put(x.getId(), itemOfRecord(x, tags));
			}
			else
			{
				hotRemove(x.getId());
				hotItem.remove(x.getId());
			}
		}
		else if (r instanceof VoidRecord)
		{
			String id = ((VoidRecord) r).getTransactionId();
			if (hotRemove(id) == null && earlyVoids != null)
			{
				earlyVoids.add(id);
			}
			hotItem.remove(id);
		}
	}

	private static List<LedgerRecord> adoptRemote(Ledger l, List<LedgerRecord> out, Map<String, String> remote)
	{
		List<LedgerRecord> res = new ArrayList<>(out.size());
		for (LedgerRecord r : out)
		{
			if (r instanceof TransactionRecord)
			{
				TransactionRecord x = (TransactionRecord) r;
				String id = remote.remove(Ledger.signature(x));
				if (id != null && !id.equals(x.getId()) && l.renameTx(x.getId(), id))
				{
					r = x.toBuilder().id(id).build();
				}
			}
			res.add(r);
		}
		return res;
	}

	// ================================================================== component path

	/** A ledger rebuilt from the full history of some items of some accounts. */
	private static final class Comp
	{
		final Ledger l;
		final Set<String> accounts;
		final Set<Integer> items;
		final Ledger.Reconcile rec;
		final Map<String, TransactionRecord> stored;
		final long loadMicros;
		final long replayMicros;

		Comp(Ledger l, Set<String> accounts, Set<Integer> items, Ledger.Reconcile rec, Map<String, TransactionRecord> stored,
			long loadMicros, long replayMicros)
		{
			this.l = l;
			this.accounts = accounts;
			this.items = items;
			this.rec = rec;
			this.stored = stored;
			this.loadMicros = loadMicros;
			this.replayMicros = replayMicros;
		}
	}

	private Comp buildComponent(Set<String> accts, Set<Integer> items) throws IOException
	{
		return buildComponent(accts, items, null);
	}

	/** @param preloaded the component's journal lines already read ({@code {account, account index, line}}), or null */
	private Comp buildComponent(Set<String> accts, Set<Integer> items, List<Object[]> preloaded) throws IOException
	{
		long t0 = System.nanoTime();
		stats.componentBuilds++;
		Ledger l = newLedger();
		for (GroupRecord g : hot.groups().values())
		{
			l.restoreChoice(g);
		}
		List<String> order = new ArrayList<>(new TreeSet<>(accts));
		List<Object[]> lines = preloaded != null ? preloaded : new ArrayList<>();
		Set<String> seen = new HashSet<>();
		if (preloaded != null)
		{
			for (Object[] o : preloaded)
			{
				seen.add(o[0] + "|" + ((StoredRecord) o[2]).getPosition());
			}
		}
		for (int ai = 0; preloaded == null && ai < order.size(); ai++)
		{
			String a = order.get(ai);
			int idx = ai;
			for (int item : items)
			{
				store.loadItem(a, item, s -> {
					if (seen.add(a + "|" + s.getPosition()))
					{
						lines.add(new Object[]{a, idx, s});
					}
				});
			}
		}
		for (Held h : choices)
		{
			if (relevant(h, accts, items) && seen.add(h.account + "|" + h.line.getPosition()))
			{
				int idx = order.indexOf(h.account);
				lines.add(new Object[]{h.account, idx < 0 ? order.size() : idx, h.line});
			}
		}
		// accounts that shared a group with these before it changed: their journals may hold these accounts'
		// transactions (derived from a former member's fact) and voids of them. The stored transactions are the same
		// whichever accounts are grouped now, or a rebuild adopts a voided id, or writes a copy of a live one.
		List<String> former = new ArrayList<>(new TreeSet<>(formerMembers(accts)));
		for (int fi = 0; fi < former.size(); fi++)
		{
			String a = former.get(fi);
			int idx = order.size() + 1 + fi;
			for (int item : items)
			{
				store.loadItem(a, item, s -> {
					LedgerRecord r = s.getRecord();
					boolean ours = r instanceof VoidRecord || (r instanceof TransactionRecord && !isLegacy(r)
						&& accts.contains(((TransactionRecord) r).getAccount()));
					if (ours && seen.add(a + "|" + s.getPosition()))
					{
						lines.add(new Object[]{a, idx, s});
					}
				});
			}
		}
		lines.sort(Comparator.<Object[]>comparingLong(o -> ((StoredRecord) o[2]).getArrivedAt())
			.thenComparingInt(o -> (Integer) o[1]).thenComparingLong(o -> ((StoredRecord) o[2]).getPosition()));
		stats.componentLines += lines.size();
		long t1 = System.nanoTime();
		Map<String, TransactionRecord> stored = new LinkedHashMap<>();
		// legacy results claim their units before anything is replayed: a group member's sale replayed earlier in
		// arrival order must not take units v1 already used (review L1)
		List<TransactionRecord> legacy = new ArrayList<>();
		for (Object[] o : lines)
		{
			LedgerRecord r = ((StoredRecord) o[2]).getRecord();
			if (isLegacy(r) && !legless((TransactionRecord) r))
			{
				legacy.add(withAccount((TransactionRecord) r, (String) o[0]));
			}
		}
		l.claimLegacy(legacy);
		// a void ends its transaction whatever the order: the replay goes by arrival time, and a void journaled after its
		// transaction can carry an earlier arrival (the late fact that caused it), or sit in another account's journal
		Set<String> voided = new HashSet<>();
		for (Object[] o : lines)
		{
			LedgerRecord r = ((StoredRecord) o[2]).getRecord();
			if (r instanceof VoidRecord)
			{
				voided.add(((VoidRecord) r).getTransactionId());
			}
		}
		// consecutive choices of one account and arrival (one command's batch) are applied together, as the command did
		List<LedgerRecord> run = new ArrayList<>();
		String runAccount = null;
		long runAt = 0;
		for (Object[] o : lines)
		{
			String a = (String) o[0];
			StoredRecord s = (StoredRecord) o[2];
			LedgerRecord r = s.getRecord();
			if (!run.isEmpty() && (!(r instanceof DecisionRecord) || !a.equals(runAccount) || s.getArrivedAt() != runAt)
				&& applies(r))
			{
				applyRun(l, runAccount, run, runAt);
			}
			if (r instanceof TransactionRecord)
			{
				if (!voided.contains(((TransactionRecord) r).getId()))
				{
					stored.put(((TransactionRecord) r).getId(), (TransactionRecord) r);
				}
				if (!isLegacy(r))
				{
					continue;
				}
			}
			if (r instanceof VoidRecord)
			{
				continue;
			}
			if (r instanceof SuggestionRecord || r instanceof UnknownRecord || r instanceof HeaderRecord || r instanceof GroupRecord
				|| (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() == Origin.ENGINE))
			{
				continue;
			}
			if (r instanceof DecisionRecord)
			{
				run.add(r);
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
				stats.skippedChoices++;
				log.debug("choice {} no longer applies: {}", r, e.getMessage());
			}
		}
		applyRun(l, runAccount, run, runAt);
		l.releaseClaims();
		Ledger.Reconcile rec = l.adoptStoredIds(stored.values());
		return new Comp(l, accts, items, rec, stored, (t1 - t0) / 1000, (System.nanoTime() - t1) / 1000);
	}

	/** Whether a component replay applies the line to its ledger (the others are derived or informational). */
	private static boolean applies(LedgerRecord r)
	{
		return !(r instanceof VoidRecord || r instanceof SuggestionRecord || r instanceof UnknownRecord
			|| r instanceof HeaderRecord || r instanceof GroupRecord
			|| (r instanceof TransactionRecord && !isLegacy(r))
			|| (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() == Origin.ENGINE));
	}

	/** A run of choices replayed together; a choice that no longer applies is skipped, as on its own. */
	private void applyRun(Ledger l, String account, List<LedgerRecord> run, long at)
	{
		if (run.isEmpty())
		{
			return;
		}
		l.applyAll(account, run, at, e -> {
			// refused before it changed anything: the line is skipped
			stats.skippedChoices++;
			log.debug("choice no longer applies: {}", e.getMessage());
		});
		run.clear();
	}

	private static boolean relevant(Held h, Set<String> accts, Set<Integer> items)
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
	private void repair(Comp c) throws IOException
	{
		if (c.rec.orphanIds.isEmpty() && c.rec.missing.isEmpty())
		{
			return;
		}
		if (readOnly)
		{
			// the writer journals the repair (or already did, in lines not followed yet): this view shows the derivation
			readOnlyDivergences++;

			log.debug("read-only: {} stored transactions not derived, {} missing, items {}", c.rec.orphanIds.size(),
				c.rec.missing.size(), c.items);
			return;
		}
		stats.repairs += c.rec.orphanIds.size() + c.rec.missing.size();
		if (c.stored.isEmpty())
		{
			// nothing stored yet (a converted journal's first open): the first derivation, not a divergence
			log.debug("ledger: {} transactions derived for the first time, items {}", c.rec.missing.size(), c.items);
		}
		else
		{
			log.warn("ledger repair: {} stored transactions no longer derived, {} missing, items {}", c.rec.orphanIds.size(),
				c.rec.missing.size(), c.items);
		}
		long now = now();
		Map<String, List<StoredRecord>> byAccount = new LinkedHashMap<>();
		for (String id : c.rec.orphanIds)
		{
			TransactionRecord x = c.stored.get(id);
			if (x != null && isLegacy(x))
			{
				// frozen v1 results are never voided by a repair (review L1): kept, and reported
				stats.keptLegacy++;
				log.warn("ledger repair: legacy result {} is no longer derived; kept as journaled", id);
				continue;
			}
			String a = x != null && x.getAccount() != null ? x.getAccount() : c.accounts.iterator().next();
			byAccount.computeIfAbsent(a, k -> new ArrayList<>()).add(StoredRecord.of(now, itemsOf(x, c.l, null),
				VoidRecord.builder().transactionId(id).at(now).reason("repair").build()));
		}
		for (TransactionRecord x : c.rec.missing)
		{
			String a = x.getAccount() != null ? x.getAccount() : c.accounts.iterator().next();
			byAccount.computeIfAbsent(a, k -> new ArrayList<>()).add(StoredRecord.of(now, itemsOf(x, c.l, null), x));
		}
		for (Map.Entry<String, List<StoredRecord>> e : byAccount.entrySet())
		{
			journal(e.getKey(), e.getValue());
		}
	}

	/** Replaces the hot ledger's books (and index rows) for a component with the component ledger's state. */
	private void reseed(Comp c)
	{
		invalidatePositions();
		Set<String> scopes = new HashSet<>();
		for (String a : c.accounts)
		{
			scopes.add(hot.scopeFor(a));
		}
		Set<String> keys = new HashSet<>(c.l.books().keySet());
		for (Book b : hot.books().values())
		{
			if (c.items.contains(b.item) && scopes.contains(b.scope))
			{
				keys.add(b.key());
			}
		}
		hot.dropBooks(keys);
		hot.seedLots(c.l.exportLots(keys));
		for (Ledger.ShortState s : c.l.exportShorts(keys))
		{
			hot.seedShort(s.tx, s.saleRef, s.account, s.item, s.qty, s.total, s.tax, s.orderTime, s.tieCreated);
		}
		for (Book b : c.l.exportBooks(keys))
		{
			hot.seedBook(b.scope, b.item, b.lastOutflow, b.lateFrom, b.lateAnchors);
		}
		for (TradeRecord t : c.l.trades().values())
		{
			if (t.getState() == com.flippingutilities.v2.model.TradeState.ACTIVE)
			{
				hot.restoreChoice(t);
			}
		}
		index.dropItems(c.accounts, c.items);
		IndexMath.addLedger(index, c.l, c.items, c.accounts);
		// the component read every journal line of its items (former group members' included): what it doesn't hold as
		// stored or derive is voided, even when the void sits in a journal a scan of the current group didn't read
		Set<String> derived = new HashSet<>();
		for (Tx t : c.l.activeTxs())
		{
			derived.add(t.id);
		}
		hotSorted = null;
		for (Iterator<Map.Entry<String, TransactionRecord>> it = hotTx.entrySet().iterator(); it.hasNext(); )
		{
			Map.Entry<String, TransactionRecord> e = it.next();
			Integer item = hotItem.get(e.getKey());
			if (item != null && c.items.contains(item) && c.accounts.contains(e.getValue().getAccount())
				&& !c.stored.containsKey(e.getKey()) && (readOnly || !derived.contains(e.getKey())))
			{
				it.remove();
				hotItem.remove(e.getKey());
			}
		}
		for (Tx t : c.l.activeTxs())
		{
			// read-only: only what the writer journaled is listed (it journals its own result of a divergence, with
			// other ids); held items and totals still come from this derivation
			if (t.closedAt >= hotStart && (!readOnly || c.stored.containsKey(t.id)))
			{
				hotTx.put(t.id, t.toRecord());
				hotItem.put(t.id, mainItem(t));
			}
		}
		dirty.addAll(c.accounts);
	}

	/**
	 * Runs one command on component ledgers. Facts and item-scoped choices run on one component; choices that concern
	 * no item (account-wide policies and rules) run on every component of the cluster.
	 */
	private Preview doCommand(String account, LedgerRecord r, long at, boolean commit, int[] hint, Map<String, String> remote)
		throws IOException
	{
		return doCommands(account, Collections.singletonList(r), at, commit, hint, remote);
	}

	/**
	 * Several choices of one account applied together, in order, on each component ledger they concern: one load and
	 * replay per component, so a preview of the batch is exactly what applying it does (review M17). All or nothing
	 * (see {@link #doCommands}).
	 */
	private Preview doBatch(String account, List<? extends LedgerRecord> rs, long at, boolean commit, int[] hint)
		throws IOException
	{
		return doCommands(account, rs, at, commit, hint, null);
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
	private Preview doCommands(String account, List<? extends LedgerRecord> rs, long at, boolean commit, int[] hint,
		Map<String, String> remote) throws IOException
	{
		invalidatePositions();
		Set<String> accts = cluster(Collections.singleton(account));
		Set<Integer> items = new TreeSet<>();
		List<int[]> recItems = new ArrayList<>(rs.size());
		boolean anyWide = false;
		for (LedgerRecord x : rs)
		{
			if (x instanceof DecisionRecord && ((DecisionRecord) x).getToAccount() != null)
			{
				accts.add(((DecisionRecord) x).getToAccount());
				accts = cluster(accts);
			}
			int[] its = itemsOf(x, hot, null);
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
			stats.wideCommands++;
			Set<Integer> all = scanItems(accts);
			all.addAll(items);
			comps = components(accts, all);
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
			for (Set<Integer> c : components(accts, items))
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
		Map<String, Long> merchStart = commit && wide ? new HashMap<>(hot.merchProgress()) : null;
		boolean[] listed = new boolean[rs.size()];
		try
		{
			for (Set<Integer> comp : comps)
			{
				allItems.addAll(comp);
				Comp c = buildComponent(accts, comp);
				load += c.loadMicros;
				replay += c.replayMicros;
				if (commit)
				{
					repair(c);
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
				Map<String, int[]> voided = voidedItems(c.l);
				if (remote != null)
				{
					out = adoptRemote(c.l, out, remote);
				}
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
						choiceLines[k] = StoredRecord.of(at, recItems.get(k).length == 0 ? new int[0] : itemsOf(x, c.l, null), x);
					}
				}
				State after = State.of(c.l);
				apply += (System.nanoTime() - t0) / 1000;
				records.addAll(out);
				for (LedgerRecord o : out)
				{
					if (o instanceof TransactionRecord)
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
				profit += after.profit - before.profit;
				uq += after.unresolvedQty - before.unresolvedQty;
				uv += after.unresolvedValue - before.unresolvedValue;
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
				if (commit)
				{
					List<StoredRecord> lines = new ArrayList<>();
					// a void the last command doesn't list (its source was deleted, e.g. a movement): index it under the
					// voided transaction's items from before the command, or per-item loads keep the transaction alive
					for (LedgerRecord o : out)
					{
						if (o instanceof VoidRecord && !voided.containsKey(((VoidRecord) o).getTransactionId()))
						{
							Tx x = before.tx.get(((VoidRecord) o).getTransactionId());
							if (x != null)
							{
								voided.put(x.id, itemsOfTx(x));
							}
						}
					}
					// the choices, then what they derived (a replay applies the run of choices together again)
					for (int k = 0; !wide && k < rs.size(); k++)
					{
						lines.add(StoredRecord.of(at, itemsOf(rs.get(k), c.l, null, tag), rs.get(k)));
					}
					for (LedgerRecord o : out)
					{
						lines.add(StoredRecord.of(at, itemsOf(o, c.l, voided), o));
					}
					journaled.addAll(journal(account, lines));
					Map<String, Long> merchBefore = new HashMap<>(hot.merchProgress());
					reseed(c);
					done.add(comp);
					for (Map.Entry<String, Long> e : after.merch.entrySet())
					{
						long delta = e.getValue() - before.merch.getOrDefault(e.getKey(), 0L);
						if (delta != 0)
						{
							hot.seedMerchProgress(e.getKey(), merchBefore.getOrDefault(e.getKey(), 0L) + delta);
						}
					}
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
				journaled.addAll(journal(account, lines));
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
			for (LedgerRecord x : rs)
			{
				if (x instanceof DecisionRecord || x instanceof PolicyRecord || x instanceof TradeRecord
					|| (x instanceof MovementRecord && ((MovementRecord) x).getOrigin() != Origin.ENGINE))
				{
					hot.restoreChoice(x);
				}
			}
			lastJournaled = journaled;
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
				Comp c = buildComponent(accts, comp);
				repair(c);
				reseed(c);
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
				hot.seedMerchProgress(e.getKey(), e.getValue());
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

	/** What a preview compares: transactions, profit, unresolved units and open lots of a ledger. */
	private static final class State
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

	// ================================================================== components

	/** account → every account it shared a group with, in any version of the groups (the profile journal). */
	private final Map<String, Set<String>> groupedOnce = new HashMap<>();

	private void noteGroup(GroupRecord g)
	{
		for (String m : g.getMembers())
		{
			groupedOnce.computeIfAbsent(m, k -> new HashSet<>()).addAll(g.getMembers());
		}
	}

	/** Accounts that were grouped with these (transitively) at some point and aren't now: empty unless a group shrank. */
	private Set<String> formerMembers(Set<String> accts)
	{
		Set<String> out = new LinkedHashSet<>(accts);
		List<String> todo = new ArrayList<>(accts);
		while (!todo.isEmpty())
		{
			for (String m : groupedOnce.getOrDefault(todo.remove(todo.size() - 1), Collections.emptySet()))
			{
				if (out.add(m))
				{
					todo.add(m);
				}
			}
		}
		out.removeAll(accts);
		out.retainAll(accounts);
		return out;
	}

	/** Accounts linked to the given ones by groups and transfer decisions. */
	private Set<String> cluster(Collection<String> seed)
	{
		Set<String> out = new LinkedHashSet<>(seed);
		boolean grew = true;
		while (grew)
		{
			grew = false;
			for (GroupRecord g : hot.groups().values())
			{
				boolean hit = false;
				for (String m : g.getMembers())
				{
					hit |= out.contains(m);
				}
				if (hit)
				{
					for (String m : g.getMembers())
					{
						grew |= out.add(m);
					}
				}
			}
			for (Held h : choices)
			{
				LedgerRecord r = h.line.getRecord();
				if (r instanceof DecisionRecord && ((DecisionRecord) r).getOp() == DecisionOp.TRANSFER
					&& ((DecisionRecord) r).getToAccount() != null)
				{
					String from = ((DecisionRecord) r).getAccount() != null ? ((DecisionRecord) r).getAccount() : h.account;
					String to = ((DecisionRecord) r).getToAccount();
					if (out.contains(from) || out.contains(to))
					{
						grew |= out.add(from);
						grew |= out.add(to);
					}
				}
			}
		}
		return out;
	}

	/** Splits items into components: items tied by a choice concerning several of them stay together. */
	private List<Set<Integer>> components(Set<String> accts, Set<Integer> items)
	{
		Map<Integer, Integer> parent = new HashMap<>();
		for (int i : items)
		{
			parent.put(i, i);
		}
		boolean grew = true;
		while (grew)
		{
			grew = false;
			for (Held h : choices)
			{
				int[] its = h.line.getItems();
				if (its.length < 2 || !relevantAccount(h, accts))
				{
					continue;
				}
				boolean hit = false;
				for (int i : its)
				{
					hit |= parent.containsKey(i);
				}
				if (!hit)
				{
					continue;
				}
				// register every item of the line before taking a root: its lowest item may not be in the set yet
				for (int i : its)
				{
					if (!parent.containsKey(i))
					{
						parent.put(i, i);
						grew = true;
					}
				}
				int root = find(parent, its[0]);
				for (int i : its)
				{
					int ri = find(parent, i);
					if (ri != root)
					{
						parent.put(ri, root);
					}
				}
			}
		}
		// multi-item legacy results tie their items too
		boolean tied = true;
		while (tied)
		{
			tied = false;
			for (int[] its : ties)
			{
				boolean hit = false;
				for (int i : its)
				{
					hit |= parent.containsKey(i);
				}
				if (!hit)
				{
					continue;
				}
				for (int i : its)
				{
					if (!parent.containsKey(i))
					{
						parent.put(i, i);
						tied = true;
					}
					int ri = find(parent, i);
					int root = find(parent, its[0]);
					if (ri != root)
					{
						parent.put(ri, root);
					}
				}
			}
		}
		Map<Integer, Set<Integer>> groups = new TreeMap<>();
		for (int i : parent.keySet())
		{
			groups.computeIfAbsent(find(parent, i), k -> new TreeSet<>()).add(i);
		}
		return new ArrayList<>(groups.values());
	}

	private static boolean relevantAccount(Held h, Set<String> accts)
	{
		LedgerRecord r = h.line.getRecord();
		return accts.contains(h.account) || (r instanceof DecisionRecord && ((DecisionRecord) r).getAccount() == null);
	}

	private static int find(Map<Integer, Integer> parent, int i)
	{
		int r = i;
		while (parent.get(r) != r)
		{
			r = parent.get(r);
		}
		parent.put(i, r);
		return r;
	}

	/** Every item the accounts' journals concern (streamed, nothing retained but the ids). */
	private Set<Integer> scanItems(Set<String> accts) throws IOException
	{
		Set<Integer> items = new TreeSet<>();
		for (String a : accts)
		{
			store.loadAll(a, s -> {
				if (s.getRecord() instanceof FillRecord || s.getRecord() instanceof MovementRecord)
				{
					for (int i : s.getItems())
					{
						items.add(i);
					}
				}
			});
		}
		return items;
	}

	// ================================================================== item tags

	private static int[] itemsOf(LedgerRecord r, Ledger ctx, Map<String, int[]> voided, int... extra)
	{
		Set<Integer> s = new TreeSet<>();
		if (extra != null)
		{
			for (int i : extra)
			{
				s.add(i);
			}
		}
		if (r instanceof FillRecord)
		{
			s.add(((FillRecord) r).getItemId());
		}
		else if (r instanceof TradeRecord)
		{
			s.add(((TradeRecord) r).getItemId());
		}
		else if (r instanceof MovementRecord)
		{
			s.add(((MovementRecord) r).getItemId());
		}
		else if (r instanceof SuggestionRecord)
		{
			s.add(((SuggestionRecord) r).getItemId());
		}
		else if (r instanceof PolicyRecord)
		{
			if (((PolicyRecord) r).getItemId() != null)
			{
				s.add(((PolicyRecord) r).getItemId());
			}
		}
		else if (r instanceof TransactionRecord)
		{
			TransactionRecord x = (TransactionRecord) r;
			for (List<Leg> legs : Arrays.asList(x.getInputs(), x.getOutputs(), x.getMakes()))
			{
				for (Leg l : legs)
				{
					Src src = ctx.source(l.getRef());
					if (src != null)
					{
						s.add(src.item);
					}
				}
			}
			addTree(s, x.getTree());
		}
		else if (r instanceof VoidRecord)
		{
			int[] v = voided == null ? null : voided.get(((VoidRecord) r).getTransactionId());
			if (v != null)
			{
				for (int i : v)
				{
					s.add(i);
				}
			}
		}
		else if (r instanceof DecisionRecord)
		{
			DecisionRecord d = (DecisionRecord) r;
			if (d.getItemId() != null)
			{
				s.add(d.getItemId());
			}
			List<String> refs = new ArrayList<>(d.getRefs());
			if (d.getRef() != null)
			{
				refs.add(d.getRef());
			}
			for (String ref : refs)
			{
				Src src = ctx.source(ref);
				if (src != null)
				{
					s.add(src.item);
				}
			}
			if (d.getTradeId() != null)
			{
				TradeRecord t = ctx.trades().get(d.getTradeId());
				if (t != null)
				{
					s.add(t.getItemId());
				}
			}
			addTree(s, d.getTree());
			if (d.getRule() != null && d.getRule().getWhen() != null && d.getRule().getWhen().getItems() != null)
			{
				s.addAll(d.getRule().getWhen().getItems());
			}
		}
		return s.stream().mapToInt(Integer::intValue).toArray();
	}

	private static void addTree(Set<Integer> s, RecipeNode n)
	{
		if (n == null)
		{
			return;
		}
		s.add(n.getItemId());
		if (n.getCoProducts() != null)
		{
			for (RecipeNode.CoProduct co : n.getCoProducts())
			{
				s.add(co.getItemId());
			}
		}
		if (n.getChildren() != null)
		{
			for (RecipeNode c : n.getChildren())
			{
				addTree(s, c);
			}
		}
	}

	/** Items of the transactions the last command voided (their records are gone from the ledger by then). */
	private static Map<String, int[]> voidedItems(Ledger l)
	{
		Map<String, int[]> out = new HashMap<>();
		for (Tx t : l.lastRemoved())
		{
			out.put(t.id, itemsOfTx(t));
		}
		return out;
	}

	/** Item a transaction is reported under: its recipe's product, else its first output's (or input's) item. */
	private static int mainItem(Tx t)
	{
		if (t.tree != null)
		{
			return t.tree.getItemId();
		}
		List<Tx.L> legs = !t.out.isEmpty() ? t.out : t.in;
		return legs.isEmpty() ? 0 : legs.get(0).src.item;
	}

	private static int[] itemsOfTx(Tx t)
	{
		Set<Integer> s = new TreeSet<>();
		for (List<Tx.L> legs : Arrays.asList(t.in, t.out, t.mk))
		{
			for (Tx.L x : legs)
			{
				s.add(x.src.item);
			}
		}
		addTree(s, t.tree);
		return s.stream().mapToInt(Integer::intValue).toArray();
	}

	// ================================================================== snapshot and reports

	/**
	 * Open lots per account and item as of the last snapshot, with their aggregates (held, cost, unknown-cost units,
	 * held since, units per pool). Rebuilding them from every open lot of the hot ledger took ~35 ms on the largest
	 * corpus history (26k lots, sorted) after every command, most of the ledger thread's time per trade (perf
	 * follow-up). The in-order hot path only changes the books of the items it journals, so the next snapshot redoes
	 * those items only; anything else (open, rebuild, recalculation, reseed) drops the cache and the next snapshot
	 * redoes everything.
	 */
	private Map<String, Map<Integer, OpenAgg>> openCache;
	private final Set<Integer> openDirty = new HashSet<>();

	private static final class OpenAgg
	{
		/** Lot order. Never changed once the aggregate is built (snapshots share it). */
		final List<Ledger.OpenUnits> lots;
		/** held, cost, unknown-cost units, held since, then units per pool (flip, merch, personal). */
		final long[] a = {0, 0, 0, Long.MAX_VALUE, 0, 0, 0};
		/** Units and known value per pool (every pool, by ordinal), for the holdings. */
		final long[] byPool = new long[POOLS.length * 2];

		OpenAgg()
		{
			lots = new ArrayList<>();
		}

		/** A compact book's lots, read lazily (Ledger.StubLots). */
		OpenAgg(List<Ledger.OpenUnits> lots)
		{
			this.lots = lots;
		}
	}

	private static final Pool[] POOLS = Pool.values();

	private void invalidatePositions()
	{
		openCache = null;
		openDirty.clear();
	}

	private void touched(int[] items)
	{
		if (openCache != null)
		{
			for (int i : items)
			{
				openDirty.add(i);
			}
		}
	}

	private static final Comparator<Ledger.OpenUnits> LOT_ORDER = Comparator.comparingLong((Ledger.OpenUnits u) -> u.orderTime)
		.thenComparing(u -> u.ref).thenComparingLong(u -> u.from);

	private static void addLot(Map<String, Map<Integer, OpenAgg>> m, Ledger.OpenUnits u)
	{
		OpenAgg g = m.computeIfAbsent(u.account, k -> new TreeMap<>()).computeIfAbsent(u.itemId, k -> new OpenAgg());
		count(g, u);
		g.lots.add(u);
	}

	private static void count(OpenAgg g, Ledger.OpenUnits u)
	{
		long[] a = g.a;
		Long v = u.value();
		a[0] += u.qty();
		if (v == null)
		{
			a[2] += u.qty();
		}
		else
		{
			a[1] += v;
		}
		a[3] = Math.min(a[3], u.orderTime);
		int p = u.pool == null ? 0 : u.pool.ordinal();
		a[4 + Math.min(p, 2)] += u.qty();
		int hp = (u.pool == null ? Pool.FLIP : u.pool).ordinal();
		g.byPool[2 * hp] += u.qty();
		g.byPool[2 * hp + 1] += v == null ? 0 : v;
	}

	/** Adds open lots (some items, or all when null) of the hot ledger; compact books stay lazy lists. */
	private void addOpenLots(Map<String, Map<Integer, OpenAgg>> m, Set<Integer> items)
	{
		List<Ledger.OpenUnits> open = new ArrayList<>();
		List<Ledger.StubLots> compact = new ArrayList<>();
		hot.openLotsForSnapshot(items, open, compact);
		open.sort(LOT_ORDER);
		for (Ledger.OpenUnits u : open)
		{
			addLot(m, u);
		}
		for (Ledger.StubLots lots : compact)
		{
			if (lots.isEmpty())
			{
				continue;
			}
			Map<Integer, OpenAgg> byItem = m.computeIfAbsent(lots.account(), k -> new TreeMap<>());
			OpenAgg prev = byItem.get(lots.item);
			OpenAgg g = new OpenAgg(lots);
			if (prev != null)
			{
				// not expected (a single-account book holds all of the account's units of the item): merge as objects
				List<Ledger.OpenUnits> all = new ArrayList<>(prev.lots);
				all.addAll(lots);
				all.sort(LOT_ORDER);
				g = new OpenAgg();
				for (Ledger.OpenUnits u : all)
				{
					count(g, u);
					g.lots.add(u);
				}
			}
			else
			{
				for (Ledger.OpenUnits u : lots)
				{
					count(g, u);
				}
			}
			byItem.put(lots.item, g);
		}
	}

	/** The open lots per account and item, from the cache when only some items changed since the last snapshot. */
	private Map<String, Map<Integer, OpenAgg>> openByPosition()
	{
		if (openCache == null)
		{
			Map<String, Map<Integer, OpenAgg>> m = new TreeMap<>();
			addOpenLots(m, null);
			openCache = m;
		}
		else if (!openDirty.isEmpty())
		{
			for (Map<Integer, OpenAgg> byItem : openCache.values())
			{
				byItem.keySet().removeAll(openDirty);
			}
			addOpenLots(openCache, openDirty);
			openCache.values().removeIf(Map::isEmpty);
			if (CHECK_SNAPSHOTS)
			{
				checkOpenCache();
			}
		}
		openDirty.clear();
		return openCache;
	}

	/** Tests: every incremental snapshot is compared with one rebuilt from every open lot. */
	static final boolean CHECK_SNAPSHOTS = Boolean.getBoolean("flipping.v2.checkSnapshots");

	private void checkOpenCache()
	{
		// the full rebuild takes every lot as an object (no lazy lists): the incremental path is checked against it
		List<Ledger.OpenUnits> open = hot.openLots();
		open.sort(LOT_ORDER);
		Map<String, Map<Integer, OpenAgg>> full = new TreeMap<>();
		for (Ledger.OpenUnits u : open)
		{
			addLot(full, u);
		}
		String a = describe(full), b = describe(openCache);
		if (!a.equals(b))
		{
			throw new IllegalStateException("incremental snapshot differs from a full one:\n" + b + "\nvs\n" + a);
		}
	}

	private static String describe(Map<String, Map<Integer, OpenAgg>> m)
	{
		StringBuilder sb = new StringBuilder();
		m.forEach((acct, items) -> items.forEach((item, g) ->
		{
			sb.append(acct).append('#').append(item).append(Arrays.toString(g.a));
			for (Ledger.OpenUnits u : g.lots)
			{
				sb.append(' ').append(u.ref).append('[').append(u.from).append(',').append(u.to).append(')').append(u.pool)
					.append('@').append(u.availableAt);
			}
			sb.append('\n');
		}));
		return sb.toString();
	}

	private LedgerSnapshot publish()
	{
		long now = now();
		Map<String, Map<Integer, LedgerPosition.LedgerPositionBuilder>> pos = new TreeMap<>();
		Map<String, Map<Integer, long[]>> agg = new HashMap<>();
		Map<String, Map<Pool, long[]>> holdings = new TreeMap<>();
		for (Map.Entry<String, Map<Integer, OpenAgg>> ae : openByPosition().entrySet())
		{
			String account = ae.getKey();
			for (Map.Entry<Integer, OpenAgg> ie : ae.getValue().entrySet())
			{
				int itemId = ie.getKey();
				OpenAgg g = ie.getValue();
				pos.computeIfAbsent(account, k -> new TreeMap<>()).put(itemId,
					LedgerPosition.builder().accountId(account).itemId(itemId).openLots(Collections.unmodifiableList(g.lots)));
				agg.computeIfAbsent(account, k -> new HashMap<>()).put(itemId, g.a);
				for (int p = 0; p < POOLS.length; p++)
				{
					if (g.byPool[2 * p] == 0 && g.byPool[2 * p + 1] == 0)
					{
						continue;
					}
					long[] h = holdings.computeIfAbsent(account, k -> new EnumMap<>(Pool.class))
						.computeIfAbsent(POOLS[p], k -> new long[2]);
					h[0] += g.byPool[2 * p];
					h[1] += g.byPool[2 * p + 1];
				}
			}
		}
		// per account: one account's position never shows another account's last sale
		Map<String, Map<Integer, TransactionRecord>> lastByItem = new HashMap<>();
		if (hotSorted == null)
		{
			hotSorted = new ArrayList<>(hotTx.values());
			hotSorted.sort(HOT_ORDER);
		}
		else if (CHECK_SNAPSHOTS)
		{
			List<TransactionRecord> sorted = new ArrayList<>(hotTx.values());
			sorted.sort(HOT_ORDER);
			if (!sorted.equals(hotSorted))
			{
				throw new IllegalStateException("hot transactions out of order: " + hotSorted.size() + " kept, " + sorted.size() + " hot");
			}
		}
		List<TransactionRecord> recent = new ArrayList<>(hotSorted);
		List<TransactionRecord> session = new ArrayList<>();
		Map<String, long[]> sessionTotals = new TreeMap<>();
		for (TransactionRecord x : recent)
		{
			int item = itemOfRecord(x);
			lastByItem.computeIfAbsent(x.getAccount(), k -> new HashMap<>()).put(item, x);
			if (x.getClosedAt() >= sessionStart)
			{
				session.add(x);
				long[] t = sessionTotals.computeIfAbsent(x.getAccount(), k -> new long[3]);
				t[0]++;
				if (x.getProfit() == null)
				{
					t[2]++;
				}
				else
				{
					t[1] += x.getProfit();
				}
			}
		}
		Map<String, Map<Integer, LedgerPosition>> positions = new TreeMap<>();
		Pool[] pools = Pool.values();
		for (Map.Entry<String, Map<Integer, LedgerPosition.LedgerPositionBuilder>> e : pos.entrySet())
		{
			Map<Integer, LedgerPosition> m = new TreeMap<>();
			for (Map.Entry<Integer, LedgerPosition.LedgerPositionBuilder> pe : e.getValue().entrySet())
			{
				long[] a = agg.get(e.getKey()).get(pe.getKey());
				int item = pe.getKey();
				LedgerPosition.LedgerPositionBuilder b = pe.getValue().heldQty(a[0]).costTotal(a[1]).unknownCostQty(a[2])
					.heldSince(a[0] > 0 ? a[3] : null);
				for (int i = 0; i < Math.min(3, pools.length); i++)
				{
					if (a[4 + i] > 0)
					{
						b.pool(pools[i], a[4 + i]);
					}
				}
				long known = a[0] - a[2];
				if (known > 0)
				{
					b.breakEven(breakEven(item, a[1], known, now));
				}
				Long price = opt.getPrices().unitValue(item, now);
				if (price != null && a[0] > 0 && a[2] == 0)
				{
					b.valueNow(price);
					b.profitIfSoldNow(a[0] * (price - Tax.taxFor(item, price, now)) - a[1]);
				}
				else if (price != null)
				{
					b.valueNow(price);
				}
				b.lastSale(lastByItem.getOrDefault(e.getKey(), Collections.emptyMap()).get(item));
				m.put(item, b.build());
			}
			positions.put(e.getKey(), Collections.unmodifiableMap(m));
		}
		Map<String, long[]> unresolved = new TreeMap<>();
		Map<String, Map<Integer, long[]>> activity = new TreeMap<>();
		for (Map.Entry<Long, long[]> e : index.rows.entrySet())
		{
			long[] v = e.getValue();
			String acct = index.accountOf(e.getKey());
			if (v[IndexMath.MISSING_QTY] != 0)
			{
				long[] u = unresolved.computeIfAbsent(acct, k -> new long[2]);
				u[0] += v[IndexMath.MISSING_QTY];
				u[1] += v[IndexMath.MISSING_PROCEEDS];
			}
			if (v[IndexMath.COUNT] == 0 && v[IndexMath.MISSING_QTY] == 0)
			{
				continue;
			}
			long[] act = activity.computeIfAbsent(acct, k -> new HashMap<>())
				.computeIfAbsent(IndexMath.Acc.itemOf(e.getKey()), k -> new long[4]);
			act[LedgerSnapshot.ACT_COUNT] += v[IndexMath.COUNT];
			act[LedgerSnapshot.ACT_MISSING_QTY] += v[IndexMath.MISSING_QTY];
			act[LedgerSnapshot.ACT_MISSING_PROCEEDS] += v[IndexMath.MISSING_PROCEEDS];
			act[LedgerSnapshot.ACT_LAST_MONTH] = Math.max(act[LedgerSnapshot.ACT_LAST_MONTH], IndexMath.Acc.monthOf(e.getKey()));
		}
		Map<String, Map<Integer, long[]>> activityView = new TreeMap<>();
		activity.forEach((k, v) -> activityView.put(k, Collections.unmodifiableMap(v)));
		LedgerSnapshot s = new LedgerSnapshot(++generation, now, sessionStart, Collections.unmodifiableMap(positions),
			Collections.unmodifiableMap(holdings), Collections.unmodifiableList(session), Collections.unmodifiableMap(sessionTotals),
			Collections.unmodifiableMap(unresolved), Collections.unmodifiableList(hot.suggestions()),
			Collections.unmodifiableList(recent), Collections.unmodifiableMap(activityView), answers());
		snapshot = s;
		for (Consumer<LedgerSnapshot> l : listeners)
		{
			try
			{
				l.accept(s);
			}
			catch (RuntimeException e)
			{
				log.warn("ledger snapshot listener failed", e);
			}
		}
		return s;
	}

	/** Puts a hot transaction, keeping {@link #hotSorted} in order. */
	private void hotPut(TransactionRecord x)
	{
		TransactionRecord old = hotTx.put(x.getId(), x);
		if (hotSorted == null || old != null && !unsort(old))
		{
			return;
		}
		int i = Collections.binarySearch(hotSorted, x, HOT_ORDER);
		hotSorted.add(i < 0 ? -i - 1 : i, x);
	}

	private TransactionRecord hotRemove(String id)
	{
		TransactionRecord old = hotTx.remove(id);
		if (old != null && hotSorted != null)
		{
			unsort(old);
		}
		return old;
	}

	/** Takes a transaction out of {@link #hotSorted}; false (and a sort on the next publish) when it is not found. */
	private boolean unsort(TransactionRecord old)
	{
		int i = Collections.binarySearch(hotSorted, old, HOT_ORDER);
		if (i < 0 || hotSorted.get(i) != old)
		{
			hotSorted = null;
			return false;
		}
		hotSorted.remove(i);
		return true;
	}

	private int itemOfRecord(TransactionRecord x)
	{
		Integer known = hotItem.get(x.getId());
		return known != null ? known : itemOfRecord(x, null);
	}

	/** Item of a transaction: its recipe's product, else its first output's (or input's) source, else its line's tags. */
	private int itemOfRecord(TransactionRecord x, int[] tags)
	{
		if (x.getTree() != null)
		{
			return x.getTree().getItemId();
		}
		List<Leg> legs = !x.getOutputs().isEmpty() ? x.getOutputs() : x.getInputs();
		if (!legs.isEmpty())
		{
			Src s = hot.source(legs.get(0).getRef());
			if (s != null)
			{
				return s.item;
			}
		}
		return tags != null && tags.length > 0 && !legs.isEmpty() ? tags[0] : 0;
	}

	/** Lowest unit price p with p − tax(p) ≥ ⌈cost / qty⌉. */
	static long breakEven(int item, long cost, long qty, long at)
	{
		long avg = (cost + qty - 1) / qty;
		long lo = Math.max(0, avg);
		long hi = Math.max(lo, avg + avg / 10 + 5_000_001L);
		while (lo < hi)
		{
			long mid = lo + (hi - lo) / 2;
			if (mid - Tax.taxFor(item, mid, at) >= avg)
			{
				hi = mid;
			}
			else
			{
				lo = mid + 1;
			}
		}
		return lo;
	}

	private PeriodTotals doTotals(long fromMs, long toMs, Set<String> accts) throws IOException
	{
		int fm = IndexMath.epochMonth(fromMs);
		int tm = IndexMath.epochMonth(toMs - 1);
		Map<Long, long[]> acc = new HashMap<>();
		// whole months from the index
		for (Map.Entry<Long, long[]> e : index.rows.entrySet())
		{
			int m = IndexMath.Acc.monthOf(e.getKey());
			if (m < fm || m > tm || (accts != null && !accts.contains(index.accountOf(e.getKey()))))
			{
				continue;
			}
			boolean partial = (m == fm && fromMs > monthStart(m)) || (m == tm && toMs < monthStart(m + 1));
			if (partial)
			{
				continue;
			}
			acc.put(e.getKey(), e.getValue().clone());
		}
		// partial months from the transactions
		boolean disk = false;
		Set<Integer> partialMonths = new TreeSet<>();
		if (fromMs > monthStart(fm))
		{
			partialMonths.add(fm);
		}
		if (toMs < monthStart(tm + 1))
		{
			partialMonths.add(tm);
		}
		IndexMath.Acc rows = new IndexMath.Acc();
		for (int m : partialMonths)
		{
			long a = Math.max(fromMs, monthStart(m));
			long b = Math.min(toMs, monthStart(m + 1));
			Collection<TransactionRecord> source;
			Map<String, Integer> partialItems = null;
			if (monthStart(m) >= hotStart)
			{
				source = hotTx.values();
			}
			else
			{
				disk = true;
				Map<String, TransactionRecord> loaded = new HashMap<>();
				Map<String, Integer> loadedItem = new HashMap<>();
				for (String acct : accts == null ? accounts : accts)
				{
					store.loadSettling(acct, IndexMath.yearMonth(m), IndexMath.yearMonth(IndexMath.epochMonth(now())), a, b, s -> {
						if (s.getRecord() instanceof TransactionRecord)
						{
							TransactionRecord x = (TransactionRecord) s.getRecord();
							loaded.put(x.getId(), x);
							loadedItem.put(x.getId(), itemOfRecord(x, s.getItems()));
						}
						else if (s.getRecord() instanceof VoidRecord)
						{
							loaded.remove(((VoidRecord) s.getRecord()).getTransactionId());
						}
					});
				}
				source = loaded.values();
				partialItems = loadedItem;
			}
			for (TransactionRecord x : source)
			{
				if (x.getClosedAt() >= a && x.getClosedAt() < b && (accts == null || accts.contains(x.getAccount())))
				{
					Integer item = partialItems == null ? null : partialItems.get(x.getId());
					long[] r = rows.rows.computeIfAbsent(rows.key(m, x.getAccount(), item != null ? item : itemOfRecord(x),
						x.getType(), x.getPool()),
						k -> new long[IndexMath.WIDTH]);
					r[IndexMath.COUNT]++;
					long q = 0;
					for (Leg l : x.getOutputs())
					{
						q += l.qty();
					}
					r[IndexMath.QTY] += q;
					r[IndexMath.PROCEEDS] += x.getProceeds() == null ? 0 : x.getProceeds();
					r[IndexMath.TAX] += x.getTax();
					if (x.getProfit() == null)
					{
						r[IndexMath.UNKNOWN]++;
					}
					else
					{
						r[IndexMath.COST] += x.getCost() == null ? 0 : x.getCost();
						r[IndexMath.PROFIT] += x.getProfit();
					}
				}
			}
		}
		long[] total = new long[IndexMath.WIDTH];
		Map<Integer, long[]> byItem = new TreeMap<>();
		Map<TxKind, long[]> byKind = new EnumMap<>(TxKind.class);
		Map<Pool, long[]> byPool = new EnumMap<>(Pool.class);
		Map<String, long[]> byAccount = new TreeMap<>();
		List<Object[]> all = new ArrayList<>();
		for (Map.Entry<Long, long[]> e : acc.entrySet())
		{
			all.add(new Object[]{e.getKey(), index.accountOf(e.getKey()), e.getValue()});
		}
		for (Map.Entry<Long, long[]> e : rows.rows.entrySet())
		{
			all.add(new Object[]{e.getKey(), rows.accountOf(e.getKey()), e.getValue()});
		}
		for (Object[] o : all)
		{
			long k = (Long) o[0];
			long[] v = (long[]) o[2];
			add(total, v);
			add(byItem.computeIfAbsent(IndexMath.Acc.itemOf(k), x -> new long[IndexMath.WIDTH]), v);
			TxKind kind = IndexMath.Acc.kindOf(k);
			if (kind != null)
			{
				add(byKind.computeIfAbsent(kind, x -> new long[IndexMath.WIDTH]), v);
			}
			Pool pool = IndexMath.Acc.poolOf(k);
			if (pool != null)
			{
				add(byPool.computeIfAbsent(pool, x -> new long[IndexMath.WIDTH]), v);
			}
			add(byAccount.computeIfAbsent((String) o[1], x -> new long[IndexMath.WIDTH]), v);
		}
		return new PeriodTotals(fromMs, toMs, PeriodTotals.Row.of(total), rowsOf(byItem), rowsOf(byKind), rowsOf(byPool),
			rowsOf(byAccount), disk);
	}

	private static void add(long[] into, long[] v)
	{
		for (int i = 0; i < into.length; i++)
		{
			into[i] += v[i];
		}
	}

	private static <K> Map<K, PeriodTotals.Row> rowsOf(Map<K, long[]> m)
	{
		Map<K, PeriodTotals.Row> out = m instanceof EnumMap ? new LinkedHashMap<>() : new TreeMap<>();
		for (Map.Entry<K, long[]> e : m.entrySet())
		{
			out.put(e.getKey(), PeriodTotals.Row.of(e.getValue()));
		}
		return Collections.unmodifiableMap(out);
	}

	private static long monthStart(int epochMonth)
	{
		return IndexMath.yearMonth(epochMonth).atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
	}

	// ================================================================== test hooks

	/** Hot ledger (tests: invariants, memory). Ledger thread only. */
	Ledger hotLedger()
	{
		return hot;
	}

	/** Index rows of an account (tests). */
	List<DerivedState.MonthItemTotals> indexRows(String account)
	{
		return index.build(account);
	}
}
