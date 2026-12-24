package com.flippingutilities.v2.runtime;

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
import java.util.Objects;

/**
 * The player's word on an account: the marks of its trades (excluded, deleted, pool, note) and its choices, over all lines of the
 * journal. The latest edit stands, wherever it was made. The engine takes the line that arrived last instead, and a pulled one
 * can be older, or poorer: the site keeps a trade nobody edited there as not excluded, and a site of an older format cuts what it
 * doesn't know out of a choice. {@link #overruled} says what to write again then.
 */
final class LatestEdits
{
	/** One trade or choice. */
	private static final class Edits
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

		Again(LedgerRecord record, int[] items)
		{
			this.record = record;
			this.items = items;
		}
	}

	private final Map<String, Edits> all = new LinkedHashMap<>();

	/**
	 * When the trade was marked, 0 when it never was. 1.x didn't say when: its marks count from the offer's own time, so they win over
	 * a value nobody set, and lose to any edit made since.
	 */
	static long markedAt(TradeRecord t)
	{
		return t.getModifiedAt() != null ? t.getModifiedAt() : marked(t) ? Math.max(1, t.getUpdatedAt()) : 0;
	}

	private static boolean marked(TradeRecord t)
	{
		return t.isExcluded() || t.isDeleted() || t.getPool() != null || t.getNote() != null;
	}

	/** The trade as the site has to get it: marks without a time would lose to the site's "nothing set". */
	static LedgerRecord dated(LedgerRecord r)
	{
		if (!(r instanceof TradeRecord) || ((TradeRecord) r).getModifiedAt() != null || !marked((TradeRecord) r))
		{
			return r;
		}
		return ((TradeRecord) r).toBuilder().modifiedAt(markedAt((TradeRecord) r)).build();
	}

	/** When a choice was made or last changed, as the site compares it (push.ts). */
	static long changedAt(LedgerRecord r)
	{
		if (r instanceof DecisionRecord)
		{
			DecisionRecord d = (DecisionRecord) r;
			return d.getModifiedAt() != null ? d.getModifiedAt() : d.getMadeAt();
		}
		if (r instanceof PolicyRecord)
		{
			PolicyRecord p = (PolicyRecord) r;
			return p.getModifiedAt() != null ? p.getModifiedAt() : 0;
		}
		MovementRecord m = (MovementRecord) r;
		return m.getModifiedAt() != null ? m.getModifiedAt() : 0;
	}

	/** One line of the journal, in any order. */
	void line(LedgerRecord r, boolean own, long arrivedAt, long position, int[] items)
	{
		String key;
		long at;
		if (r instanceof TradeRecord)
		{
			key = "t:" + ((TradeRecord) r).getId();
			at = markedAt((TradeRecord) r);
			if (at == 0 && !all.containsKey(key))
			{
				return; // nobody marked it (so far): nearly all of them
			}
		}
		else if (r instanceof DecisionRecord)
		{
			key = "d:" + ((DecisionRecord) r).getId();
			at = changedAt(r);
		}
		else if (r instanceof PolicyRecord)
		{
			key = "p:" + ((PolicyRecord) r).getId();
			at = changedAt(r);
		}
		else if (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE)
		{
			key = "m:" + ((MovementRecord) r).getId();
			at = changedAt(r);
		}
		else
		{
			return;
		}
		Edits e = all.computeIfAbsent(key, k -> new Edits());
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
		for (Edits e : all.values())
		{
			if (e.last == e.best)
			{
				continue;
			}
			if (e.best instanceof TradeRecord)
			{
				TradeRecord best = (TradeRecord) e.best, last = (TradeRecord) e.last;
				if (markedAt(last) < e.bestAt && !sameMarks(best, last))
				{
					// (the facts of the later line: what the offer did doesn't depend on who marked it)
					TradeRecord again = last.toBuilder().excluded(best.isExcluded()).deleted(best.isDeleted()).pool(best.getPool())
						.note(best.getNote()).modifiedAt(e.bestAt).build();
					out.add(new Again(best.isGivenBack() ? again.givenBack(e.bestAt) : again.notGivenBack(), e.items));
				}
			}
			else if (!RecordCodec.toJson(e.best).equals(RecordCodec.toJson(e.last)))
			{
				out.add(new Again(e.best, e.items));
			}
		}
		return out;
	}

	/** The trades given back up to {@code until}, by that edit. */
	List<Again> givenBack(long until)
	{
		List<Again> out = new ArrayList<>();
		for (Edits e : all.values())
		{
			if (e.bestAt <= until && e.best instanceof TradeRecord && ((TradeRecord) e.best).isGivenBack())
			{
				out.add(new Again(e.best, e.items));
			}
		}
		return out;
	}

	private static boolean sameMarks(TradeRecord a, TradeRecord b)
	{
		return a.isExcluded() == b.isExcluded() && a.isDeleted() == b.isDeleted() && a.isGivenBack() == b.isGivenBack() && Objects.equals(a.getPool(), b.getPool())
			&& Objects.equals(a.getNote(), b.getNote());
	}

	/** This PC's choices {@code which} accepts, with their latest content. */
	List<Again> choices(java.util.function.Predicate<LedgerRecord> which)
	{
		List<Again> out = new ArrayList<>();
		for (Edits e : all.values())
		{
			if (e.own && !(e.best instanceof TradeRecord) && which.test(e.best))
			{
				out.add(new Again(e.best, e.items));
			}
		}
		return out;
	}
}
