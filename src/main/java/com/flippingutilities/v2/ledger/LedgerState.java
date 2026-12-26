package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.TradeRecord;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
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
	/** The items with {@link Book#twins}, by scope. */
	final Map<String, Set<Integer>> twins = new HashMap<>();
	/** Active transactions by id. */
	final Map<String, Tx> active = new LinkedHashMap<>();
	final Map<String, AccountRecord> accounts = new LinkedHashMap<>();
	final Map<String, GroupRecord> groups = new LinkedHashMap<>();
	final Map<String, String> scopeOfAccount = new HashMap<>();
	/** Non-deleted policies in the order of their last edit ({@link Edits#compare}). */
	final LinkedHashMap<String, PolicyRecord> policies = new LinkedHashMap<>();
	/** The last edit of every policy there was, deleted ones included. */
	final Map<String, Long> policyEdits = new HashMap<>();
	/** Latest version of every decision, by id. In order: {@link #inOrder}. */
	final Map<String, DecisionRecord> decisions = new HashMap<>();
	/** The arrival each decision's and policy's line carries. */
	private final Map<String, Long> arrivals = new HashMap<>();
	/** Arrivals of choices still to come, when they aren't applied at them (a replay). */
	final Map<String, Long> arrivalOf = new HashMap<>();
	/** {@link #decisions} in the order of their last edit; null when one came in between. */
	private LinkedHashMap<String, DecisionRecord> ordered = new LinkedHashMap<>();
	/** The last of {@link #ordered}. */
	private DecisionRecord last;
	/** Where each is in {@link #ordered}: increasing, not dense. */
	private final Map<String, Integer> places = new HashMap<>();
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
	/** Set while a recalculation runs that may have to be put back: whatever changes a lot or a book saves it there first. */
	LedgerUndo undo;
	/**
	 * The recipe decisions being applied by the current line (or run of a batch). A recipe that none of its ingredients can fund is
	 * refused only then (decision-time validation, also when a journal replays the line, like any refused line); in any
	 * later recalculation it degrades: its sale is a missing buy again (review B3).
	 */
	final Set<String> strictRecipes = new HashSet<>();
	/**
	 * Recipes that nothing could fund when they were tried last, by id. Trying one costs a recalculation from its sale on, so a
	 * replay does it again only when something changed there ({@link Unfunded}).
	 */
	final Map<String, Unfunded> unfunded = new HashMap<>();
	/**
	 * Sales whose recipe didn't get all of a part, and the books of those parts. The sale has no result there, or one of unknown cost, so
	 * nothing else leads a recalculation to it when another choice lets units of that part go ({@link Rematcher}).
	 */
	final Map<Src, Set<Book>> wanting = new LinkedHashMap<>();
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

	/** What a refused recipe depends on. */
	static final class Unfunded
	{
		/** Of its sale and everything it is made of. */
		private final Set<Book> books;
		private final Src sale;
		boolean changed;

		Unfunded(Collection<Book> books, Src sale)
		{
			this.books = new HashSet<>(books);
			this.sale = sale;
		}
	}

	/** Called before a source's units change ({@link LotIndex} does it by itself). */
	void touch(Src s)
	{
		if (undo != null)
		{
			undo.touch(s);
		}
	}

	/** Something changed in these books from {@code from} on: what a recipe of a sale after that can take. */
	void changed(Collection<Book> bs, OKey from)
	{
		for (Unfunded u : unfunded.values())
		{
			u.changed |= from.compareTo(u.sale.key) <= 0 && !Collections.disjoint(u.books, bs);
		}
	}

	/** A lot that wasn't there, wherever the recalculation that made it began. */
	void newLot(Src s)
	{
		if (!unfunded.isEmpty() && s.inflow)
		{
			changed(Collections.singleton(s.book), s.key);
		}
	}

	/** A part of an order has its recipe: the others of the same answer don't need units of their own then. */
	void recipeMade(Src sale)
	{
		for (Unfunded u : unfunded.values())
		{
			u.changed |= u.sale.id.equals(sale.id);
		}
	}

	/** Stores the latest version of a decision, whose line carries this arrival; returns the one before it, or null. */
	DecisionRecord putDecision(DecisionRecord d, long arrivedAt)
	{
		DecisionRecord old = decisions.put(d.getId(), d);
		Long was = arrivals.put(d.getId(), arrivedAt);
		if (ordered == null)
		{
			return old;
		}
		if (old != null)
		{
			if (was == arrivedAt && Edits.changedAt(old) == Edits.changedAt(d))
			{
				ordered.put(d.getId(), d); // in its place
				last = last == old ? d : last;
				return old;
			}
			ordered.remove(d.getId());
			if (last == old)
			{
				// (the one before it isn't known: a later edit of the last one is still the last)
				if (Edits.compare(old, was, "", d, arrivedAt, "") > 0)
				{
					ordered = null;
					return old;
				}
				last = null;
			}
		}
		if (last == null && old == null && !ordered.isEmpty() || last != null && compare(last, d) > 0)
		{
			ordered = null;
			return old;
		}
		ordered.put(d.getId(), d);
		places.put(d.getId(), nextPlace++);
		last = d;
		return old;
	}

	/** Takes a decision out again (it was refused). */
	DecisionRecord removeDecision(String id)
	{
		DecisionRecord old = decisions.remove(id);
		arrivals.remove(id);
		if (old != null)
		{
			ordered = null;
		}
		return old;
	}

	/** The arrival a stored decision's line carries. */
	long arrivalOf(String id)
	{
		return arrivals.getOrDefault(id, 0L);
	}

	/** The latest version of every decision, in the order of their last edit. */
	java.util.Collection<DecisionRecord> inOrder()
	{
		if (ordered == null)
		{
			List<DecisionRecord> all = new ArrayList<>(decisions.values());
			all.sort(this::compare);
			ordered = new LinkedHashMap<>();
			nextPlace = 0;
			last = null;
			for (DecisionRecord d : all)
			{
				ordered.put(d.getId(), d);
				places.put(d.getId(), nextPlace++);
				last = d;
			}
		}
		return ordered.values();
	}

	/** Which of two stored decisions was edited last: the later one counts, the earlier one has its lots first. */
	int compare(DecisionRecord a, DecisionRecord b)
	{
		return Edits.compare(a, arrivalOf(a.getId()), a.getId(), b, arrivalOf(b.getId()), b.getId());
	}

	/** Its place {@link #inOrder}, to compare with another's. */
	int placeOf(DecisionRecord d)
	{
		inOrder();
		return places.get(d.getId());
	}

	/** Stores a policy (a deleted one goes); returns the one before it, or null. */
	PolicyRecord putPolicy(PolicyRecord p, long arrivedAt)
	{
		policyEdits.put(p.getId(), Edits.changedAt(p));
		PolicyRecord old = policies.remove(p.getId());
		if (p.isDeleted())
		{
			return old;
		}
		arrivals.put(p.getId(), arrivedAt);
		policies.put(p.getId(), p);
		List<PolicyRecord> all = new ArrayList<>(policies.values());
		all.sort((a, b) -> Edits.compare(a, arrivalOf(a.getId()), a.getId(), b, arrivalOf(b.getId()), b.getId()));
		policies.clear();
		all.forEach(x -> policies.put(x.getId(), x));
		return old;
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
		return books.computeIfAbsent(Book.key(scope, item), k ->
		{
			if (undo != null)
			{
				undo.newBook(k);
			}
			return new Book(scope, item);
		});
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

	/** {@link KeptSales#lost}: sales from before the cutover that count like later ones. */
	java.util.Set<String> lostPurchase = java.util.Collections.emptySet();

	/**
	 * Freeze cutover of an account ({@code acct.fz}, hybrid migration): its outflows ordered before it keep their v1
	 * result and are never matched by the engine (nor listed as missing buys), but for {@link #lostPurchase}; inflow units its legacy transactions don't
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
		return fz != null && s.orderTime < fz && !lostPurchase.contains(s.ref);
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
