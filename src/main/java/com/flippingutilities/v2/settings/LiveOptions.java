package com.flippingutilities.v2.settings;

import com.flippingutilities.model.Option;
import java.util.Collections;
import java.util.List;

/**
 * What the live loop reads of the profile options (the offer setup's price and quantity options). Implemented by
 * {@link ProfileOptions}; the live loop never sees the rest of {@code accountwide.json}.
 * <p>
 * Threading: any thread. {@link #options()} is O(1) (a published immutable list).
 */
public interface LiveOptions
{
	/** The offer setup options in the user's order, immutable. Never null. */
	List<Option> options();

	/** The one-time notice about 1.x insta options that were migrated, or null; reading it clears it. */
	String takeInstaMigrationNotice();

	/** No options (2.0 not loaded yet). */
	LiveOptions NONE = new LiveOptions()
	{
		@Override
		public List<Option> options()
		{
			return Collections.emptyList();
		}

		@Override
		public String takeInstaMigrationNotice()
		{
			return null;
		}
	};
}
