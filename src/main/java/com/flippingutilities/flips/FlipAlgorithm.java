package com.flippingutilities.flips;

/**
 * The versioned flip algorithms of the osrs.cloud player sync contract. The plugin and the site compute flips
 * from the same trades with the same algorithm, so the choice is synced as a user preference.
 */
public enum FlipAlgorithm
{
	LEGACY("legacy", "Keep current calculations"),
	FIFO_V2("fifo_v2", "Recalculate all history"),
	HYBRID("hybrid", "Old until now, new from now on");

	private final String wireName;
	private final String label;

	FlipAlgorithm(String wireName, String label)
	{
		this.wireName = wireName;
		this.label = label;
	}

	public String wireName()
	{
		return wireName;
	}

	public static FlipAlgorithm fromWire(String name)
	{
		for (FlipAlgorithm a : values())
		{
			if (a.wireName.equals(name))
			{
				return a;
			}
		}
		return null;
	}

	@Override
	public String toString()
	{
		return label;
	}
}
