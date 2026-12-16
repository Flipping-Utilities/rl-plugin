package com.flippingutilities.v2.ui.model;

import lombok.Value;

/** The Trade tab's top strip: session profit, gp/h over time logged in, and today. */
@Value
public class SessionStrip
{
	public static final SessionStrip EMPTY = new SessionStrip(0, null, 0, 0);

	long sessionProfit;
	/** Profit per hour logged in; null before a minute of play. */
	Long gpPerHour;
	long today;
	long sessionStartMs;
}
