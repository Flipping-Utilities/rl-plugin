package com.flippingutilities.v2.migration;

/**
 * Every history upgrades without asking (owner, WP1): fewer than {@link #ORDERS} orders, or a v1/v2 all-time gap under
 * {@link #GAP}, are recalculated; a larger history with a larger gap keeps its 1.x results (hybrid). The banner then
 * offers an optional review (the wizard), which rebuilds the account in the chosen mode.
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

	/** The mode an upgrade uses without asking; {@code preview} is the dry run's numbers (null for a small history). */
	public static MigrationMode defaultMode(int orders, MigrationPreview preview)
	{
		if (small(orders) || preview == null)
		{
			return MigrationMode.RECALC;
		}
		return smallGap(preview.getV1AllTime(), preview.getV2AllTime()) ? MigrationMode.RECALC : MigrationMode.HYBRID;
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
