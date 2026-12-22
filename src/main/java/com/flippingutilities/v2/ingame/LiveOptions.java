package com.flippingutilities.v2.ingame;

import com.flippingutilities.model.Option;
import java.util.List;

/**
 * The offer-setup options (price and quantity chips, their hotkeys) the live loop uses. Kept apart from the plugin's
 * data so the profile's options ({@code ProfileOptions}) can supply them; the plugin's default reads the 1.x
 * account-wide file ({@code controller.AccountWideLiveOptions}).
 */
public interface LiveOptions
{
	LiveOptions NONE = new LiveOptions()
	{
		@Override
		public List<Option> options()
		{
			return java.util.Collections.emptyList();
		}

		@Override
		public String takeInstaMigrationNotice()
		{
			return null;
		}
	};

	/** The options in display order. Read on the client thread and the AWT thread (hotkeys): quick, no IO. */
	List<Option> options();

	/** The one-time notice about options migrated from 1.x insta options, or null; clears it. Client thread. */
	String takeInstaMigrationNotice();
}
