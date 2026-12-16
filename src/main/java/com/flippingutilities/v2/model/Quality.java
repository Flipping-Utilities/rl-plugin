package com.flippingutilities.v2.model;

/**
 * How the fills covered by a fill record were observed. A record mixing qualities takes the worst one
 * (legacy > offline > live).
 */
public enum Quality implements WireEnum
{
	/** Every fill was seen while logged in: atMin..atMax are the first and last observed fill times. */
	LIVE("live"),
	/** At least one fill happened while logged out (beforeLogin): atMin = last logout, atMax = the login that showed it. */
	OFFLINE("offline"),
	/** Converted from a v1 record: atMin = tradeStartedAt, atMax = the record's last update. */
	LEGACY("legacy");

	private final String wire;

	Quality(String wire)
	{
		this.wire = wire;
	}

	@Override
	public String wire()
	{
		return wire;
	}

	/** The constant for a wire name, or null when unknown (for example a newer schema's value). */
	public static Quality fromWire(String wire)
	{
		return WireEnum.lookup(values(), wire);
	}
}
