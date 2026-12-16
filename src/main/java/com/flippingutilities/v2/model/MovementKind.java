package com.flippingutilities.v2.model;

/**
 * Kind of a movement (a non-GE inventory change).
 */
public enum MovementKind implements WireEnum
{
	/** Opening stock / carry-in (inflow). */
	OPENING("opening"),
	/** High alchemy (outflow; value = coins received). */
	ALCH("alch"),
	/** Used up (outflow), e.g. runes cast, food eaten. */
	CONSUMED("consumed"),
	/** Made by the player from nothing tracked (inflow), e.g. runes crafted, logs cut. */
	PRODUCED("produced"),
	/** Product or leftover of a recipe transaction (inflow; value = its exact cost share). Usable only while its producer is active. */
	CRAFT("craft"),
	/** Player trade in (+) or out (-). Never carries the counterparty's name. */
	PLAYER_TRADE("player-trade"),
	/** Units moved between two of the user's accounts (- on the sender, + on the receiver). */
	TRANSFER("transfer"),
	/** Received or given for free (value usually null = unknown). */
	GIFT("gift"),
	/** Dropped, lost, died (outflow). */
	DROP("drop"),
	/** Anything else. */
	OTHER("other");

	private final String wire;

	MovementKind(String wire)
	{
		this.wire = wire;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static MovementKind fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
