package com.flippingutilities.v2.ui.model;

import lombok.Value;

/** What the first 2.0 launch shows: the What's new card, then the one-line migration banner (W3). */
@Value
public class FirstRunState
{
	public static final FirstRunState NONE = new FirstRunState(false, null);

	boolean showWhatsNew;
	/** Null when there is nothing to confirm (fresh install, already confirmed). */
	Banner banner;
	/** The scoped account still needs the user before its upgrade (large history, or it failed); null otherwise. */
	Setup setup;
	/** What the user should know about storage (another client writes, saving fails, deletions wait); never null. */
	java.util.List<Notice> notices;

	public FirstRunState(boolean showWhatsNew, Banner banner)
	{
		this(showWhatsNew, banner, null);
	}

	public FirstRunState(boolean showWhatsNew, Banner banner, Setup setup)
	{
		this(showWhatsNew, banner, setup, java.util.Collections.emptyList());
	}

	public FirstRunState(boolean showWhatsNew, Banner banner, Setup setup, java.util.List<Notice> notices)
	{
		this.showWhatsNew = showWhatsNew;
		this.banner = banner;
		this.setup = setup;
		this.notices = notices == null ? java.util.Collections.emptyList()
			: java.util.Collections.unmodifiableList(new java.util.ArrayList<>(notices));
	}

	public FirstRunState withNotices(java.util.List<Notice> n)
	{
		return new FirstRunState(showWhatsNew, banner, setup, n);
	}

	/** A storage notice (review B1, M2/M3, M5), shown until it clears. */
	@Value
	public static class Notice
	{
		public enum Kind
		{
			/** Another RuneLite client plays this account; this one's trades wait (on disk too) until it lets go. */
			OTHER_CLIENT,
			/** Saving failed: kept in memory and retried ({@code count} failures in a row). */
			SAVE_FAILING,
			/** {@code count} trades were removed from the 1.x file outside 2.0: "Keep them", or "Review..." trade by trade. */
			DELETIONS_PENDING,
			/** A newer plugin version (another client on the profile) wrote the account: shown only; its trades wait for it. */
			NEWER_VERSION,
			/**
			 * Once: a 1.x client saved the account's 1.x file and 2.0 imported it ({@code detail}: the file). Offers to
			 * write 2.0's trades into the file (the user may be going back to 1.x), or dismiss.
			 */
			ONE_X_SAVED,
			/** A 1.x client that was open when the 1.x file was restored saved its shorter copy over it. "Restore it again". */
			ONE_X_FILE_SHRANK
		}

		Kind kind;
		String accountId;
		String displayName;
		long count;
		/** SAVE_FAILING: the error; DELETIONS_PENDING and the 1.x ones: the file name. */
		String detail;
	}

	@Value
	public static class Banner
	{
		/** The all-time profit the v1 header showed, and the recalculated one. */
		long v1AllTime;
		long v2AllTime;
		/** Large history: "Review…" opens the wizard (W3) instead of the item list. */
		boolean large;
	}

	/** Mockup 05-A ("New ledger ready… Set up · Later") or 05-D's "Couldn't finish" in the sidebar. */
	@Value
	public static class Setup
	{
		String displayName;
		int orders;
		/** Year of the oldest trade, or 0 when unknown. */
		int sinceYear;
		boolean failed;
		String error;
		/** Text for "Copy details" (failure only). */
		String details;
	}
}
