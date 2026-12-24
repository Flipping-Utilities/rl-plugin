package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.TradeRecord;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The state one {@link Ledger} works on, shared by its parts ({@link LotIndex}, the matchers, the stub books...): the
 * facts and choices it was given, the books and sources they made, the active transactions, and the scratch of the
 * command being applied.
 *
 * <p>Owned by the ledger thread, like the ledger: not thread-safe. Its parts read and change these maps directly;
 * keeping them in one place keeps the parts from holding back-references to each other's fields.</p>
 */
final class LedgerState
{
	// ------------------------------------------------------------------ settings

	final long autoRematchWindowMs;
	final IdSource ids;
	final PriceSource prices;

	// ------------------------------------------------------------------ state

	final Map<String, TradeRecord> trades = new HashMap<>();
	final Map<String, Src> srcs = new HashMap<>();
	/** One instance per account id: every source keeps its account, ~25k open lots on a large history (perf follow-up). */
	final Map<String, String> accountIds = new HashMap<>();
	final Map<String, Book> books = new HashMap<>();
	/** Active transactions by id. */
	final Map<String, Tx> active = new LinkedHashMap<>();
	final Map<String, AccountRecord> accounts = new LinkedHashMap<>();
	final Map<String, GroupRecord> groups = new LinkedHashMap<>();
	final Map<String, String> scopeOfAccount = new HashMap<>();
	/** Non-deleted policies, oldest write first. */
	final LinkedHashMap<String, PolicyRecord> policies = new LinkedHashMap<>();
	/** Latest version of every decision, in first-seen (journal) order. */
	final LinkedHashMap<String, DecisionRecord> decisions = new LinkedHashMap<>();
	final Map<String, Integer> decisionOrder = new HashMap<>();
	/**
	 * Where each decision is in the iteration of {@link #decisions}, once that isn't {@link #decisionOrder} any more: a
	 * decision that was refused (taken out) and made again counts from the second time. Null until there is one.
	 */
	private Map<String, Integer> decisionPlace;
	private int nextPlace;
	/**
	 * Unpinned decisions dropped by a later rematch, per rematch decision: undoing the rematch brings them back
	 * (review M18). {@link #dropped} is their union.
	 */
	final Map<String, Set<String>> droppedBy = new HashMap<>();
	final Set<String> dropped = new HashSet<>();
	/** Units consumed under each merch_next policy (from active transactions with pv policy:id). */
	final Map<String, Long> merchProgress = new HashMap<>();
	/** Movements the engine wrote (craft lots, transfer legs), by id, as last journaled. */
	final Map<String, MovementRecord> engineMovements = new HashMap<>();
	/** Ids of those that were taken back (this session): one made again under its id is an edit. */
	final java.util.Set<String> retractedLots = new java.util.HashSet<>();
	/** Movement ids of facts already seen (an upsert of the same id edits). */
	final Map<String, MovementRecord> movements = new HashMap<>();

	// ------------------------------------------------------------------ per command

	long now;
	final List<Tx> cmdCreated = new ArrayList<>();
	final List<Tx> cmdDeactivated = new ArrayList<>();
	String cmdWhy = "rematch";
	String cmdBy;
	/** Craft lots created during a replay with an available time before the events already processed. */
	final List<Src> lateLots = new ArrayList<>();
	/** Decision reservations in force during a replay: decision id → reserved segments. */
	final Map<String, List<Seg>> reservations = new HashMap<>();
	boolean replaying;
	/** Set while a run of a batch recalculates: {@link Rematcher#rematch} saves the books it is about to change into it. */
	LedgerUndo undo;
	/**
	 * The recipe decisions being applied by the current line (or run of a batch). A recipe that none of its ingredients can fund is
	 * refused only then (decision-time validation, also when a journal replays the line, like any refused line); in any
	 * later recalculation it degrades: its sale is a missing buy again (review B3).
	 */
	final Set<String> strictRecipes = new HashSet<>();
	/** Legacy transactions restored by the last command (journal input, not engine output). */
	final List<Tx> lastLegacy = new ArrayList<>();
	final List<Tx> lastAdded = new ArrayList<>();
	final List<Tx> lastRemoved = new ArrayList<>();
	final List<Src> lastNewOutflows = new ArrayList<>();

	final Ledger.Stats stats = new Ledger.Stats();

	LedgerState(long autoRematchWindowMs, IdSource ids, PriceSource prices)
	{
		this.autoRematchWindowMs = autoRematchWindowMs;
		this.ids = ids;
		this.prices = prices;
	}

	/** Stores the latest version of a decision (its {@link #decisionOrder} is set); returns the one before it, or null. */
	DecisionRecord putDecision(DecisionRecord d)
	{
		DecisionRecord old = decisions.put(d.getId(), d);
		if (old != null)
		{
			return old;
		}
		if (decisionPlace != null)
		{
			decisionPlace.put(d.getId(), nextPlace++);
		}
		else if (decisionOrder.get(d.getId()) != decisionOrder.size() - 1)
		{
			// not a new id: it was here before, and later ones came meanwhile
			decisionPlace = new HashMap<>();
			for (String id : decisions.keySet())
			{
				decisionPlace.put(id, nextPlace++);
			}
		}
		return null;
	}

	/** Its place among {@link #decisions}, to compare with another's. */
	int placeOf(DecisionRecord d)
	{
		return (decisionPlace != null ? decisionPlace : decisionOrder).get(d.getId());
	}

	/** Starts a command (what {@link Ledger#apply} resets before a line). */
	void begin(long arrivedAt)
	{
		now = arrivedAt;
		cmdCreated.clear();
		cmdDeactivated.clear();
		cmdWhy = "rematch";
		cmdBy = null;
		lastNewOutflows.clear();
		lastLegacy.clear();
	}

	/** The book as it is (watermarks only: its lots may still be compact). */
	Book bookRaw(String scope, int item)
	{
		return books.computeIfAbsent(Book.key(scope, item), k -> new Book(scope, item));
	}

	String scopeOf(String account)
	{
		String s = scopeOfAccount.get(account);
		return s != null ? s : account;
	}

	String groupOfScope(String scope)
	{
		return scope != null && scope.startsWith("g:") ? scope.substring(2) : null;
	}

	/**
	 * Freeze cutover of an account ({@code acct.fz}, hybrid migration): its outflows ordered before it keep their v1
	 * result and are never matched by the engine (nor listed as missing buys); inflow units its legacy transactions don't
	 * use stay open and fund later sales.
	 */
	Long freezeOf(String account)
	{
		AccountRecord a = account == null ? null : accounts.get(account);
		return a == null ? null : a.getFrozenBefore();
	}

	boolean frozen(Src s)
	{
		if (s.inflow || s.engineMade())
		{
			return false;
		}
		Long fz = freezeOf(s.account);
		return fz != null && s.orderTime < fz;
	}

	/** Whether this says that an account gave a trade back which another one has now ({@link #trades} has each once). */
	boolean isAnothers(TradeRecord t)
	{
		TradeRecord has = t.isGivenBack() ? trades.get(t.getId()) : null;
		return has != null && !has.isGivenBack() && !Objects.equals(has.getAccount(), t.getAccount());
	}

	String accountId(String account)
	{
		if (account == null)
		{
			return null;
		}
		String known = accountIds.putIfAbsent(account, account);
		return known != null ? known : account;
	}
}
