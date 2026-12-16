package com.flippingutilities.v2.migration;

/**
 * Small histories skip the wizard (owner, kickoff): fewer than {@link #ORDERS} orders, or a v1/v2 all-time gap under
 * {@link #GAP}, are recalculated silently and get the one-line banner; the rest get the wizard.
 */
public final class MigrationPolicy
{
	public static final int ORDERS = 2_000;
	public static final double GAP = 0.10;

	private MigrationPolicy()
	{
	}

	public static boolean small(int orders)
	{
		return orders < ORDERS;
	}

	public static boolean smallGap(long v1, long v2)
	{
		if (v1 == 0)
		{
			return v2 == 0;
		}
		return Math.abs((double) v2 - v1) / Math.abs((double) v1) < GAP;
	}
}
