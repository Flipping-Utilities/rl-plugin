package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TradeRecord;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The player's word on an account: the marks of its trades (excluded, deleted, pool, note) and its choices, over all lines of the
 * journal. The latest edit stands, wherever it was made. The engine takes the line that arrived last instead, and a pulled one
 * can be older, or poorer: the site keeps a trade nobody edited there as not excluded, and a site of an older format cuts what it
 * doesn't know out of a choice. {@link #overruled} says what to write again then.
 */
final class LatestEdits
{
	/** One trade or choice. */
	private static final class Versions
	{
		LedgerRecord best;
		int[] items;
		long bestAt;
		boolean own;
		/** The line the engine goes by: the last one to arrive. */
		LedgerRecord last;
		long lastArrived;
		long lastPosition;
	}

	/** One line to write again. */
	static final class Again
	{
		final LedgerRecord record;
		final int[] items;
		/** The same edit came back from the site with less in it, not an older one that arrived later (another PC's clock was ahead). */
		final boolean cut;

		Again(LedgerRecord record, int[] items, boolean cut)
		{
			this.record = record;
			this.items = items;
			this.cut = cut;
		}
	}

	private final Map<String, Versions> all = new LinkedHashMap<>();

	/** The trade as the site has to get it: marks without a time would lose to the site's "nothing set". */
	static LedgerRecord dated(LedgerRecord r)
	{
		if (!(r instanceof TradeRecord) || ((TradeRecord) r).getModifiedAt() != null || !Edits.marked((TradeRecord) r))
		{
			return r;
		}
		return ((TradeRecord) r).toBuilder().modifiedAt(Edits.markedAt((TradeRecord) r)).build();
	}

	/** One line of the journal, in any order. */
	void line(LedgerRecord r, boolean own, long arrivedAt, long position, int[] items)
	{
		String key;
		long at;
		if (r instanceof TradeRecord)
		{
			key = "t:" + ((TradeRecord) r).getId();
			at = Edits.markedAt((TradeRecord) r);
			if (at == 0 && !all.containsKey(key))
			{
				return; // nobody marked it (so far): nearly all of them
			}
		}
		else if (r instanceof DecisionRecord)
		{
			key = "d:" + ((DecisionRecord) r).getId();
			at = Edits.changedAt(r);
		}
		else if (r instanceof PolicyRecord)
		{
			key = "p:" + ((PolicyRecord) r).getId();
			at = Edits.changedAt(r);
		}
		else if (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE)
		{
			key = "m:" + ((MovementRecord) r).getId();
			at = Edits.changedAt(r);
		}
		else
		{
			return;
		}
		Versions e = all.computeIfAbsent(key, k -> new Versions());
		if (e.best == null || at > e.bestAt || (at == e.bestAt && own))
		{
			e.best = r;
			e.bestAt = at;
			e.own = own;
			e.items = items;
		}
		if (e.last == null || arrivedAt > e.lastArrived || (arrivedAt == e.lastArrived && position > e.lastPosition))
		{
			e.last = r;
			e.lastArrived = arrivedAt;
			e.lastPosition = position;
		}
	}

	/** What the engine has otherwise than the latest edit: the lines that put it right. */
	List<Again> overruled()
	{
		List<Again> out = new ArrayList<>();
		for (Versions e : all.values())
		{
			if (e.last == e.best)
			{
				continue;
			}
			if (e.best instanceof TradeRecord)
			{
				TradeRecord best = (TradeRecord) e.best, last = (TradeRecord) e.last;
				if (Edits.markedAt(last) < e.bestAt && !Edits.sameMarks(best, last))
				{
					// (the facts of the later line: what the offer did doesn't depend on who marked it)
					out.add(new Again(Edits.withMarksOf(last, best), e.items, false));
				}
			}
			else if (!RecordCodec.toJson(e.best).equals(RecordCodec.toJson(e.last)))
			{
				out.add(new Again(e.best, e.items, e.own && Edits.changedAt(e.last) == e.bestAt));
			}
		}
		return out;
	}

	/** This PC's choices {@code which} accepts, with their latest content. */
	List<Again> choices(java.util.function.Predicate<LedgerRecord> which)
	{
		List<Again> out = new ArrayList<>();
		for (Versions e : all.values())
		{
			if (e.own && !(e.best instanceof TradeRecord) && which.test(e.best))
			{
				out.add(new Again(e.best, e.items, false));
			}
		}
		return out;
	}
}
