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

	@Value
	public static class Banner
	{
		/** The all-time profit the v1 header showed, and the recalculated one. */
		long v1AllTime;
		long v2AllTime;
		/** Large history: "Review…" opens the wizard (W3) instead of the item list. */
		boolean large;
	}
}
