package com.flippingutilities.v2.sync;

/**
 * Features whose code ships in 2.0 but must stay off until their review findings are fixed (review L1-L3,
 * scratch/v2-poc/REVIEW-V2-CODE.md). The hidden settings alone aren't enough: a profile can hold any value for a
 * hidden key, so every entry point checks these constants too. Flip one only in the release that fixes its list.
 */
public final class LatentFeatures
{
	/**
	 * Ledger sync v2 (/api/sync/v2). Blocked by:
	 * <ul>
	 * <li>no pull-before-match: both PCs match live fills and push automatic results (LedgerSync's writer flag is
	 * status only);</li>
	 * <li>the pull cursor advances past records it skipped (accounts not open, or read-only, on this PC);</li>
	 * <li>rejected pushes are acknowledged, so they are never sent again;</li>
	 * <li>the final push and lease release are lost at stop (RejectedExecutionException);</li>
	 * <li>appendRemote drops legacy (v1) results from another device (L2);</li>
	 * <li>positions aren't arrival-ordered, so the push and hash cursors skip lines appended to an older month (M4).</li>
	 * </ul>
	 */
	public static final boolean SYNC_V2_READY = false;

	/**
	 * 2.0 account groups (shared books between accounts). Blocked by: joining a group voids frozen v1 legacy results
	 * (L1: LedgerEngine.buildComponent swallows the LedgerException and repair voids the orphan). The groups screen is
	 * still the 1.x one; no 2.0 group record is written.
	 */
	public static final boolean GROUPS_READY = false;

	private LatentFeatures()
	{
	}

	/** Sync v2 runs only when it is ready and the (hidden) setting asks for it. */
	public static boolean syncV2(boolean setting)
	{
		return SYNC_V2_READY && setting;
	}
}
