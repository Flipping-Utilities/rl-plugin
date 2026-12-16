package com.flippingutilities.v2.model;

import java.util.List;
import lombok.Builder;
import lombok.Singular;
import lombok.Value;

/**
 * A journaled user choice ({@code k = "d"}): an answer to an Unresolved suggestion, a direct edit, a standing rule, or
 * a dismissal. An upsert (last line wins); the engine replays decisions in journal order like facts. What a decision
 * changed is written as voids + transactions with provenance {@code decision:<id>}.
 * <p>
 * Revert (undo): rewrite the decision with {@code revertedAt}; the engine voids the transactions it made and
 * re-matches. Pinned decisions survive a rematch and are replayed by it; unpinned ones (bulk-accepted guesses,
 * migration answers) are dropped by a rematch and their suggestions re-evaluated.
 * <p>
 * The argument fields used by each {@link DecisionOp} are listed in docs/v2/records.md.
 */
@Value
@Builder(toBuilder = true)
public class DecisionRecord implements LedgerRecord
{
	String id;
	/** Account it applies to; null = every account of the profile (rules only). */
	String account;
	DecisionType type;
	DecisionOp op;
	/** Suggestion key this answers or dismisses (answer, dismiss). */
	String key;
	/** Target units: ref + [from, to). */
	String ref;
	Long from;
	Long to;
	/** Other refs the op uses: swap_reverse re-buys, explicit FIFO picks. */
	@Singular("addRef")
	List<String> refs;
	String tradeId;
	Integer itemId;
	Pool pool;
	@Singular("addPool")
	List<Pool> pools;
	WriteoffMode writeoffMode;
	String reason;
	ProducedMode producedMode;
	Long unitValue;
	RecipeNode tree;
	Long otherCost;
	String toAccount;
	/** Allow the op to void and re-match other automatic transactions (shown in the preview). */
	boolean cascade;
	/** rematch: recalculate from this time; rule: effective time for {@code future}. */
	Long since;
	Rule rule;
	ApplyTo applyTo;
	boolean pinned;
	/** Set when the decision is reverted (undo); null while active. */
	Long revertedAt;
	/** Wall-clock time the user made it. */
	long madeAt;
	Origin origin;
	Long modifiedAt;
	String extra;

	@Override
	public String kind()
	{
		return Kinds.DECISION;
	}

	public boolean isActive()
	{
		return revertedAt == null;
	}
}
