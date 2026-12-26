package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.storage.AccountStore;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import lombok.extern.slf4j.Slf4j;

/**
 * What the player chose, in force again in a history that was made anew: deleted trades, answers, moves, rules. The lines go into its
 * journal as they were, with their own times: which of two choices came last decides a result, here as on every other PC. Each goes with
 * the items of what it names, as a line can lack them, and only the items a line has are recalculated.
 */
@Slf4j
final class CarriedChoices
{
	/** Of what the choices name ({@link #names}): its item. */
	private final Map<String, Integer> items = new HashMap<>();
	/** The recipes and pools this history got from the 1.x file: what they say, and their ids. */
	private final Map<String, String> made = new HashMap<>();

	private CarriedChoices(AccountStore store, List<StoredRecord> choices) throws IOException
	{
		Set<String> named = new HashSet<>();
		choices.forEach(c -> named.addAll(names(c.getRecord())));
		store.loadAll(e ->
		{
			LedgerRecord r = e.getRecord();
			if (r instanceof TradeRecord)
			{
				note(named, "f:" + ((TradeRecord) r).getId(), ((TradeRecord) r).getItemId());
			}
			else if (r instanceof FillRecord)
			{
				note(named, "f:" + ((FillRecord) r).getTradeId() + ':' + ((FillRecord) r).getSeq(), ((FillRecord) r).getItemId());
			}
			else if (r instanceof MovementRecord)
			{
				note(named, ((MovementRecord) r).ref(), ((MovementRecord) r).getItemId());
			}
			else if (r instanceof DecisionRecord && ofTheFile((DecisionRecord) r))
			{
				made.put(content((DecisionRecord) r), ((DecisionRecord) r).getId());
			}
		});
	}

	/**
	 * Whether a rebuild has to carry it: not what the upgrade makes of the 1.x file by itself, as long as the player left it alone. An
	 * answer about old stock, given in the upgrade's wizard, is the player's too, and what they had still ({@link StillHeld}).
	 */
	static boolean isPlayers(DecisionRecord d)
	{
		return d.getOrigin() != Origin.MIGRATION || d.getModifiedAt() != null || com.flippingutilities.v2.ledger.Edits.isStillHeld(d);
	}

	/** An answer about old stock, given in the upgrade's wizard. */
	static boolean isOldStock(LedgerRecord r)
	{
		return r instanceof DecisionRecord && ((DecisionRecord) r).getOrigin() == Origin.MIGRATION && ((DecisionRecord) r).getKey() != null;
	}

	/** What this history got from the 1.x file, for those of its choices the account had given back: later than that ({@code again}, by id). */
	static List<StoredRecord> takenAgain(AccountStore store, Map<String, Long> again) throws IOException
	{
		List<StoredRecord> out = new ArrayList<>();
		if (!again.isEmpty())
		{
			store.loadAll(e ->
			{
				LedgerRecord r = e.getRecord();
				if (r instanceof DecisionRecord && ofTheFile((DecisionRecord) r) && again.containsKey(((DecisionRecord) r).getId()))
				{
					out.add(takenAgain(StoredRecord.of(e.getArrivedAt(), e.getItems(), r), again));
				}
			});
		}
		return out;
	}

	/** The same choice, later than when the account gave it back. */
	static StoredRecord takenAgain(StoredRecord choice, Map<String, Long> again)
	{
		DecisionRecord d = (DecisionRecord) choice.getRecord();
		return again.containsKey(d.getId()) ? StoredRecord.of(choice.getArrivedAt(), choice.getItems(), d.taken(again.get(d.getId()))) : choice;
	}

	/** A recipe or a pool as 1.x had it, whether the player changed it since or not. */
	static boolean ofTheFile(DecisionRecord d)
	{
		return d.getOrigin() == Origin.MIGRATION && d.getKey() == null && !com.flippingutilities.v2.ledger.Edits.isStillHeld(d);
	}

	private static String content(DecisionRecord d)
	{
		return d.getOp() + " " + d.getRef() + " " + d.getFrom() + "-" + d.getTo();
	}

