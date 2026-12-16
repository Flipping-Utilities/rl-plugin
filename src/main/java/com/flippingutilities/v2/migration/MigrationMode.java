package com.flippingutilities.v2.migration;

/** The three migration choices (mockup 05-A); wire names are stored in account.json. */
public enum MigrationMode
{
	/** "Recalculate everything": re-match all history with the 2.0 rules. */
	RECALC("recalculate", "Recalculated"),
	/** "Keep past, new from now": profit before the cutover stays exactly as v1 showed it. */
	HYBRID("hybrid", "Old until now, new from now on"),
	/** "Start fresh": nothing counted before the cutover; carry in what you still own. */
	FRESH("fresh", "Fresh start");

	private final String wire;
	private final String label;

	MigrationMode(String wire, String label)
	{
		this.wire = wire;
		this.label = label;
	}

	public String wire()
	{
		return wire;
	}

	public String label()
	{
		return label;
	}

	public static MigrationMode fromWire(String s)
	{
		for (MigrationMode m : values())
		{
			if (m.wire.equals(s))
			{
				return m;
			}
		}
		return null;
	}
}
