package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Shares;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The v2 matching core (docs/v2/records.md): facts and choices in, locked transactions out.
 *
 * <p>Not thread-safe: owned by the ledger thread ({@link LedgerEngine}). One instance holds the books it was given;
 * the engine gives it either everything (rebuild, tests) or the hot state plus hydrated books.</p>
 *
 * <p>How it matches:</p>
 * <ul>
 *   <li><b>In order</b> (the common case): a fact later than every outflow already matched in its book is processed
 *   at the frontier: an inflow becomes a lot (or is used up by a consumed rule, or closes open shorts), an outflow is
 *   matched by causal FIFO over its sell pools.</li>
 *   <li><b>Recalculation</b> ({@link Rematcher#rematch}): every non-legacy transaction of the affected books from an
 *   order key on is released, lots are restored to their state at that key, decisions' explicit units are
 *   <b>reserved</b> first and the events are replayed in time order (reservations → causal FIFO). The result is
 *   diffed against what was active: identical transactions keep their id (nothing journaled), the rest is voided /
 *   written. Decisions, reverts, policies, rules and late data within the auto window all go through this one path,
 *   so undo restores exactly and a rematch equals the time-ordered replay.</li>
 *   <li><b>Late data beyond the window</b>: known pairings stay; a late inflow funds missing buys after it and a
 *   rematch suggestion is raised.</li>
 * </ul>
 *
 * <p>This class is the facade: commands, queries and what the engine seeds and exports. The work is done by its parts
 * (package-private, one concern each): {@link LedgerState} (shared maps), {@link LotIndex} (open lots),
 * {@link DecisionIndex}, {@link Policies} (pools, rules, trade flags), {@link Sources} (lookup and compact stub books),
 * {@link Transactions} (lifecycle and commit), {@link LegacyFreeze} (frozen v1 results), {@link Matcher} and
 * {@link RecipeMatcher} (matching at the frontier), {@link Rematcher} (recalculation), {@link Choices} (decisions and
 * policies), {@link Facts} (trades, fills, movements), {@link LedgerBatch} ({@link #applyAll}) with
 * {@link LedgerUndo}, and {@link Reconciler} (content keys, stored ids).</p>
 */
public final class Ledger
{
	public static final long DAY_MS = 86_400_000L;
	public static final String PV_FIFO = "fifo@1";
	public static final String PV_SHORT = "short@1";

	// The parts of the ledger, each built on the ones above it. All of them, like the ledger, belong to the ledger
	// thread (not thread-safe).
	/** The maps the parts share: facts, choices, books, sources, active transactions, per-command scratch. */
	final LedgerState state;
	private final LotIndex lots;
	final DecisionIndex decisionIndex;
	private final Policies policies;
	final Sources sources;
	private final Reconciler reconciler;
	private final Transactions txs;
	private final LegacyFreeze legacy;
	private final Matcher matcher;
	private final RecipeMatcher recipes;
	final Rematcher rematcher;
	private final Choices choices;
	private final LedgerBatch batches;
	private final Facts facts;
	public final Stats stats;

	public static final class Stats
	{
		public long facts;
		public long fastPath;
		public long lateAuto;
		public long lateLocked;
		public long rematches;
		public long replayedEvents;
		public long gapFills;
		/** Units recipe nodes with explicit lots took from FIFO because their refs no longer held them. */
		public long explicitShort;
		/** Runs of a batch applied with one recalculation ({@link #applyAll}). */
		public long sharedRecalculations;
		/** Event runs whose one recalculation changed other transactions: applied again one line at a time. */
		public long runFallbacks;
	}

	public Ledger()
	{
		this(DAY_MS, IdSource.random(), PriceSource.NONE);
	}

	public Ledger(long autoRematchWindowMs, IdSource ids, PriceSource prices)
	{
		state = new LedgerState(autoRematchWindowMs, ids, prices);
		stats = state.stats;
		lots = new LotIndex(state);
		decisionIndex = new DecisionIndex(state);
		policies = new Policies(state, decisionIndex);
		sources = new Sources(state, lots);
		reconciler = new Reconciler(state);
		txs = new Transactions(state, lots, sources);
		legacy = new LegacyFreeze(state, lots, sources);
		matcher = new Matcher(state, lots, sources, decisionIndex, policies, txs, legacy);
		recipes = matcher.recipes;
		rematcher = new Rematcher(state, lots, sources, decisionIndex, policies, txs, matcher, recipes, legacy);
		choices = new Choices(state, sources, decisionIndex, policies, rematcher);
		batches = new LedgerBatch(this, state, decisionIndex, txs, rematcher, choices);
		facts = new Facts(state, lots, sources, decisionIndex, policies, legacy, matcher, rematcher);
	}

	// ================================================================== commands

	/** Whether trying a refused choice again can give another answer. False only when it certainly can't. */
	boolean worthTrying(String id)
	{
		LedgerState.Unfunded u = state.unfunded.get(id);
		return u == null || u.changed;
	}

	/** The arrival the line of a choice carries, when it is applied at another time (a replay). */
	void arrives(String id, long arrivedAt)
	{
		state.arrivalOf.put(id, arrivedAt);
	}

	/**
	 * Applies one journal line (a fact or a choice) that arrived at {@code arrivedAt}. Returns the records the engine
	 * derived (voids, engine movements, transactions), to be journaled right after the line. Transactions/voids in the
	 * input are ignored (they are this engine's own output). Throws {@link LedgerException} for a decision that cannot
	 * apply; then nothing changed.
	 *
	 * @param journalAccount the account whose journal the line belongs to (fills in a missing {@code ac})
	 */
	public List<LedgerRecord> apply(String journalAccount, LedgerRecord r, long arrivedAt)
	{
		state.begin(arrivedAt);
		try
		{
			dispatch(journalAccount, r, arrivedAt);
		}
		catch (LedgerException e)
		{
			if (!state.cmdCreated.isEmpty() || !state.cmdDeactivated.isEmpty())
			{
				// never let a caller skip a refused line and go on with a half-applied ledger (review P2)
				throw new IllegalStateException("ledger left half-applied by a refused line: " + e.getMessage(), e);
			}
			throw e;
		}
		return txs.commit();
	}

	// ------------------------------------------------------------------ batches

	/**
	 * Applies lines in order with the same result as {@link #apply} on each one after the other, and returns what they
	 * derived. Decisions whose recalculations can be shared run one recalculation for the whole run instead of one each:
	 * a bulk answer writes hundreds of decisions on one item, and one recalculation each cost decisions × lots.
	 * How decisions share a recalculation: {@link LedgerBatch}. Transactions released and re-made identically keep
	 * their ids, as in one command; a transaction only an intermediate line would have made is never written.
	 *
	 * @param refused null: a refused line throws {@link LedgerException} (the lines before it stay applied, as with a
	 *                loop of {@link #apply}); else the line is skipped (nothing of it changed) and handed to it
	 */
	public List<LedgerRecord> applyAll(String journalAccount, List<? extends LedgerRecord> rs, long arrivedAt,
		java.util.function.BiConsumer<LedgerRecord, LedgerException> refused)
	{
		return batches.applyAll(journalAccount, rs, arrivedAt, refused);
	}

	private void dispatch(String journalAccount, LedgerRecord r, long arrivedAt)
	{
		if (r instanceof FillRecord)
		{
			facts.onFill(withAccount((FillRecord) r, journalAccount), arrivedAt);
		}
		else if (r instanceof TradeRecord)
		{
			facts.onTrade(withAccount((TradeRecord) r, journalAccount));
		}
		else if (r instanceof MovementRecord)
		{
			facts.onMovement(withAccount((MovementRecord) r, journalAccount), arrivedAt);
		}
		else if (r instanceof DecisionRecord)
		{
			choices.onDecision(withAccount((DecisionRecord) r, journalAccount));
		}
		else if (r instanceof PolicyRecord)
		{
			choices.onPolicy(withAccount((PolicyRecord) r, journalAccount));
		}
		else if (r instanceof AccountRecord)
		{
			if (LegacyFreeze.stale((AccountRecord) r, state.accounts.get(((AccountRecord) r).getId())))
			{
				return;
			}
			AccountRecord merged = LegacyFreeze.withFreeze((AccountRecord) r, state.accounts.get(((AccountRecord) r).getId()));
			AccountRecord old = state.accounts.put(merged.getId(), merged);
			rematcher.regroup();
			facts.refreeze(old, merged);
		}
		else if (r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() == Method.LEGACY)
		{
			legacy.onLegacy(withAccount((TransactionRecord) r, journalAccount));
		}
		else if (r instanceof GroupRecord)
		{
			GroupRecord g = (GroupRecord) r;
			if (g.isDeleted())
			{
				state.groups.remove(g.getId());
			}
			else
			{
				state.groups.put(g.getId(), g);
			}
			rematcher.regroup();
		}
	}

	private static TransactionRecord withAccount(TransactionRecord x, String acct)
	{
		return x.getAccount() != null || acct == null ? x : x.toBuilder().account(acct).build();
	}

	private static FillRecord withAccount(FillRecord f, String acct)
	{
		return f.getAccount() != null || acct == null ? f : f.toBuilder().account(acct).build();
	}

	private static TradeRecord withAccount(TradeRecord t, String acct)
	{
		return t.getAccount() != null || acct == null ? t : t.toBuilder().account(acct).build();
	}

	private static MovementRecord withAccount(MovementRecord m, String acct)
	{
		return m.getAccount() != null || acct == null ? m : m.toBuilder().account(acct).build();
	}

	static DecisionRecord withAccount(DecisionRecord d, String acct)
	{
		// a rule without an account applies to every account: keep it null
		return d.getAccount() != null || acct == null || d.getType() == DecisionType.RULE ? d : d.toBuilder().account(acct).build();
	}

	private static PolicyRecord withAccount(PolicyRecord p, String acct)
	{
		return p.getAccount() != null || acct == null ? p : p.toBuilder().account(acct).build();
	}

	// ================================================================== queries

	/** Active transactions as records, in no particular order. */
	public List<TransactionRecord> transactions()
	{
		List<TransactionRecord> out = new ArrayList<>(state.active.size());
		for (Tx t : state.active.values())
		{
			out.add(t.toRecord());
		}
		return out;
	}

	public int transactionCount()
	{
		return state.active.size();
	}

	/** Σ known profit of the active transactions. */
	public long profit()
	{
		long sum = 0;
		for (Tx t : state.active.values())
		{
			if (t.profit != null)
			{
				sum += t.profit;
			}
		}
		return sum;
	}

	/** Open units (holdings): one entry per run of the same source and pool. */
	public List<OpenUnits> openLots()
	{
		return openLots(null);
	}

	/** {@link #openLots()} of some items only (null = every item). */
	public List<OpenUnits> openLots(Set<Integer> items)
	{
		List<OpenUnits> out = new ArrayList<>();
		if (sources.stubRows > 0)
		{
			for (Book b : state.books.values())
			{
				if (b.stubs != null && (items == null || items.contains(b.item)))
				{
					StubLots.stubOpenLots(b.stubs, b.item, out);
				}
			}
		}
		addTwins(items, out);
		addObjectLots(items, out);
		return out;
	}

	private void addTwins(Set<Integer> items, List<OpenUnits> out)
	{
		state.twins.forEach((scope, its) -> its.stream().filter(i -> items == null || items.contains(i))
			.forEach(i -> StubLots.stubOpenLots(state.books.get(Book.key(scope, i)).twins, i, out)));
	}

	private void addObjectLots(Set<Integer> items, List<OpenUnits> out)
	{
		for (Src s : state.srcs.values())
		{
			if (!s.inflow || !s.usable || (items != null && !items.contains(s.item)))
			{
				continue;
			}
			OpenUnits cur = null;
			for (Seg g : s.segs)
			{
				if (g.owner != null)
				{
					cur = null;
					continue;
				}
				if (cur != null && cur.to == g.from && cur.pool == g.pool)
				{
					cur = cur.extend(g.to);
					out.set(out.size() - 1, cur);
				}
				else
				{
					cur = new OpenUnits(s.ref, s.account, s.item, g.from, g.to, g.pool, g.avail, s.orderTime, s.qty, s.total);
					out.add(cur);
				}
			}
		}
	}

	/**
	 * {@link #openLots(Set)} for the snapshot: each single-account book still in compact form as one lazy list (its
	 * units in lot order, made on read), everything else in {@code flat}. A large recalculated history keeps ~23k
	 * seeded lots in compact form; the snapshot holding them as objects cost ~2.5 MB.
	 */
	void openLotsForSnapshot(Set<Integer> items, List<OpenUnits> flat, List<StubLots> compact)
	{
		if (sources.stubRows > 0)
		{
			for (Book b : state.books.values())
			{
				if (b.stubs == null || (items != null && !items.contains(b.item)))
				{
					continue;
				}
				if (state.groupOfScope(b.scope) == null)
				{
					compact.add(new StubLots(b.stubs, b.item));
				}
				else
				{
					StubLots.stubOpenLots(b.stubs, b.item, flat);
				}
			}
		}
		addTwins(items, flat);
		addObjectLots(items, flat);
	}

	/** Missing buys (stubs are lots, never outflows): outflow units no active transaction covers. */
	public List<OpenUnits> unfunded()
	{
		List<OpenUnits> out = new ArrayList<>();
		for (Src s : state.srcs.values())
		{
			if (s.inflow || !s.usable || s.engineMade())
			{
				continue;
			}
			for (long[] r : matcher.uncoveredRanges(s))
			{
				out.add(new OpenUnits(s.ref, s.account, s.item, r[0], r[1], null, s.orderTime, s.orderTime, s.qty, s.total));
			}
		}
		return out;
	}

	/** Engine-made movements currently in force (craft lots, transfer legs). */
	public List<MovementRecord> engineMovements()
	{
		List<MovementRecord> out = new ArrayList<>();
		for (Src s : state.srcs.values())
		{
			if (s.engineMade() && s.producer.active)
			{
				out.add(s.movement);
			}
		}
		return out;
	}

	/** Rematch suggestions for late data beyond the auto window (docs/v2/records.md §7). */
	public List<SuggestionRecord> suggestions()
	{
		List<SuggestionRecord> out = new ArrayList<>();
		for (Book b : state.books.values())
		{
			if (b.lateFrom == null || b.lateAnchors.isEmpty())
			{
				continue;
			}
			String acct = state.groupOfScope(b.scope) == null ? b.scope : null;
			List<String> anchors = new ArrayList<>(b.lateAnchors);
			DecisionRecord guess = DecisionRecord.builder().type(DecisionType.ANSWER).op(DecisionOp.REMATCH)
				.account(acct).itemId(b.item).since(b.lateFrom.time).pinned(true)
				.key(SuggestionRecord.key("rematch", b.item, anchors)).build();
			out.add(SuggestionRecord.builder().key(SuggestionRecord.key("rematch", b.item, anchors)).detector("rematch")
				.itemId(b.item).account(acct).anchors(anchors).confidence(com.flippingutilities.v2.model.Confidence.SURE)
				.origin(Origin.LIVE).createdAt(state.now).guess(guess).build());
		}
		return out;
	}

	/** One run of open (or missing) units of a source. */
	public static final class OpenUnits
	{
		public final String ref;
		public final String account;
		public final int itemId;
		public final long from;
		public final long to;
		public final Pool pool;
		public final long availableAt;
		public final long orderTime;
		final long sourceQty;
		final Long sourceTotal;

		OpenUnits(String ref, String account, int itemId, long from, long to, Pool pool, long availableAt, long orderTime,
			long sourceQty, Long sourceTotal)
		{
			this.ref = ref;
			this.account = account;
			this.itemId = itemId;
			this.from = from;
			this.to = to;
			this.pool = pool;
			this.availableAt = availableAt;
			this.orderTime = orderTime;
			this.sourceQty = sourceQty;
			this.sourceTotal = sourceTotal;
		}

		OpenUnits extend(long to)
		{
			return new OpenUnits(ref, account, itemId, from, to, pool, availableAt, orderTime, sourceQty, sourceTotal);
		}

		public long qty()
		{
			return to - from;
		}

		/** Cost (lots) or proceeds before tax (missing buys) of these units; null when unknown. */
		public Long value()
		{
			return sourceTotal == null ? null : Shares.share(sourceTotal, from, to, sourceQty);
		}

		@Override
		public String toString()
		{
			return ref + "[" + from + "," + to + ")" + (pool == null ? "" : " " + pool.wire());
		}
	}

	// ================================================================== invariants

	/**
	 * Cross-record checks (docs/v2/records.md §14): units of every source tiled exactly; every active transaction owns
	 * exactly its legs; totals equal the legs' shares; single-record validity; causality of v2 flips; the lot index
	 * matches the free units. Returns the problems (empty = ok).
	 */
	public List<String> checkInvariants()
	{
		return LedgerInvariants.check(this);
	}

	// ================================================================== hot state: stub books, restore, reconcile

	/** Seeds open lots from derived state as stub sources ({@link Sources#seedLots}). */
	void seedLots(Collection<DerivedState.OpenLot> lots)
	{
		sources.seedLots(lots);
	}

	/** Restores an open short of a stub book ({@link Sources#seedShort}). */
	void seedShort(TransactionRecord x, String saleRef, String account, int item, long qty, Long total, long tax,
		long orderTime, long tieCreated)
	{
		sources.seedShort(x, saleRef, account, item, qty, total, tax, orderTime, tieCreated);
	}

	/** Restores a book's watermarks from derived state ({@link Sources#seedBook}). */
	void seedBook(String scope, int item, OKey lastOutflow, OKey lateFrom, Collection<String> anchors)
	{
		sources.seedBook(scope, item, lastOutflow, lateFrom, anchors);
	}

	/** Rows still in compact form (tests). */
	int compactRows()
	{
		return sources.compactRows();
	}

	/** Every compact stub as sources (tests). */
	void hydrateAll()
	{
		sources.hydrateAll();
	}

	/** Claims the units of legacy results a component replay will apply ({@link LegacyFreeze#claimLegacy}). */
	void claimLegacy(Collection<TransactionRecord> legacy)
	{
		this.legacy.claimLegacy(legacy);
	}

	/** Old stock the player says later to have still ({@link LegacyFreeze#claimHeld}). */
	void claimHeld(DecisionRecord d)
	{
		legacy.claimHeld(d);
	}

	/** The player says so now: the units go to the sales that wait for a purchase, and the rest is open. */
	void releaseHeld(DecisionRecord d)
	{
		state.begin(d.getMadeAt());
		for (Src s : legacy.releaseHeld(d))
		{
			matcher.fillGaps(s.book, s.key);
		}
		txs.commit();
	}

	/** Drops claims of legacy results never applied ({@link LegacyFreeze#releaseClaims}). */
	void releaseClaims()
	{
		legacy.releaseClaims();
	}

	void seedMerchProgress(String policyId, long units)
	{
		state.merchProgress.put(policyId, units);
	}

	/**
	 * Loads a choice (or account/group/trade) without recalculating anything: its effects are already journaled. An older version
	 * than the one it has changes nothing, whatever the order of the lines.
	 *
	 * @param arrivedAt the arrival its line carries
	 */
	void restoreChoice(LedgerRecord r, long arrivedAt)
	{
		if (r instanceof DecisionRecord)
		{
			DecisionRecord d = (DecisionRecord) r;
			DecisionRecord old = state.decisions.get(d.getId());
			if (old == null || Edits.changedAt(old) <= Edits.changedAt(d))
			{
				choices.store(d, d.equals(old) ? Math.min(arrivedAt, state.arrivalOf(d.getId())) : arrivedAt);
			}
		}
		else if (r instanceof PolicyRecord)
		{
			PolicyRecord p = (PolicyRecord) r;
			if (state.policyEdits.getOrDefault(p.getId(), 0L) <= Edits.changedAt(p))
			{
				state.putPolicy(p, arrivedAt);
			}
		}
		else if (r instanceof AccountRecord)
		{
			String id = ((AccountRecord) r).getId();
			state.accounts.put(id, LegacyFreeze.latest((AccountRecord) r, state.accounts.get(id)));
		}
		else if (r instanceof GroupRecord)
		{
			GroupRecord g = (GroupRecord) r;
			if (g.isDeleted())
			{
				state.groups.remove(g.getId());
			}
			else
			{
				state.groups.put(g.getId(), g);
			}
			state.scopeOfAccount.clear();
			for (GroupRecord x : state.groups.values())
			{
				for (String m : x.getMembers())
				{
					state.scopeOfAccount.putIfAbsent(m, "g:" + x.getId());
				}
			}
		}
		else if (r instanceof TradeRecord)
		{
			// (another account's copy has its own marks: the command that follows on either reads its journal, needsRecalculation)
			state.trades.merge(((TradeRecord) r).getId(), (TradeRecord) r, (a, b) -> anothers(a, b.getAccount()) ? b : Edits.latest(a, b));
		}
		else if (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE)
		{
			state.movements.merge(((MovementRecord) r).getId(), (MovementRecord) r, (a, b) -> Edits.changedAt(a) > Edits.changedAt(b) ? a : b);
		}
	}

	/** Forgets a choice, to be loaded again from the lines there are now. */
	void forgetChoice(String id)
	{
		decisionIndex.decisionChanged(state.removeDecision(id), null);
		state.policies.remove(id);
		state.policyEdits.remove(id);
	}

	/** Whether a choice names this fill or movement: it was made for one that wasn't here yet. */
	private boolean named(String ref)
	{
		return !decisionIndex.targeting(ref).isEmpty() || decisionIndex.entries().byRef.containsKey(ref);
	}

	/**
	 * Whether applying this fact here would need a recalculation (a late fact, a trade whose flags change, an edited
	 * movement): on a ledger with stub books such a command must run on a hydrated ledger instead.
	 */
	boolean needsRecalculation(String journalAccount, LedgerRecord r)
	{
		if (!state.twins.isEmpty() && (r instanceof FillRecord || r instanceof MovementRecord || r instanceof TransactionRecord))
		{
			// (a sale can use other items than its own, by a recipe)
			String account = r instanceof FillRecord ? withAccount((FillRecord) r, journalAccount).getAccount()
				: r instanceof MovementRecord ? withAccount((MovementRecord) r, journalAccount).getAccount() : ((TransactionRecord) r).getAccount();
			if (state.twins.containsKey(state.scopeOf(state.accountId(account == null ? journalAccount : account))))
			{
				return true;
			}
		}
		if (r instanceof TransactionRecord)
		{
			// legacy results only; on a stub book onLegacy refuses and the engine takes the component path
			return false;
		}
		if (r instanceof FillRecord)
		{
			FillRecord f = withAccount((FillRecord) r, journalAccount);
			String owner = sources.ownerOf(f.ref());
			if (owner != null)
			{
				return !owner.equals(state.accountId(f.getAccount())); // (a copy of another account's file)
			}
			TradeRecord t = state.trades.get(f.getTradeId());
			if (anothers(t, f.getAccount()))
			{
				return true;
			}
			if (t != null && (t.isExcluded() || t.isDeleted()))
			{
				return false;
			}
			if (named(f.ref()) || (!f.isBuy() && f.getSeq() > 0 && decisionIndex.followed(f.getTradeId(), f.getSeq()) != null))
			{
				return true;
			}
			long created = t != null ? t.getCreatedAt() : f.getAtMin();
			OKey key = new OKey(f.orderTime(), f.isBuy() ? OKey.INFLOW : OKey.OUTFLOW, created, f.getTradeId(), f.getSeq());
			Book b = state.books.get(Book.key(state.scopeOf(f.getAccount()), f.getItemId()));
			return b != null && key.compareTo(b.lastOutflow) <= 0;
		}
		if (r instanceof TradeRecord)
		{
			TradeRecord t = withAccount((TradeRecord) r, journalAccount);
			TradeRecord old = state.trades.get(t.getId());
			if (anothers(old, t.getAccount()))
			{
				return true;
			}
			if (old == null)
			{
				// (an edited one isn't new: it closed too long ago to be in memory)
				return t.isExcluded() || t.isDeleted() || t.getPool() != null || t.getModifiedAt() != null;
			}
			return old.isExcluded() != t.isExcluded() || old.isDeleted() != t.isDeleted() || old.getPool() != t.getPool();
		}
		if (r instanceof MovementRecord)
		{
			MovementRecord m = withAccount((MovementRecord) r, journalAccount);
			if (m.getOrigin() == Origin.ENGINE)
			{
				return false;
			}
			if (state.movements.containsKey(m.getId()) || m.isDeleted() || m.getModifiedAt() != null || named(m.ref()))
			{
				return true;
			}
			OKey key = new OKey(m.getAt(), m.isInflow() ? OKey.INFLOW : OKey.OUTFLOW, m.getAt(), m.getId(), 0);
			Book b = state.books.get(Book.key(state.scopeOf(m.getAccount()), m.getItemId()));
			return b != null && key.compareTo(b.lastOutflow) <= 0;
		}
		return true;
	}

	/** Whether the trade known under this id is of an account that doesn't share its stock with this one: a copy, each has its own. */
	private boolean anothers(TradeRecord known, String account)
	{
		return known != null && known.getAccount() != null && account != null
			&& !state.scopeOf(state.accountId(known.getAccount())).equals(state.scopeOf(state.accountId(account)));
	}

	/** Maps this ledger's transactions onto stored ones by content ({@link Reconciler#adoptStoredIds}). */
	Reconciler.Reconcile adoptStoredIds(Collection<TransactionRecord> stored)
	{
		return reconciler.adoptStoredIds(stored);
	}

	/** The content key of a transaction ({@link Reconciler#signature}). */
	static TransactionRecord signature(TransactionRecord x)
	{
		return Reconciler.signature(x);
	}

	// ------------------------------------------------------------------ derived state out

	/** Open lots of the given books (all when null), for {@code lots.json.gz}: by account, item, source and unit. */
	List<DerivedState.OpenLot> exportLots(Set<String> bookKeys)
	{
		List<DerivedState.OpenLot> out = new ArrayList<>();
		if (sources.stubRows > 0)
		{
			for (Book b : state.books.values())
			{
				if (b.stubs != null && (bookKeys == null || bookKeys.contains(b.key())))
				{
					export(b.stubs, b.item, out);
				}
			}
		}
		state.twins.forEach((scope, its) -> its.stream().filter(i -> bookKeys == null || bookKeys.contains(Book.key(scope, i)))
			.forEach(i -> export(state.books.get(Book.key(scope, i)).twins, i, out)));
		for (Src s : state.srcs.values())
		{
			if (!s.inflow || !s.usable || (bookKeys != null && !bookKeys.contains(s.book.key())))
			{
				continue;
			}
			for (Seg g : s.segs)
			{
				if (g.owner != null || g.pool == null)
				{
					continue;
				}
				out.add(DerivedState.OpenLot.builder().account(s.account).itemId(s.item).ref(s.ref).from(g.from).to(g.to)
					.pool(g.pool.wire()).availableAt(g.avail).orderTime(s.orderTime).sourceQty(s.qty).sourceTotal(s.total)
					.tieCreatedAt(s.key.created).producer(s.producer == null ? null : s.producer.id).build());
			}
		}
		// whatever is compact or not, the same lots in the same order (derived state is compared across clients)
		out.sort(EXPORT_ORDER);
		return out;
	}

	private static void export(Stubs st, int item, List<DerivedState.OpenLot> out)
	{
		for (int i = 0; i < st.rows(); i++)
		{
			for (int k = st.runStart[i]; k < st.runStart[i + 1]; k++)
			{
				Pool pool = st.pool(k);
				if (pool == null)
				{
					continue;
				}
				out.add(DerivedState.OpenLot.builder().account(st.accounts[i]).itemId(item).ref(st.ref(i)).from(st.from[k])
					.to(st.to[k]).pool(pool.wire()).availableAt(st.avail[k]).orderTime(st.orderTime[i]).sourceQty(st.qty[i])
					.sourceTotal(st.total(i)).tieCreatedAt(st.tieCreated[i]).producer(null).build());
			}
		}
	}

	private static final Comparator<DerivedState.OpenLot> EXPORT_ORDER = Comparator
		.comparing(DerivedState.OpenLot::getAccount, Comparator.nullsFirst(Comparator.naturalOrder()))
		.thenComparingInt(DerivedState.OpenLot::getItemId).thenComparingLong(DerivedState.OpenLot::getOrderTime)
		.thenComparing(DerivedState.OpenLot::getRef).thenComparingLong(DerivedState.OpenLot::getFrom);

	/** Open shorts (awaiting re-buy) of the given books (all when null) with their sale's facts. */
	List<ShortState> exportShorts(Set<String> bookKeys)
	{
		List<ShortState> out = new ArrayList<>();
		for (Tx t : state.active.values())
		{
			if (t.isOpen())
			{
				Src s = t.out.get(0).src;
				if (bookKeys == null || bookKeys.contains(s.book.key()))
				{
					out.add(new ShortState(t.toRecord(), s.ref, s.account, s.item, s.qty, s.total, s.tax, s.orderTime, s.key.created));
				}
			}
		}
		return out;
	}

	/** An open short and the facts of its sale (enough to restore it without the sale's month). */
	static final class ShortState
	{
		final TransactionRecord tx;
		final String saleRef;
		final String account;
		final int item;
		final long qty;
		final Long total;
		final long tax;
		final long orderTime;
		final long tieCreated;

		ShortState(TransactionRecord tx, String saleRef, String account, int item, long qty, Long total, long tax,
			long orderTime, long tieCreated)
		{
			this.tx = tx;
			this.saleRef = saleRef;
			this.account = account;
			this.item = item;
			this.qty = qty;
			this.total = total;
			this.tax = tax;
			this.orderTime = orderTime;
			this.tieCreated = tieCreated;
		}
	}

	/** Book watermarks of the given books (all when null). */
	List<Book> exportBooks(Set<String> bookKeys)
	{
		List<Book> out = new ArrayList<>();
		for (Book b : state.books.values())
		{
			if ((bookKeys == null || bookKeys.contains(b.key())) && (b.lastOutflow != OKey.MIN || b.lateFrom != null))
			{
				out.add(b);
			}
		}
		return out;
	}

	Map<String, Long> merchProgress()
	{
		return state.merchProgress;
	}

	/** Drops every source, transaction and watermark of the given books (before re-seeding them). */
	void dropBooks(Set<String> bookKeys)
	{
		for (String k : bookKeys)
		{
			Book b = state.books.remove(k);
			if (b == null)
			{
				continue;
			}
			if (b.twins != null)
			{
				b.twins = null;
				state.twins.computeIfPresent(b.scope, (scope, its) -> its.remove(b.item) && its.isEmpty() ? null : its);
			}
			if (b.stubs != null)
			{
				// its index entries are skipped from now on (book.stubs is no longer the indexed instance)
				sources.stubRows -= b.stubs.rows();
				b.stubs = null;
			}
			for (Tx t : new ArrayList<>(b.txs))
			{
				if (t.id != null)
				{
					state.active.remove(t.id);
				}
				t.active = false;
				for (Tx.L l : Transactions.legs(t))
				{
					l.src.book.removeTx(t);
				}
			}
			for (Src s : b.srcs)
			{
				state.srcs.remove(s.ref);
				for (Seg g : s.segs)
				{
					g.indexed = false;
				}
			}
		}
		state.wanting.keySet().removeIf(s -> state.srcs.get(s.ref) != s);
	}

	// ------------------------------------------------------------------ per-command results for the engine

	/** Legacy transactions restored by the last command (journal input, not engine output). */
	List<Tx> lastLegacy()
	{
		return state.lastLegacy;
	}

	/** Transactions the last command wrote (new ids only). */
	List<Tx> lastAdded()
	{
		return state.lastAdded;
	}

	/** Transactions the last command voided. */
	List<Tx> lastRemoved()
	{
		return state.lastRemoved;
	}

	/** Outflow sources the last command registered. */
	List<Src> lastNewOutflows()
	{
		return state.lastNewOutflows;
	}

	// ================================================================== accessors for the engine

	Map<String, Book> books()
	{
		return state.books;
	}

	Src source(String ref)
	{
		return sources.src(ref);
	}

	/** Sources as objects: compact stubs (open lots, never outflows) are not among them. */
	Collection<Src> sources()
	{
		return state.srcs.values();
	}

	Tx activeTx(String id)
	{
		return state.active.get(id);
	}

	Collection<Tx> activeTxs()
	{
		return state.active.values();
	}

	Collection<DecisionRecord> decisions()
	{
		return state.inOrder();
	}

	Collection<PolicyRecord> policies()
	{
		return state.policies.values();
	}

	String scopeFor(String account)
	{
		return state.scopeOf(account);
	}

	Map<String, TradeRecord> trades()
	{
		return state.trades;
	}

	Map<String, GroupRecord> groups()
	{
		return state.groups;
	}

	/** An account's record, whatever was there. */
	void accountIs(AccountRecord r)
	{
		state.accounts.put(r.getId(), r);
	}

	Map<String, AccountRecord> accounts()
	{
		return state.accounts;
	}

}
