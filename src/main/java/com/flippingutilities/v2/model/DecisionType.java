package com.flippingutilities.v2.model;

/**
 * Type of a decision record.
 */
public enum DecisionType implements WireEnum
{
	/** Answer to an Unresolved suggestion (carries the suggestion key). */
	ANSWER("answer"),
	/** A direct edit from the UI (swap, move, recipe, mark as gone...). */
	EDIT("edit"),
	/** A standing rule: predicate + action, applied to future data, and to the past when asked. */
	RULE("rule"),
	/** Hides a suggestion by key. Changes no numbers. */
	DISMISS("dismiss");

	private final String wire;

	DecisionType(String wire)
	{
		this.wire = wire;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static DecisionType fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
