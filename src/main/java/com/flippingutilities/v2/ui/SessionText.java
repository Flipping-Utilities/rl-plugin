package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.live.SessionTotals;
import com.flippingutilities.v2.ui.components.Theme;
import java.awt.Color;
import lombok.Value;

/** The session in words, for the sidebar and for the session box in the game alike: so many flips in so long is that much an hour. */
@Value
public class SessionText
{
	/** Something traded, or time passed: there is a session to speak of. */
	boolean started;
	/** "+1.62M", or the dash before a session. */
	String profit;
	Color color;
	/** "+540K/h", or empty. */
	String rate;
	/** "5 flips in 2h59", "no sales in 12m", "starts with your first offer", "logged out". */
	String from;

	/** The logged-in account's. */
	public static SessionText of(SessionTotals t)
	{
		return of(true, t.getProfit(), t.getFlips(), t.getMissingBuys(), t.gpPerHour(), t.getLoggedInMs());
	}

	/** @param flips 0 from a source that doesn't count them */
	static SessionText of(boolean live, long profit, int flips, int missingBuys, Long gpPerHour, long loggedInMs)
	{
		boolean started = live && (profit != 0 || flips > 0 || missingBuys != 0 || loggedInMs > 0);
		boolean traded = profit != 0 || flips > 0;
		return new SessionText(started, started ? UiFormat.signedGp(profit) : UiFormat.UNKNOWN, Theme.profit(profit),
			started && traded && gpPerHour != null ? UiFormat.signedGp(gpPerHour) + "/h" : "", from(live, started, traded, flips, loggedInMs));
	}

	private static String from(boolean live, boolean started, boolean traded, int flips, long loggedInMs)
	{
		if (!live)
		{
			return "logged out";
		}
		if (!started)
		{
			return "starts with your first offer";
		}
		String time = loggedInMs < 60_000 ? "" : " in " + UiFormat.duration(loggedInMs);
		if (!traded)
		{
			return "no sales" + time;
		}
		return flips == 0 ? "since you logged in" : UiFormat.plural(flips, "flip", "flips") + time;
	}
}
