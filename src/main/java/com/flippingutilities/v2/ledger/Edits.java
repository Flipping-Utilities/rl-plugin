package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.Shares;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * When the player last changed a record, and which of two versions of it counts. The PC where it was changed has every version, the
 * others only the last one, and lines come in another order there: whatever is calculated goes by this, never by that order.
 */
public final class Edits
{
	private Edits()
	{
	}

	/** When a choice, a policy or a movement was made or last changed, as the site compares it (push.ts). */
	public static long changedAt(LedgerRecord r)
	{
		if (r instanceof DecisionRecord)
		{
			DecisionRecord d = (DecisionRecord) r;
			return d.getModifiedAt() != null ? d.getModifiedAt() : d.getMadeAt();
		}
		Long at = r instanceof PolicyRecord ? ((PolicyRecord) r).getModifiedAt() : ((MovementRecord) r).getModifiedAt();
		return at != null ? at : 0;
	}

	/**
	 * When the trade was marked, 0 when it never was. 1.x didn't say when: its marks count from the offer's own time, so they win over
	 * a value nobody set, and lose to any edit made since.
	 */
	public static long markedAt(TradeRecord t)
	{
		return t.getModifiedAt() != null ? t.getModifiedAt() : marked(t) ? Math.max(1, t.getUpdatedAt()) : 0;
	}

	public static boolean marked(TradeRecord t)
	{
		return t.isExcluded() || t.isDeleted() || t.getPool() != null || t.getNote() != null;
	}

	public static boolean sameMarks(TradeRecord a, TradeRecord b)
	{
		return a.isExcluded() == b.isExcluded() && a.isDeleted() == b.isDeleted() && a.isGivenBack() == b.isGivenBack()
			&& Objects.equals(a.getPool(), b.getPool()) && Objects.equals(a.getNote(), b.getNote()) && Objects.equals(a.copyOf(), b.copyOf());
	}

	/** {@code last}, with the marks of {@code best}. What the offer did doesn't depend on who marked it. */
	public static TradeRecord withMarksOf(TradeRecord last, TradeRecord best)
	{
		TradeRecord t = last.toBuilder().excluded(best.isExcluded()).deleted(best.isDeleted()).pool(best.getPool()).note(best.getNote())
			.sameAs(best.getSameAs()).modifiedAt(markedAt(best)).build();
		return best.isGivenBack() ? t.givenBack(markedAt(best)) : best.isTaken() ? t.taken(markedAt(best)) : t.notGivenBack();
	}

	/**
	 * The part of a choice that is about units {@code [a, b)} of those it was made for: of what the whole range has (a recipe's
	 * quantities, a cost), its share.
	 */
	public static DecisionRecord part(DecisionRecord d, long a, long b)
	{
		long q = d.getTo() - d.getFrom();
		if (a == 0 && b == q)
		{
			return d;
		}
		return d.toBuilder().from(d.getFrom() + a).to(d.getFrom() + b)
			.otherCost(d.getOtherCost() == null ? null : (Long) Shares.share(d.getOtherCost(), a, b, q))
			.tree(d.getTree() == null ? null : RecipeMatcher.scaleTree(d.getTree(), a, b, q).toBuilder().qty(b - a).build()).build();
	}

	/**
	 * The trade both lines say: what the later one says the offer did, and the marks set last. When one account gave it back and another
	 * one has it now, it is the other's, whoever said so last. (A line without an account is of the journal it is in: it isn't another's.)
	 */
	public static TradeRecord latest(TradeRecord earlier, TradeRecord later)
	{
		if (earlier.isGivenBack() != later.isGivenBack() && earlier.getAccount() != null && later.getAccount() != null
			&& !earlier.getAccount().equals(later.getAccount()))
		{
			return earlier.isGivenBack() ? later : earlier;
		}
		return markedAt(earlier) > markedAt(later) && !sameMarks(earlier, later) ? withMarksOf(later, earlier) : later;
	}

	/** The id of a choice or of a movement the player entered; null for everything else. */
	static String idOf(LedgerRecord r)
	{
		return r instanceof DecisionRecord ? ((DecisionRecord) r).getId()
			: r instanceof PolicyRecord ? ((PolicyRecord) r).getId()
			: r instanceof MovementRecord && ((MovementRecord) r).getOrigin() != Origin.ENGINE ? ((MovementRecord) r).getId() : null;
	}

	/**
	 * The upgrade's answer about old stock ("used up", or the pool of what was carried over) goes for what the player said nothing about:
	 * on units with a choice of their own it doesn't count, whichever came first. The other PC's upgrade can come weeks after that choice.
	 */
	static boolean yields(LedgerRecord upgrade, LedgerRecord own)
	{
		return onUnits(upgrade) && onUnits(own) && ((DecisionRecord) upgrade).getOrigin() == Origin.MIGRATION
			&& ((DecisionRecord) own).getOrigin() != Origin.MIGRATION && ((DecisionRecord) upgrade).getRef().equals(((DecisionRecord) own).getRef())
			&& ((DecisionRecord) upgrade).getFrom() < ((DecisionRecord) own).getTo() && ((DecisionRecord) own).getFrom() < ((DecisionRecord) upgrade).getTo();
	}

