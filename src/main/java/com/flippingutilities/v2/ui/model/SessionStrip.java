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
	/** Sales closed this session with a known profit. */
	int flips;
	/** Sales of the session left out of the profit because (part of) their buy is missing; negative: some, not counted here. */
	int missingBuys;
	/** Time logged in this session. */
	long loggedInMs;

	public SessionStrip(long sessionProfit, Long gpPerHour, long today, long sessionStartMs)
	{
		this(sessionProfit, gpPerHour, today, sessionStartMs, 0, 0, 0);
	}

	public SessionStrip(long sessionProfit, Long gpPerHour, long today, long sessionStartMs, int flips, int missingBuys, long loggedInMs)
	{
		this.sessionProfit = sessionProfit;
		this.gpPerHour = gpPerHour;
		this.today = today;
		this.sessionStartMs = sessionStartMs;
		this.flips = flips;
		this.missingBuys = missingBuys;
		this.loggedInMs = loggedInMs;
	}
}
