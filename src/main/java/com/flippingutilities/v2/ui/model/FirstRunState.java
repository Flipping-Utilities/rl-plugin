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

	public FirstRunState(boolean showWhatsNew, Banner banner)
	{
		this(showWhatsNew, banner, null);
	}

	public FirstRunState(boolean showWhatsNew, Banner banner, Setup setup)
	{
		this.showWhatsNew = showWhatsNew;
		this.banner = banner;
		this.setup = setup;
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
