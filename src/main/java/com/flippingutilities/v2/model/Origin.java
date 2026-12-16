package com.flippingutilities.v2.model;

/**
 * Who or what created a record.
 */
public enum Origin implements WireEnum
{
	/** The player, from the UI. */
	USER("user"),
	/** Accepted from an Unresolved suggestion. */
	SUGGESTION("suggestion"),
	/** Live capture in the client (alch, player trade), or a detector run on live data. */
	LIVE("live"),
	/** Imported (v1 converter, CSV, GE history tab). */
	IMPORT("import"),
	/** Created by the 2.0 migration. */
	MIGRATION("migration"),
	/** Applied by a bulk action (Accept N sure guesses). */
	BULK("bulk"),
	/** Made on prices.osrs.cloud and synced down. */
	SITE("site"),
	/** Written by the ledger engine itself (recipe craft lots, transfer inflows). */
	ENGINE("engine");

	private final String wire;

	Origin(String wire)
	{
		this.wire = wire;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static Origin fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
