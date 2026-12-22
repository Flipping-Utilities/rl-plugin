package com.flippingutilities.v2.live;

import lombok.Value;

/** Session numbers of the logged-in account. The session starts at login or at "Reset session". */
@Value
public class SessionTotals
{
	public static final SessionTotals EMPTY = new SessionTotals(0, 0, 0, 0, 0);

	long startMs;
	/** Realized profit after tax of sales closed in the session. */
	long profit;
	int flips;
	/** Sales in the session with an unknown profit. From the ledger: not those without any buy (they have no transaction). */
	int missingBuys;
	/** Time logged in during the session. */
	long loggedInMs;

	/** Profit per hour logged in, or null before a minute of play. */
	public Long gpPerHour()
	{
		if (loggedInMs < 60_000)
		{
			return null;
		}
		return Math.round(profit * 3_600_000d / loggedInMs);
	}
}
