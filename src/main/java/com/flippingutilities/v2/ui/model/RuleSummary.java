package com.flippingutilities.v2.ui.model;

import lombok.Value;

/** What "Always do this…" would add for a choice: the rule in words and what it would change in the past. */
@Value
public class RuleSummary
{
	/** "Always use Kept whips for sales like this". */
	String text;
	/** Past sales (or open suggestions) the rule matches; past ones are only changed when the user asks. */
	int pastMatches;
	/** Profit change if the past matches were changed too. */
	long pastProfitDelta;
	/** True for "leave unresolved" rules: they hide suggestions, profit doesn't change. */
	boolean dismiss;
}
