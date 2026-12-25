package com.flippingutilities.v2.ui.model;

import com.flippingutilities.v2.model.Confidence;
import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/** The Unresolved view: open rows by group, the pre-2.0 backlog count and what was resolved this month. */
@Value
@Builder(toBuilder = true)
public class UnresolvedSnapshot
{
	public static final UnresolvedSnapshot EMPTY = UnresolvedSnapshot.builder().build();

	/** Sale value not counted in profit until these are sorted out. */
	long notCounted;
	/** Open rows (2.0 era), most gp first within each kind. */
	@Builder.Default
	List<UnresolvedRow> rows = Collections.emptyList();
	/** Answered sales that sold more: asked about again when their order ends. In {@link #notCounted}, not in {@link #rows}. */
	int waiting;
	/** Rows seen for the first time since the view was last opened. */
	int newCount;
	/** Pre-2.0 backlog, handled in bulk. */
	int olderCount;
	/** Answers given in the last 30 days. */
	int answered;
	/** What the sure guesses are ("recipes"), for the bulk button. */
	String sureWhat;
	/** True until the first full detector pass is done (the list may still grow). */
	boolean scanning;
	/** A background bulk answer in progress ("Sorting out 1,204 recipes: 40%"), or null. */
	String bulkProgress;

	/**
	 * Guesses "Accept N sure guesses" would apply: the engine's batch check of the sure recipes and decants, which leaves
	 * out guesses that change each other's result; -1: count the sure rows (sample data).
	 */
	@Builder.Default
	long sureGuesses = -1;
	/** Exact profit change of accepting them (the batch preview), or null. */
	Long sureProfit;
	/** Sure rows the batch check leaves for a one-by-one answer. */
	int sureNeedsLook;
	/** Sure rows still being checked together: the button waits for the check (it never shows an unchecked count). */
	int sureChecking;

	public long sureCount()
	{
		return sureGuesses >= 0 ? sureGuesses : rows.stream().filter(r -> r.getConfidence() == Confidence.SURE).count();
	}

	public boolean allCaughtUp()
	{
		return rows.isEmpty() && waiting == 0;
	}
}
