package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import lombok.Value;

/**
 * The offer setup's price and quantity options (About › "Offer setup hotkeys…"): a hotkey, a source and a modifier
 * each. Implemented over the profile options ({@code v2.settings.ProfileOptions}); the live loop reads the same list.
 * <p>
 * Threading: called on the sidebar worker, never on the EDT.
 */
public interface OfferSetupSource
{
	/** The options in the user's order, or null while the profile options aren't loaded. */
	Snapshot options();

	/** Replaces every option (the screen sends the whole edited list); undo puts the previous list back. */
	ActionResult save(List<OptionRow> rows);

	/** Whether the screen is offered at all (About hides its entry otherwise). */
	default boolean available()
	{
		return true;
	}

	/** One option as the screen shows it. Immutable. */
	@Value
	class OptionRow
	{
		boolean quantity;
		/** {@code Option} property ("wiki buy", "held"...). */
		String property;
		/** "+0", "-5", "*0.9". */
		String modifier;
		/** Extended key code, 0 = no hotkey. */
		int keyCode;
		int modifiers;
	}

	@Value
	class Snapshot
	{
		List<OptionRow> rows;
	}

	OfferSetupSource NONE = new OfferSetupSource()
	{
		@Override
		public Snapshot options()
		{
			return new Snapshot(Collections.emptyList());
		}

		@Override
		public ActionResult save(List<OptionRow> rows)
		{
			return ActionResult.failed("Not available");
		}

		@Override
		public boolean available()
		{
			return false;
		}
	};
}
