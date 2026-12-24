package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.storage.AccountStore;
import java.io.IOException;
import java.util.ArrayList;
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
 * journal as they were, with their own times: which of two choices came last decides a result. Each goes with the items of what it
 * names, as a line can lack them, and only the items a line has are recalculated.
 */
@Slf4j
final class CarriedChoices
{
	/** Of what the choices name ({@link #names}): its item, and when it came into the journal. */
	private final Map<String, Integer> items = new HashMap<>();
	private final Map<String, Long> arrivals = new HashMap<>();

	private CarriedChoices(AccountStore store, List<StoredRecord> choices) throws IOException
	{
		Set<String> named = new HashSet<>();
		choices.forEach(c -> named.addAll(names(c.getRecord())));
		if (named.isEmpty())
		{
			return;
		}
		store.loadAll(e ->
		{
			LedgerRecord r = e.getRecord();
			if (r instanceof TradeRecord)
			{
				note(named, "f:" + ((TradeRecord) r).getId(), ((TradeRecord) r).getItemId(), e.getArrivedAt());
			}
			else if (r instanceof FillRecord)
			{
				note(named, "f:" + ((FillRecord) r).getTradeId() + ':' + ((FillRecord) r).getSeq(), ((FillRecord) r).getItemId(), e.getArrivedAt());
			}
			else if (r instanceof MovementRecord)
			{
				note(named, ((MovementRecord) r).ref(), ((MovementRecord) r).getItemId(), e.getArrivedAt());
			}
		});
	}

	/**
	 * Ledger thread. {@code store} has the trades already.
	 *
	 * @param choices in the order they were made, as their lines were
	 * @return how many of the choices in force don't fit this history: they are logged, and stay in its journal without effect
	 */
	static int apply(LedgerEngine engine, AccountStore store, String hash, List<StoredRecord> choices) throws IOException
	{
		if (choices.isEmpty())
		{
			return 0;
		}
		CarriedChoices known = new CarriedChoices(store, choices);
		List<StoredRecord> lines = new ArrayList<>();
		// a choice is written once per change of it: the last one counts
		Map<String, LedgerRecord> last = new HashMap<>();
		for (StoredRecord c : choices)
		{
			lines.add(known.line(c));
			last.put(id(c.getRecord()), c.getRecord());
		}
		int lost = 0;
		for (Map.Entry<String, String> e : engine.carryChoices(hash, lines).join().entrySet())
		{
			LedgerRecord r = last.get(e.getKey());
			if (r instanceof DecisionRecord ? ((DecisionRecord) r).isActive() : r instanceof PolicyRecord && !((PolicyRecord) r).isDeleted())
			{
				lost++;
				log.warn("account {}: the choice {} doesn't fit its history any more and has no effect: {}", hash, e.getKey(), e.getValue());
			}
		}
		return lost;
	}

	private StoredRecord line(StoredRecord c)
	{
		Set<Integer> its = new TreeSet<>();
		for (int i : c.getItems())
		{
			its.add(i);
		}
		long at = c.getArrivedAt();
		for (String name : names(c.getRecord()))
		{
			if (items.containsKey(name))
			{
				its.add(items.get(name));
				// an order the 1.x file has a part of gets the rest as one fill, which arrives now: no choice about it can come before it
				at = Math.max(at, arrivals.get(name));
			}
		}
		return StoredRecord.of(at, its.stream().mapToInt(Integer::intValue).toArray(), c.getRecord());
	}

	private void note(Set<String> named, String name, int item, long arrivedAt)
	{
		if (named.contains(name))
		{
			items.put(name, item);
			arrivals.merge(name, arrivedAt, Math::min);
		}
	}

	private static String id(LedgerRecord r)
	{
		return r instanceof DecisionRecord ? ((DecisionRecord) r).getId() : r instanceof PolicyRecord ? ((PolicyRecord) r).getId() : "";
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
