package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Sync v2 roles (docs/v2/sync.md): several PCs share an account's history, and only the PC holding the account's lease
 * writes its automatic results. With follow mode on, every account is a <b>follower</b> until it is made a writer. A
 * follower account journals facts and choices (local and pulled ones) and derives from them as usual, but never
 * journals what it derives (transactions, voids, engine movements): those come from the writer, as they are. It lists
 * only stored transactions and never repairs. Every component it derives differently from what is stored is
 * remembered ({@link #waitFor}); when the account becomes a writer, those components are recalculated and repaired.
 *
 * <p>Accounts linked by a transfer are written one by one, each by its own writer: the lot a transfer gives belongs to the account
 * that gets it, so no automatic result uses another account's units. Main can be played on one PC and Alt on another at the same
 * time. The members of a group do share units: their results are written only by a PC that writes all of them.</p>
 *
 * <p>The flags read from any thread are volatile or concurrent sets; the rest belongs to the ledger thread.</p>
 */
final class SyncRoles
{
	// Ledger thread unless volatile or concurrent (see each field).
	private final EngineState state;
	private final ComponentGraph graph;

	/** Follow mode (see the class comment). Set before the engine opens, or on the ledger thread. */
	volatile boolean syncFollow;
	final Set<String> syncWriters = java.util.concurrent.ConcurrentHashMap.newKeySet();
	/** Ledger thread: local mode ({@link LedgerEngine#setSyncWriterAll}): an account gets to write once an offer is recorded here. */
	boolean localWriters;
	/** Ledger thread: per follower account, items whose derivation differs from what is stored (work for a writer). */
	final Map<String, Set<Integer>> waitingItems = new HashMap<>();
	/** Ledger thread: follower accounts with an account-wide change waiting (a policy, a freeze): rebuilt whole. */
	final Set<String> waitingWide = new HashSet<>();
	/** {@link #waitingItems} and {@link #waitingWide} accounts, readable from any thread. */
	final Set<String> waitingAccounts = java.util.concurrent.ConcurrentHashMap.newKeySet();
	/** Ledger thread: lines being journaled are pulled ones (verbatim, never filtered). */
	boolean journalingRemote;
	/** Ledger thread: items of pulled lines not recalculated yet ({@link LedgerEngine#settleRemote}), per account. */
	final Map<String, Set<Integer>> remoteTail = new LinkedHashMap<>();
	final Set<String> remoteWide = new LinkedHashSet<>();
	/** Ledger thread: items with pulled trades or choices, for the next settle ({@link #changedElsewhere}). */
	final Set<Integer> pulledFacts = new HashSet<>();
	/** Derived lines a follower account didn't journal (stats, tests). */
	volatile long followerHeld;
	/** Lines {@link Journal#journal} wrote while non-null (collects what a settle journaled). */
	List<StoredRecord> journaledSince;

	SyncRoles(EngineState state, ComponentGraph graph)
	{
		this.state = state;
		this.graph = graph;
	}

	/** Whether this engine writes {@code account}: with sync, whether this PC holds its lease. Its results: {@link #writesResults}. */
	boolean writes(String account)
	{
		return !syncFollow || syncWriters.contains(account);
	}

	/** Whether this engine journals the account's automatic results: it writes it, and the members of its group. Ledger thread. */
	boolean writesResults(String account)
	{
		return !syncFollow || syncWriters.contains(account) && syncWriters.containsAll(graph.group(account));
	}

	/** {@link #waitFor} each account whose lease the account's results miss. */
	void resultsWait(String account, int[] items)
	{
		resultsWait(account, items, false);
	}

	/** @param ask as {@link #changedElsewhere}: ask for their leases, though only pulled lines tell of it */
	void resultsWait(String account, int[] items, boolean ask)
	{
		for (String a : graph.group(account))
		{
			if (!writes(a))
			{
				waitFor(a, items);
				if (ask)
				{
					waitingAccounts.add(a);
				}
			}
		}
	}

	/**
	 * Whether the results of linked accounts change because of a trade or choice another PC made. That PC may never have played all of
	 * them (it has Alt, and took back a move to Main), so it can't write what changed on the others, and they wouldn't be right on the
	 * site before they are played again. A PC that plays them asks for their lease.
	 */
	boolean changedElsewhere(Collection<String> accts, Collection<Integer> items)
	{
		return state.inSettle && accts.size() > 1 && !Collections.disjoint(state.settle.facts, items);
	}

	/**
	 * Remembers work a follower account didn't journal (ledger thread). What only a settle of pulled lines found (another
	 * device's or the site's results, which this PC derives otherwise) is repaired if this PC becomes the writer, but
	 * doesn't make it ask for the lease: the writer of those lines, or the site matcher of a site-only account, handles
	 * them. A fresh PC that pulled a user's history took the lease of every account it derived differently (beta, a
	 * read-only PC writing accounts it never played).
	 */
	void waitFor(String account, int[] items)
	{
		boolean pulledOnly = state.inSettle;
		if (state.accounts.contains(account))
		{
			state.dirty.add(account); // saved with its state (saveWaiting): it can be another account than the one something happened in
		}
		if (items.length == 0)
		{
			waitingWide.add(account);
		}
		else
		{
			Set<Integer> s = waitingItems.computeIfAbsent(account, k -> new HashSet<>());
			for (int i : items)
			{
				s.add(i);
			}
		}
		if (!pulledOnly)
		{
			waitingAccounts.add(account);
		}
	}

	/** What waits of these items comes from this PC's own lines, though a settle found it ({@link #waitFor}): nobody else writes it. */
	void askForWriter(String account, Collection<Integer> items)
	{
		for (String a : graph.group(account))
		{
			if (!writes(a) && !Collections.disjoint(waitingItems.getOrDefault(a, Collections.emptySet()), items))
			{
				waitingAccounts.add(a);
			}
		}
	}

	/** A follower component now derives exactly what is stored: nothing of it waits for a writer. */
	void waitDone(Collection<String> accts, Collection<Integer> items)
	{
		for (String a : accts)
		{
			Set<Integer> s = waitingItems.get(a);
			if (s != null)
			{
				s.removeAll(items);
				if (s.isEmpty())
				{
					waitingItems.remove(a);
				}
			}
			if (!waitingItems.containsKey(a) && !waitingWide.contains(a))
			{
				waitingAccounts.remove(a);
			}
		}
	}

	/**
	 * What waits for a writer of the account, to save with its derived state: that has the results already, and the journal hasn't, so
	 * after a restart nothing else would tell. Null when nothing waits.
	 */
	JsonObject saveWaiting(String account)
	{
		Set<Integer> items = waitingItems.get(account);
		boolean wide = waitingWide.contains(account);
		if (items == null && !wide)
		{
			return null;
		}
		JsonObject o = new JsonObject();
		JsonArray its = new JsonArray();
		new TreeSet<>(items == null ? Collections.<Integer>emptySet() : items).forEach(its::add);
		o.add("items", its);
		o.addProperty("wide", wide);
		o.addProperty("ask", waitingAccounts.contains(account));
		return o;
	}

	/** {@link #saveWaiting} read back. */
	static final class Waiting
	{
		final Set<Integer> items = new HashSet<>();
		boolean wide;
		boolean ask;

		/** Throws on anything else than what {@link #saveWaiting} writes: the account is calculated anew then. */
		static Waiting of(JsonObject o)
		{
			Waiting w = new Waiting();
			o.getAsJsonArray("items").forEach(i -> w.items.add(i.getAsInt()));
			w.wide = o.get("wide").getAsBoolean();
			w.ask = o.get("ask").getAsBoolean();
			return w;
		}
	}

	/** For an account that follows. */
	void restoreWaiting(String account, Waiting w)
	{
		if (!w.items.isEmpty())
		{
			waitingItems.computeIfAbsent(account, k -> new HashSet<>()).addAll(w.items);
		}
		if (w.wide)
		{
			waitingWide.add(account);
		}
		if (w.ask)
		{
			waitingAccounts.add(account);
		}
	}

	/** What the engine derives (never input from a journal line, except legacy results). */
	static boolean derived(LedgerRecord r)
	{
		return (r instanceof TransactionRecord && !ItemTags.isLegacy(r)) || r instanceof VoidRecord
			|| (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() == Origin.ENGINE);
	}
}
