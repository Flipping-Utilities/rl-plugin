package com.flippingutilities.v2.ui.model;

/**
 * First 2.0 launch: the What's new card and the one-line migration banner. Seam for W3 (migration state per account,
 * the v1 header number vs the recalculated one, confirm, the 1.x file escape hatch).
 * <p>
 * Threading: called on the sidebar worker thread.
 */
public interface MigrationSource
{
	FirstRunState firstRun(AccountScope scope);

	/** "Looks right": the user saw the scoped account(s)' new numbers (the banner goes away). */
	ActionResult confirm(AccountScope scope);

	/** "Retry" of a failed upgrade of the scoped account. */
	default ActionResult retry(AccountScope scope)
	{
		return ActionResult.failed("Nothing to retry");
	}

	/**
	 * Trades removed from an account's 1.x file outside 2.0 ({@link FirstRunState.Notice.Kind#DELETIONS_PENDING}):
	 * {@code apply} deletes them from 2.0 too (a backup is taken first), otherwise they are kept (in 2.0).
	 */
	default ActionResult resolveDeletions(String accountId, boolean apply)
	{
		return ActionResult.failed("Nothing to decide");
	}

	/** The held deletions of an account, trade by trade, for the review list (review m3); null when none. */
	default DeletionReview reviewDeletions(String accountId)
	{
		return null;
	}

	/** The user's choice from the review list: {@code delete} goes, every other held trade is kept. */
	default ActionResult resolveDeletions(String accountId, java.util.Set<String> delete)
	{
		return ActionResult.failed("Nothing to decide");
	}

	/**
	 * The escape hatch ({@link FirstRunState.Notice.Kind#ONE_X_SAVED}, Data screen): 2.0's trades are written into the
	 * account's 1.x file once.
	 */
	default ActionResult writeV1Copy(String accountId)
	{
		return ActionResult.failed("Not available");
	}

	/** "Restore it again" ({@link FirstRunState.Notice.Kind#ONE_X_FILE_SHRANK}). */
	default ActionResult restoreV1File(String accountId)
	{
		return ActionResult.failed("Not available");
	}

	/** The one-time "a 1.x client saved this account" notice, dismissed. */
	default ActionResult dismissV1Notice(String accountId)
	{
		return ActionResult.failed("Not available");
	}

	MigrationSource NONE = new MigrationSource()
	{
		@Override
		public FirstRunState firstRun(AccountScope scope)
		{
			return FirstRunState.NONE;
		}

		@Override
		public ActionResult confirm(AccountScope scope)
		{
			return ActionResult.failed("Nothing to confirm");
		}
	};
}
