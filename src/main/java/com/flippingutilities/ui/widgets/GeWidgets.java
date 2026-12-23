package com.flippingutilities.ui.widgets;

import com.flippingutilities.utilities.Constants;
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
	/** Runs when a chatbox input prompt opens (the price prompt before the 2026-09-30 update). */
	public static final int SCRIPT_CHATBOX_PROMPT_OPENED = 108;


	private GeWidgets()
	{
	}

	/** The widget of GE slot {@code slot} (0-7) on the offers overview, or null when it isn't loaded. */
	public static Widget slot(Client client, int slot)
	{
		return client.getWidget(InterfaceID.GeOffers.INDEX_0 + slot);
	}

    /** The chatbox asks for a number (a quantity, or a price: those can be long). */
    public static boolean isNumericInputMode(int inputMode) {
        return inputMode == Constants.MESLAYER_MODE_INT_INPUT || inputMode == Constants.MESLAYER_MODE_LONG_INPUT;
    }
}