	/**
	 * Ledger thread. {@code store} has the trades already.
	 *
	 * @param choices in the order they were made, as their lines were
	 * @return the choices in force that don't fit this history: they are logged, and stay in its journal without effect
	 */
	static Set<String> apply(LedgerEngine engine, AccountStore store, String hash, List<StoredRecord> choices) throws IOException
	{
		if (choices.isEmpty())
		{
			return Collections.emptySet();
		}
		CarriedChoices known = new CarriedChoices(store, choices);
		List<StoredRecord> lines = new ArrayList<>();
		// a choice is written once per change of it: the last one counts
		Map<String, LedgerRecord> last = new HashMap<>();
		for (StoredRecord choice : choices)
		{
			StoredRecord c = known.underItsId(choice);
			if (c != null)
			{
				lines.add(known.line(c));
				last.put(id(c.getRecord()), c.getRecord());
			}
		}
		Set<String> lost = new TreeSet<>();
		for (Map.Entry<String, String> e : engine.carryChoices(hash, lines).join().entrySet())
		{
			LedgerRecord r = last.get(e.getKey());
			// (old stock that 1.x's own results close needs no answer; in To review otherwise)
			if (r instanceof DecisionRecord ? ((DecisionRecord) r).isActive() && ((DecisionRecord) r).getOrigin() != Origin.MIGRATION : r instanceof PolicyRecord && !((PolicyRecord) r).isDeleted())
			{
				lost.add(e.getKey());
				log.warn("account {}: the choice {} doesn't fit its history any more and has no effect: {}", hash, e.getKey(), e.getValue());
			}
		}
		return lost;
	}

	/**
	 * What the player changed of the file's own recipes, under the id this history has the recipe under: ids count the file's recipes, so
	 * they move when 1.x lost one. Null when its id is another recipe's now, and it isn't in the file any more.
	 */
	private StoredRecord underItsId(StoredRecord c)
	{
		if (!(c.getRecord() instanceof DecisionRecord) || !ofTheFile((DecisionRecord) c.getRecord()))
		{
			return c;
		}
		DecisionRecord d = (DecisionRecord) c.getRecord();
		String id = made.get(content(d));
		if (id == null)
		{
			return made.containsValue(d.getId()) ? null : c;
		}
		return id.equals(d.getId()) ? c : StoredRecord.of(c.getArrivedAt(), c.getItems(), d.toBuilder().id(id).build());
	}

	private StoredRecord line(StoredRecord c)
	{
		Set<Integer> its = new TreeSet<>();
		for (int i : c.getItems())
		{
			its.add(i);
		}
		for (String name : names(c.getRecord()))
		{
			if (items.containsKey(name))
			{
				its.add(items.get(name));
			}
		}
		return StoredRecord.of(c.getArrivedAt(), its.stream().mapToInt(Integer::intValue).toArray(), c.getRecord());
	}

	private void note(Set<String> named, String name, int item)
	{
		if (named.contains(name))
		{
			items.put(name, item);
		}
	}

	private static String id(LedgerRecord r)
	{
		return r instanceof DecisionRecord ? ((DecisionRecord) r).getId() : r instanceof PolicyRecord ? ((PolicyRecord) r).getId() : "";
	}

	/** The ids of the trades a choice is about. */
	static Set<String> trades(LedgerRecord choice)
	{
		Set<String> out = new HashSet<>();
		if (choice instanceof DecisionRecord)
		{
			DecisionRecord d = (DecisionRecord) choice;
			if (d.getTradeId() != null)
			{
				out.add(d.getTradeId());
			}
			for (String ref : d.getRefs())
			{
				if (Refs.isFill(ref))
				{
					out.add(Refs.id(ref));
				}
			}
			if (d.getRef() != null && Refs.isFill(d.getRef()))
			{
				out.add(Refs.id(d.getRef()));
			}
		}
		return out;
	}

	/** The trades ({@code f:<id>}), fills ({@code f:<id>:<n>}) and movements ({@code m:<id>}) a choice is about. */
	private static Set<String> names(LedgerRecord r)
	{
		Set<String> out = new LinkedHashSet<>();
		if (r instanceof DecisionRecord)
		{
			DecisionRecord d = (DecisionRecord) r;
			if (d.getTradeId() != null)
			{
				out.add("f:" + d.getTradeId());
			}
			out.addAll(d.getRefs());
			if (d.getRef() != null)
			{
				out.add(d.getRef());
			}
		}
		return out;
	}
}
