package com.flippingutilities.v2.ui.model;

import lombok.Value;

/** What taking an old name's 1.x history out of an account would do, counted before anything changes. */
@Value
public class OldNameBack
{
	/** Why it can't be taken out, or null. */
	String refused;
	/** Trades that leave the account. */
	int trades;
	/** Trades it keeps. */
	int staying;
	/** What the player chose about trades that leave: lost with them. */
	int choices;
	/** Of those it keeps, the old name's that another computer had added first: they are taken out there. */
	int addedElsewhere;

	public static OldNameBack refused(String why)
	{
		return new OldNameBack(why, 0, 0, 0, 0);
	}
}
