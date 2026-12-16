package com.flippingutilities.v2.model;

import java.util.List;
import lombok.Builder;
import lombok.Singular;
import lombok.Value;

/**
 * A standing rule: a predicate over fills/movements and what to do with what it matches. The action is either a
 * policy template (type + its argument) or the dismissal of a detector's suggestions.
 * Example: "always treat nature rune buys as used up" = {@code when {items:[561], buy:true}, policy consumed}.
 */
@Value
@Builder(toBuilder = true)
public class Rule
{
	Predicate when;
	/** Policy applied to matches; null when the rule only dismisses. */
	PolicyType policy;
	Pool pool;
	@Singular("addPool")
	List<Pool> pools;
	ProducedMode producedMode;
	/** Auto-dismiss suggestions of {@code when.detector} that match. */
	boolean dismiss;

	/** What a rule matches. Absent fields match everything; all present fields must match. */
	@Value
	@Builder(toBuilder = true)
	public static class Predicate
	{
		@Singular("item")
		List<Integer> items;
		/** true = buys / inflows, false = sells / outflows, null = both. */
		Boolean buy;
		/** Minimum units of the fill or movement. */
		Long minQty;
		/** Minimum gp total of the fill or movement. */
		Long minGp;
		@Singular("account")
		List<String> accounts;
		/** Detector name, for dismiss rules. */
		String detector;
	}
}
