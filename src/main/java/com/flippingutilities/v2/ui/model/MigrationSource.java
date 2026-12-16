package com.flippingutilities.v2.ui.model;

/**
 * First 2.0 launch: the What's new card and the one-line migration banner. Seam for W3 (migration state per account,
 * the v1 header number vs the recalculated one, confirm ends dual-write).
 * <p>
 * Threading: called on the sidebar worker thread.
 */
public interface MigrationSource
{
	FirstRunState firstRun(AccountScope scope);

	/** "Looks right": confirms the migration of the scoped account(s); 2.0 stops writing the v1 file. */
	ActionResult confirm(AccountScope scope);

	/** "Retry" of a failed upgrade of the scoped account. */
	default ActionResult retry(AccountScope scope)
	{
		return ActionResult.failed("Nothing to retry");
	}

	/**
	 * Trades removed from an account's 1.x file outside 2.0 ({@link FirstRunState.Notice.Kind#DELETIONS_PENDING}):
	 * {@code apply} deletes them from 2.0 too (a backup is taken first), otherwise they are kept and written back.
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
