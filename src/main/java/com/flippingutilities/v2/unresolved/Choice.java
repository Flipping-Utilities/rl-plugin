package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Rule;
import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/**
 * One answer to a suggestion: what applying it writes (engine decisions or a movement, with the placeholder id
 * {@link Guesses#PLACEHOLDER} until it is applied), its estimated effect, and the standing rule "Always do this…" would
 * build from it.
 */
@Value
@Builder(toBuilder = true)
public class Choice
{
	public enum Input
	{
		NONE,
		/** "Enter what it cost…": a gp amount. */
		COST,
		/** "From another account…": an account name. */
		ACCOUNT
	}

	public static final String LEAVE = "leave";
	public static final String COST = "cost";
	public static final String ACCOUNT = "account";

	String id;
	String label;
	/** "profit +73M · {Kept}: 1 -> 0"; null when it needs input first. */
	String effect;
	/** Estimated profit change (the engine preview gives the exact one). Null when unknown. */
	Long profitDelta;
	/** Account whose journal the records go to (a transfer is written by the sending account). */
	String account;
	/** Records an apply writes, in order; empty for "leave unresolved" and for choices that need input. */
	@Builder.Default
	List<LedgerRecord> records = Collections.emptyList();
	/** Items the records concern (engine preview/apply hint). */
	int[] items;
	@Builder.Default
	Input input = Input.NONE;
	/** Standing rule for "Always do this…", or null when the choice can't become one. */
	Rule rule;
	/** What the rule says, in words: "Always use Kept whips for sales like this". */
	String ruleText;
	/**
	 * True when {@link #records} were dropped to save memory (pre-2.0 backlog suggestions: thousands on a large
	 * history); {@link UnresolvedService} rescans the item to get them back before an answer is applied.
	 */
	boolean deferred;

	/** This choice without its records, for a suggestion kept in the view only to be listed. */
	Choice deferRecords()
	{
		return deferred || records.isEmpty() ? this : toBuilder().records(Collections.emptyList()).deferred(true).build();
	}

	public boolean isLeave()
	{
		return LEAVE.equals(id);
	}
}
