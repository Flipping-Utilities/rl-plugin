package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/**
 * One group of the pre-2.0 backlog ("Older than 2.0"): suggestions of one kind and age bucket, answered together.
 * Totals are at cost (what the sales or held units cost) and worth now (today's price), so a bulk answer can be
 * weighed before it is given.
 */
@Value
@Builder
public class OlderGroup
{
	/** Stable id for the bulk answer: "kind|bucket". */
	String key;
	UnresolvedKind kind;
	/** "Under 90 days", "90 days to 1 year", "Over 1 year". */
	String age;
	int count;
	/** Sale value (sales) or cost (held units) of the group. */
	long atCost;
	/** Units valued at today's price, or null when no price is known. */
	Long worthNow;
	/** Of {@link #count}, how many have a sure guess (engine-checked). */
	int sure;
	/** Of {@link #count}, guesses that may be sure, still waiting for their engine check (it runs while the group is shown). */
	int checking;
	/** Bulk answers, best first; the first is the group's usual guess. */
	@Builder.Default
	List<Answer> answers = Collections.emptyList();
	/** One line on an answer the group doesn't offer and why (a loss out of scale), or null. */
	String note;
	/** Up to a few examples, for the row's tooltip: "Torva platebody, Saradomin brew(4), …". */
	String examples;

	@Value
	public static class Answer
	{
		String id;
		String label;
		/** "profit +12.4M" or "stays out of profit", estimated from the detectors' guesses. */
		String effect;
	}
}
