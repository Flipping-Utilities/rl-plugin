package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.ledger.ComponentBuilder.JournalLine;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.TradeRecord;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the player does now comes after everything they saw when they did it, on every PC, also when this PC's clock was set back
 * since or another one's is ahead: the times a command's records carry are moved behind those of what is there.
 */
final class EditTimes
{
	private final EngineState state;

	EditTimes(EngineState state)
	{
		this.state = state;
	}

	/** Choices of one command, with their times. */
	List<LedgerRecord> after(List<? extends LedgerRecord> rs)
	{
		List<LedgerRecord> out = new ArrayList<>(rs.size());
		Map<Integer, Long> newest = new HashMap<>();
		LedgerRecord before = null;
		for (LedgerRecord r : afterWhatTheySaw(rs))
		{
			if (!(r instanceof DecisionRecord || r instanceof PolicyRecord))
			{
				out.add(r);
				continue;
			}
			EngineState.Held own = state.latestChoices.get(Edits.idOf(r));
			long last = own == null ? Long.MIN_VALUE : Edits.changedAt(own.line.getRecord());
			if (!Edits.neutral(r))
			{
				int[] items = ItemTags.itemsOf(r, state.hot, null);
				if (items.length == 0)
				{
					last = Math.max(last, newest(state.latestChoices.values()));
				}
				else
				{
					last = Math.max(last, newest.computeIfAbsent(-1, k -> newest(state.itemless)));
					for (int i : items)
					{
						last = Math.max(last, newest.computeIfAbsent(i, k -> newest(state.choicesByItem.getOrDefault(k, Collections.emptyList()))));
					}
				}
			}
			if (before != null)
			{
				// (the choices of a command in its order; two of one moment go by their ids)
				long t = Edits.changedAt(before);
				last = Math.max(last, Edits.idOf(before).compareTo(Edits.idOf(r)) < 0 ? t - 1 : t);
			}
			if (Edits.changedAt(r) <= last)
			{
				r = r instanceof DecisionRecord ? ((DecisionRecord) r).toBuilder().modifiedAt(last + 1).build()
					: ((PolicyRecord) r).toBuilder().modifiedAt(last + 1).build();
			}
			out.add(r);
			before = r;
		}
		return out;
	}

	private static long newest(Collection<EngineState.Held> choices)
	{
		long out = Long.MIN_VALUE;
		for (EngineState.Held h : choices)
		{
			LedgerRecord r = h.line.getRecord();
			if ((r instanceof DecisionRecord || r instanceof PolicyRecord) && !Edits.neutral(r))
			{
				out = Math.max(out, Edits.changedAt(r));
			}
		}
		return out;
	}

	/** Changed marks of a trade, and movements entered by hand, after the versions of them in these lines. */
	static List<LedgerRecord> after(List<? extends LedgerRecord> rs, List<JournalLine> lines)
	{
		List<LedgerRecord> out = new ArrayList<>(rs);
		for (int i = 0; i < out.size(); i++)
		{
			LedgerRecord r = out.get(i);
			if (!(r instanceof TradeRecord || r instanceof MovementRecord))
			{
				continue;
			}
			for (JournalLine o : lines)
			{
				r = after(r, o.line.getRecord());
			}
			out.set(i, r);
		}
		return out;
	}

	/** {@code r}, after {@code was} when that is a version of it. */
	static LedgerRecord after(LedgerRecord r, LedgerRecord was)
	{
		if (r instanceof TradeRecord && was instanceof TradeRecord && ((TradeRecord) was).getId().equals(((TradeRecord) r).getId()))
		{
			TradeRecord t = (TradeRecord) r, before = (TradeRecord) was;
			// (without a time it is what the offer did, not an edit)
			if (t.getModifiedAt() != null && t.getModifiedAt() <= Edits.markedAt(before) && !Edits.sameMarks(t, before))
			{
				return t.toBuilder().modifiedAt(Edits.markedAt(before) + 1).build();
			}
		}
		else if (r instanceof MovementRecord && was instanceof MovementRecord && ((MovementRecord) was).getId().equals(((MovementRecord) r).getId())
			&& Edits.changedAt(r) <= Edits.changedAt(was) && !r.equals(was))
		{
			return ((MovementRecord) r).toBuilder().modifiedAt(Edits.changedAt(was) + 1).build();
		}
		return r;
	}

	/**
	 * Moves, write-offs and transfers are replayed by the time they were made ({@link DecisionIndex#decisionKey}), on every PC. A
	 * new one on units an earlier one has comes after that one, also within the same millisecond and when the PC's clock was set
	 * back meanwhile: its time is moved behind it. A changed one (undone, redone) keeps its time. Only the user's own edits, which
	 * mean "from now on": an answer about a sale is dated before that sale on purpose.
	 */
	private List<LedgerRecord> afterWhatTheySaw(List<? extends LedgerRecord> rs)
	{
		List<LedgerRecord> out = new ArrayList<>(rs.size());
		for (LedgerRecord r : rs)
		{
			if (!(r instanceof DecisionRecord) || ((DecisionRecord) r).getType() != DecisionType.EDIT || !onUnits((DecisionRecord) r))
			{
				out.add(r);
				continue;
			}
			DecisionRecord d = (DecisionRecord) r;
			Map<String, DecisionRecord> known = new LinkedHashMap<>();
			for (int item : ItemTags.itemsOf(d, state.hot, null))
			{
				for (EngineState.Held h : state.choicesByItem.getOrDefault(item, Collections.emptyList()))
				{
					noteOnSameUnits(known, h.line.getRecord(), d);
				}
			}
			out.forEach(x -> noteOnSameUnits(known, x, d));
			DecisionRecord same = known.remove(d.getId());
			long at = same != null ? same.getMadeAt() : known.values().stream().filter(DecisionRecord::isActive)
				.mapToLong(DecisionRecord::getMadeAt).filter(t -> t >= d.getMadeAt()).max().orElse(d.getMadeAt() - 1) + 1;
			out.add(at == d.getMadeAt() ? d : d.toBuilder().madeAt(at).build());
		}
		return out;
	}

	private static boolean onUnits(DecisionRecord d)
	{
		return DecisionIndex.isEventOp(d.getOp()) && d.getRef() != null && d.getFrom() != null && d.getTo() != null;
	}

	/** The latest version of each choice on units of {@code d}. */
	private static void noteOnSameUnits(Map<String, DecisionRecord> known, LedgerRecord r, DecisionRecord d)
	{
		if (r instanceof DecisionRecord && onUnits((DecisionRecord) r) && ((DecisionRecord) r).getRef().equals(d.getRef())
			&& ((DecisionRecord) r).getFrom() < d.getTo() && d.getFrom() < ((DecisionRecord) r).getTo())
		{
			known.merge(((DecisionRecord) r).getId(), (DecisionRecord) r, (a, b) -> Edits.changedAt(a) > Edits.changedAt(b) ? a : b);
		}
	}
}
