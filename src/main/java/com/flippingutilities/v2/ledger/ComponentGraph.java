package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * What a command's recalculation must load together. Accounts are tied by groups (current and former members) and by
 * transfers ({@link #cluster}); within them, items are tied by FIFO (one item each) and by choices and legacy results
 * that name several items ({@link #components}: union-find over the ties).
 */
final class ComponentGraph
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final EngineState state;

	/** Item sets tied together by multi-item legacy results (persisted in the engine state). */
	final List<int[]> ties = new ArrayList<>();
	private final Set<String> tieKeys = new HashSet<>();
	/** account → every account it shared a group with, in any version of the groups (the profile journal). */
	final Map<String, Set<String>> groupedOnce = new HashMap<>();

	ComponentGraph(EngineState state)
	{
		this.state = state;
	}

	void noteTie(LedgerRecord r, int[] items)
	{
		if (ItemTags.isLegacy(r) && items.length > 1)
		{
			addTie(items);
		}
	}

	void addTie(int[] items)
	{
		int[] t = items.clone();
		Arrays.sort(t);
		if (tieKeys.add(Arrays.toString(t)))
		{
			ties.add(t);
		}
	}

	void noteGroup(GroupRecord g)
	{
		for (String m : g.getMembers())
		{
			groupedOnce.computeIfAbsent(m, k -> new HashSet<>()).addAll(g.getMembers());
		}
	}

	/**
	 * The accounts whose journals may hold these accounts' transactions, or voids of them: these, and all they were linked with
	 * at some point, by a group or a transfer, over other accounts too. What follows from an account's trade or choice is
	 * written in that account's journal, also for the others it was linked with then, and stays there when the link goes.
	 * Whoever reads an account's transactions reads them all ({@link LiveTransactions}).
	 */
	Set<String> everLinked(Collection<String> accts)
	{
		Set<String> out = new LinkedHashSet<>(accts);
		boolean grew = true;
		while (grew)
		{
			List<String> todo = new ArrayList<>(out);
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
			grew = addTransfers(out); // (a transfer's line stays when it is taken back)
		}
		out.removeIf(a -> !accts.contains(a) && !state.accounts.contains(a));
		return out;
	}

	/** Accounts that were linked with these (transitively) at some point and aren't now: empty unless a group shrank. */
	Set<String> formerlyLinked(Set<String> accts)
	{
		Set<String> out = everLinked(accts);
		out.removeAll(accts);
		return out;
	}

	/** Accounts linked to the given ones by groups and transfer decisions. */
	void addChoice(EngineState.Held h)
	{
		state.choices.add(h);
		LedgerRecord r = h.line.getRecord();
		String id = r instanceof AccountRecord ? null : Edits.idOf(r);
		if (id != null)
		{
			state.latestChoices.merge(id, h, (a, b) -> Edits.changedAt(a.line.getRecord()) > Edits.changedAt(b.line.getRecord()) ? a : b);
		}
		int[] its = h.line.getItems();
		if (r instanceof AccountRecord || its.length == 0)
		{
			state.itemless.add(h);
		}
		else
		{
			for (int i : its)
			{
				List<EngineState.Held> l = state.choicesByItem.computeIfAbsent(i, k -> new ArrayList<>());
				if (l.isEmpty() || l.get(l.size() - 1) != h)
				{
					l.add(h);
				}
			}
		}
		if (h.line.getItems().length >= 2 || r instanceof DecisionRecord && ((DecisionRecord) r).getOp() == DecisionOp.TRANSFER
			&& ((DecisionRecord) r).getToAccount() != null)
		{
			state.tying.add(h);
		}
	}

	Set<String> cluster(Collection<String> seed)
	{
		Set<String> out = new LinkedHashSet<>(seed);
		boolean grew = true;
		while (grew)
		{
			grew = false;
			for (GroupRecord g : state.hot.groups().values())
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
			grew |= addTransfers(out);
		}
		return out;
	}

	/** Adds the other account of every transfer from or to one of these; true when there were new ones. */
	private boolean addTransfers(Set<String> out)
	{
		boolean grew = false;
		for (EngineState.Held h : state.tying)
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
		return grew;
	}

	/** The accounts that share their lots with this one: its groups' members now, itself included. */
	Set<String> group(String account)
	{
		Set<String> out = new LinkedHashSet<>(Collections.singleton(account));
		boolean grew = true;
		while (grew)
		{
			grew = false;
			for (GroupRecord g : state.hot.groups().values())
			{
				if (!Collections.disjoint(out, g.getMembers()))
				{
					grew |= out.addAll(g.getMembers());
				}
			}
		}
		return out;
	}

	/** Splits items into components: items tied by a choice concerning several of them stay together. */
	List<Set<Integer>> components(Set<String> accts, Set<Integer> items)
	{
		Map<Integer, Integer> parent = new HashMap<>();
		for (int i : items)
		{
			parent.put(i, i);
		}
		// one fixpoint over both kinds of tie: an item a legacy result brings in can hit a choice line the first loop
		// already passed over (a legacy tie on A+B and a recipe on B+C). The loops keep their order, so components the
		// first round settles come out exactly as before.
		boolean more = true;
		while (more)
		{
			more = false;
			boolean grew = true;
			while (grew)
			{
				grew = false;
				for (EngineState.Held h : state.tying)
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
							more = true;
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
		}
		Map<Integer, Set<Integer>> groups = new TreeMap<>();
		for (int i : parent.keySet())
		{
			groups.computeIfAbsent(find(parent, i), k -> new TreeSet<>()).add(i);
		}
		return new ArrayList<>(groups.values());
	}

	private static boolean relevantAccount(EngineState.Held h, Set<String> accts)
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
	Set<Integer> scanItems(Set<String> accts) throws IOException
	{
		Set<Integer> items = new TreeSet<>();
		for (String a : accts)
		{
			state.store.loadAll(a, s -> {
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
}
