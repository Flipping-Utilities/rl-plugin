package com.flippingutilities.v2.sync;

/**
 * Features whose code ships in 2.0 but must stay off until their review findings are fixed (review L1-L3,
 * scratch/v2-poc/REVIEW-V2-CODE.md). The hidden settings alone aren't enough: a profile can hold any value for a
 * hidden key, so every entry point checks these constants too. Flip one only in the release that fixes its list.
 */
public final class LatentFeatures
{
	/**
	 * Ledger sync v2 (/api/sync/v2). Its six blockers are fixed (docs/v2/sync.md): follower accounts and
	 * pull-before-match in the engine, held records pulled again, rejected lines retried, the last push and lease
	 * release at stop, legacy results kept (L2), per-month push cursors (M4); MultiPcSyncTest passes against the real
	 * site handler. Still behind the hidden {@code syncV2} setting, off by default.
	 */
	public static final boolean SYNC_V2_READY = true;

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
