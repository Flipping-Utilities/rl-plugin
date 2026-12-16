package com.flippingutilities.v2.model;

/**
 * What a decision does. Its arguments are the decision's optional fields (docs/v2/records.md, decision ops).
 */
public enum DecisionOp implements WireEnum
{
	/** Turn the flip owning output units [from,to) of ref into a reverse flip funded by refs (later buys), or awaiting_rebuy; the displaced buy goes to Kept (personal). */
	SWAP_REVERSE("swap_reverse"),
	/** Turn the reverse flip owning output units [from,to) of ref back into a regular flip. */
	SWAP_REGULAR("swap_regular"),
	/** Book the inflows of trade (or the lots its sells consume) in pool. */
	POOL_TRADE("pool_trade"),
	/** Move open units [from,to) of ref to pool. */
	MOVE("move"),
	/** Recipe tree for the sold units [from,to) of ref. Replaces any recipe already on them. */
	RECIPE("recipe"),
	/** Mark open units [from,to) of ref as gone (writeoff mode required). */
	WRITEOFF("writeoff"),
	/** Move open units [from,to) of ref to account toAccount at cost. */
	TRANSFER("transfer"),
	/** Book outflow units [from,to) of ref as produced (produced mode required). */
	PRODUCED("produced"),
	/** Exclude a trade from the ledger (voids and re-matches what used it). */
	DELETE_TRADE("delete_trade"),
	/** Undo delete_trade (treated as a late fact). */
	INCLUDE_TRADE("include_trade"),
	/** Recalculate the item (or the whole account when item is absent) from time at. User transactions stay. */
	REMATCH("rematch"),
	/** Rule action: apply the policy template carried in the rule to the data its predicate matches. */
	POLICY("policy"),
	/** Nothing to apply (dismiss). */
	NONE("none");

	private final String wire;

	DecisionOp(String wire)
	{
		this.wire = wire;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static DecisionOp fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
