package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The player's word on an account: the marks of its trades (excluded, deleted, pool, note) and its choices, over all lines of the
 * journal. The latest edit stands, wherever it was made; of two of the same moment the site's, which keeps the one it got first
 * ({@link #replaces}). The engine takes the line that arrived last instead, and a pulled one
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
		/** This PC's upgrade made it from a 1.x file: as it did. */
		DecisionRecord made;
	}

	/** One line to write again. */
	static final class Again
	{
		final LedgerRecord record;
		final int[] items;
		/** The same edit came back from the site with less in it, not an older one that arrived later (another PC's clock was ahead). */
		final boolean cut;
		/** The arrival of the line it goes after: with an earlier one it wouldn't be the last, and be written again every time. */
		final long after;

		Again(LedgerRecord record, int[] items, boolean cut, long after)
		{
			this.record = record;
			this.items = items;
			this.cut = cut;
			this.after = after;
		}
	}

	private final Map<String, Versions> all = new LinkedHashMap<>();
	/** Those that can stand for a result of 1.x, by the units they name; null: to be gathered again. */
	private Map<String, List<DecisionRecord>> choicesOn;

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
			choicesOn = null;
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
		if (own && r instanceof DecisionRecord && !CarriedChoices.isPlayers((DecisionRecord) r) && CarriedChoices.ofTheFile((DecisionRecord) r))
		{
			e.made = (DecisionRecord) r;
		}
		if (e.best != null && at == e.bestAt && r.equals(e.best))
		{
			e.own |= own;
		}
		else if (e.best == null || at > e.bestAt || (at == e.bestAt && replaces(r, own, e)))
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

	/**
	 * Of two edits of one moment: two PCs changed the same version, that of a PC whose clock is ahead, and didn't hear of each other. The
	 * site keeps the one it got first, so every PC does. But a recipe that came back cut is no other edit.
	 */
	private static boolean replaces(LedgerRecord r, boolean own, Versions e)
	{
		if (cutCopy(e.best, r))
		{
			return true;
		}
		return !cutCopy(r, e.best) && (own == e.own || !own);
	}

	/** Whether this is that recipe as a site that reads one product only gives it back. */
	private static boolean cutCopy(LedgerRecord cut, LedgerRecord whole)
	{
		return cut instanceof DecisionRecord && LedgerSync.needsProducts(whole)
			&& RecordCodec.toJson(cut).equals(RecordCodec.toJson(((DecisionRecord) whole).toBuilder()
				.tree(cut(((DecisionRecord) whole).getTree())).build()));
	}

	private static RecipeNode cut(RecipeNode n)
	{
		RecipeNode.RecipeNodeBuilder out = n.toBuilder().clearCoProducts().weight(0).clearChildren();
		n.getChildren().forEach(c -> out.child(cut(c)));
		return out.build();
	}

	/** The account gave the trade back later than this line of it was marked. */
	boolean gaveBack(TradeRecord t)
	{
		Versions e = all.get("t:" + t.getId());
		return e != null && ((TradeRecord) e.best).isGivenBack() && Edits.markedAt(t) < e.bestAt;
	}

	/** When a trade was marked last; 0: never. */
	long markedAt(String trade)
	{
		Versions e = all.get("t:" + trade);
		return e == null ? 0 : e.bestAt;
	}

	/** How a result of 1.x ended with what the player said of its trades and units; {@code NO}: it didn't. */
	LedgerSync.End ends(TransactionRecord x)
	{
		if (choicesOn == null)
		{
			choicesOn = new HashMap<>();
			for (Versions e : all.values())
			{
				if (e.best instanceof DecisionRecord && Edits.standsForOne((DecisionRecord) e.best))
				{
					choicesOn.computeIfAbsent(((DecisionRecord) e.best).getRef(), k -> new ArrayList<>()).add((DecisionRecord) e.best);
				}
			}
		}
		if (Edits.takesOver(choicesOn, x))
		{
			return LedgerSync.End.BY_CHOICE;
		}
		return TradeEdits.tradesOf(x).stream().map(id -> all.get("t:" + id)).anyMatch(e -> e != null && (((TradeRecord) e.best).isDeleted()
			|| ((TradeRecord) e.best).isExcluded())) ? LedgerSync.End.BY_TRADE : LedgerSync.End.NO;
	}

	/** Whether the result names an order that is the copy of another record ({@link SameOrders}). */
	boolean namesACopy(TransactionRecord x)
	{
		return TradeEdits.tradesOf(x).stream().map(id -> all.get("t:" + id)).anyMatch(e -> e != null && ((TradeRecord) e.best).copyOf() != null);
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
				if ((Edits.markedAt(last) < e.bestAt || !e.own) && !Edits.sameMarks(best, last))
				{
					// (the facts of the later line: what the offer did doesn't depend on who marked it)
					out.add(new Again(Edits.withMarksOf(last, best), e.items, false, e.lastArrived));
				}
			}
			else if (!RecordCodec.toJson(e.best).equals(RecordCodec.toJson(e.last)))
			{
				out.add(new Again(e.best, e.items, e.own && Edits.changedAt(e.last) == e.bestAt, e.lastArrived));
			}
		}
		return out;
	}

	/** The trades given back up to {@code until}, by that edit. */
	List<Again> givenBack(long until)
	{
		List<Again> out = new ArrayList<>();
		for (Versions e : all.values())
		{
			if (e.bestAt <= until && e.best instanceof TradeRecord && ((TradeRecord) e.best).isGivenBack())
			{
				out.add(new Again(e.best, e.items, false, e.lastArrived));
			}
		}
		return out;
	}

	/** The recipes and pools of a 1.x file given back up to {@code until}, that an upgrade here made: later than that. */
	List<Again> choicesTakenAgain(long until)
	{
		List<Again> out = new ArrayList<>();
		for (Versions e : all.values())
		{
			if (e.made != null && e.bestAt <= until && ((DecisionRecord) e.best).isGivenBack())
			{
				out.add(new Again(e.made.taken(e.bestAt + 1), e.items, false, e.lastArrived));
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
				out.add(new Again(e.best, e.items, false, e.lastArrived));
			}
		}
		return out;
	}
}