	private static boolean onUnits(LedgerRecord r)
	{
		return r instanceof DecisionRecord && ((DecisionRecord) r).isActive() && DecisionIndex.isEventOp(((DecisionRecord) r).getOp())
			&& ((DecisionRecord) r).getRef() != null && ((DecisionRecord) r).getFrom() != null && ((DecisionRecord) r).getTo() != null;
	}

	/** How the id of a choice starts that stands for a result of 1.x ({@link #standsForOne}). */
	public static final String AGAIN = "again-";

	/**
	 * Whether this result of 1.x ended with a trade and is back with it as a choice ({@link #standsForOne}): it doesn't count any more, on any
	 * PC, also when a rebuild makes it again. Any other choice about units of a 1.x result has no place while 1.x's results are kept.
	 *
	 * @param choices by the ref they name
	 */
	public static boolean takesOver(Map<String, List<DecisionRecord>> choices, TransactionRecord x)
	{
		return !choices.isEmpty() && (x.getOutputs().stream().anyMatch(l -> onLeg(choices, l, DecisionOp.RECIPE))
			|| x.getType() == TxKind.WRITEOFF && x.getInputs().stream().anyMatch(l -> onLeg(choices, l, DecisionOp.WRITEOFF)));
	}

	private static boolean onLeg(Map<String, List<DecisionRecord>> choices, Leg l, DecisionOp op)
	{
		return choices.getOrDefault(l.getRef(), Collections.emptyList()).stream()
			.anyMatch(d -> d.getOp() == op && d.getFrom() < l.getTo() && l.getFrom() < d.getTo());
	}

	/**
	 * A choice that "Bring it back" made from a result of 1.x (TradeEdits). Also one that was taken back since, as a recipe that is taken apart
	 * stays apart. Not one that went with its 1.x file ({@link DecisionRecord#givenBack}): the account that has the file next has the result.
	 */
	public static boolean standsForOne(DecisionRecord d)
	{
		return d.getId().startsWith(AGAIN) && !d.isGivenBack() && (d.getOp() == DecisionOp.RECIPE || d.getOp() == DecisionOp.WRITEOFF)
			&& d.getRef() != null && d.getFrom() != null && d.getTo() != null;
	}

	/**
	 * Whether it notes units of old stock the player still has ("Which of these do you still have?"). It changes no result by itself: the units
	 * are open because nothing closed them. But whoever closes the old stock again has to know. And a replay leaves them alone until
	 * {@code madeAt}, when the player said so: what was sold before that keeps the purchases it has.
	 */
	public static boolean isStillHeld(LedgerRecord r)
	{
		if (!(r instanceof DecisionRecord))
		{
			return false;
		}
		DecisionRecord d = (DecisionRecord) r;
		return d.getOrigin() == Origin.MIGRATION && d.getType() == DecisionType.EDIT && d.getOp() == DecisionOp.NONE && d.getItemId() != null
			&& d.getRefs().size() == 1 && Refs.isFill(d.getRefs().get(0)) && d.getFrom() != null && d.getTo() != null && d.getFrom() < d.getTo();
	}

	/** A choice that changes no result (a dismissal, the note of an answer): its place among the others doesn't matter. */
	static boolean neutral(LedgerRecord r)
	{
		return r instanceof DecisionRecord && ((DecisionRecord) r).getRef() == null
			&& (((DecisionRecord) r).getType() == DecisionType.DISMISS || ((DecisionRecord) r).getOp() == DecisionOp.NONE);
	}

	/** When a replay applies a choice: at its last edit. One that was never edited: at the arrival its line carries, on every PC. */
	static long appliedAt(LedgerRecord r, long arrivedAt)
	{
		Long at = r instanceof DecisionRecord ? ((DecisionRecord) r).getModifiedAt() : ((PolicyRecord) r).getModifiedAt();
		return at != null ? at : arrivedAt;
	}

	/**
	 * The order of choices: by their last edit, then by the arrival their line carries (the upgrade dates all of its choices at one
	 * moment, and had them in that order), then by id. The same on every PC.
	 */
	public static int compare(LedgerRecord a, long aArrived, String aId, LedgerRecord b, long bArrived, String bId)
	{
		int c = Long.compare(changedAt(a), changedAt(b));
		if (c == 0)
		{
			c = Long.compare(aArrived, bArrived);
		}
		return c != 0 ? c : aId.compareTo(bId);
	}
}
