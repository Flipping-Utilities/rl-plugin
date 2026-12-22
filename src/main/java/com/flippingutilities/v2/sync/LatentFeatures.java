package com.flippingutilities.v2.sync;

/**
 * Features whose code ships in 2.0 but must stay off until their review findings are fixed (review L1-L3,
 * scratch/v2-poc/REVIEW-V2-CODE.md). The hidden settings alone aren't enough: a profile can hold any value for a
 * hidden key, so every entry point checks these constants too. Flip one only in the release that fixes its list.
 */
public final class LatentFeatures
{
	/**
	 * 2.0 account groups (shared books between accounts). Blocked by: joining a group voids frozen v1 legacy results
	 * (L1: LedgerEngine.buildComponent swallows the LedgerException and repair voids the orphan). The groups screen is
	 * still the 1.x one; no 2.0 group record is written.
	 */
	public static final boolean GROUPS_READY = false;

	private LatentFeatures()
	{
	}
}
