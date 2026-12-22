package com.flippingutilities.ui.widgets;

import net.runelite.api.Client;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;

/**
 * GE ids RuneLite has no constant for (the gameval classes and {@code ScriptID} don't cover these scripts or the
 * slots' dynamic children), and the slot widget lookup the slot decorators share.
 */
public final class GeWidgets
{
	/**
	 * [clientscript,ge_offers_switchpanel]: runs after every GE slot redraw (offer updates, buttons pressed in the
	 * interface), which resets the slot widgets.
	 */
	public static final int SCRIPT_GE_OFFERS_SWITCHPANEL = 804;
	/** Runs on most redraws {@link #SCRIPT_GE_OFFERS_SWITCHPANEL} does, and also when Collect is pressed. */
	public static final int SCRIPT_GE_OFFERS_REDRAW = 782;
	/** Runs when the GE history interface closes. */
	public static final int SCRIPT_GE_HISTORY_CLOSED = 29;
	/** Runs when a chatbox input prompt opens (the price prompt before the 2026-09-30 update). */
	public static final int SCRIPT_CHATBOX_PROMPT_OPENED = 108;

	/** Child of a GE slot widget with the slot's state text ("Buy", "Sell", "Empty"). */
	public static final int SLOT_STATE_TEXT_CHILD = 16;

	private GeWidgets()
	{
	}

	/** The widget of GE slot {@code slot} (0-7) on the offers overview, or null when it isn't loaded. */
	public static Widget slot(Client client, int slot)
	{
		return client.getWidget(InterfaceID.GeOffers.INDEX_0 + slot);
	}
}
