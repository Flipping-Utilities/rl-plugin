package com.flippingutilities.v2.ui;

import com.flippingutilities.utilities.ClockTime;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.model.CloudSnapshot;
import java.time.Instant;
import java.time.ZoneId;

/** The state of the osrs.cloud account in words: one for the header's button, one line for the Settings and the osrs.cloud page. */
final class CloudWords
{
	private CloudWords()
	{
	}

	/** Something the player may want to do about it. */
	static boolean attention(CloudSnapshot c)
	{
		return c.signedIn() ? c.getSync().isProblem() : c.getSignIn() == CloudSnapshot.SignIn.SIGNED_OUT && c.getProblem() != null;
	}

	static Glyph glyph(CloudSnapshot c)
	{
		return attention(c) ? Glyph.ALERT : c.signedIn() && c.getSync() != CloudSnapshot.Sync.OFF && c.getSync() != CloudSnapshot.Sync.LATER ? Glyph.CLOUD_ON : Glyph.CLOUD;
	}

	/** On the header's button. */
	static String word(CloudSnapshot c)
	{
		if (!c.signedIn())
		{
			return c.getSignIn() == CloudSnapshot.SignIn.SIGNED_OUT ? "Sign in" : "Signing in";
		}
		switch (c.getSync())
		{
			case OFF:
				return "Sync off";
			case STARTING:
				return "Syncing";
			case LATER:
				return "Signed in";
			case OFFLINE:
				return "Offline";
			case SITE_ERROR:
				return "Not synced";
			case PLUGIN_TOO_OLD:
				return "Update";
			default:
				return "Synced";
		}
	}

	/** One line: how it does. */
	static String state(CloudSnapshot c, long now)
	{
		if (!c.signedIn())
		{
			return c.getSignIn() != CloudSnapshot.SignIn.SIGNED_OUT ? "Signing in" : c.getProblem() == null ? "Not signed in"
				: problem(c.getProblem());
		}
		switch (c.getSync())
		{
			case OFF:
				return "Sync is off";
			case STARTING:
				return "Syncing your trades";
			case LATER:
				return "First sync in " + UiFormat.duration(Math.max(60_000, c.getNextAt() - now + 59_999));
			case OTHER_WINDOW:
				return "Synced by another window";
			case OFFLINE:
				return "No connection";
			case SITE_ERROR:
				return "osrs.cloud has a problem";
			case PLUGIN_TOO_OLD:
				return "The plugin is too old";
			default:
				return c.getSyncedAt() <= 0 ? "Synced" : "Synced " + UiFormat.ago(now - c.getSyncedAt());
		}
	}

	/** What a player needs to know next to {@link #state}, or null. */
	static String detail(CloudSnapshot c)
	{
		if (!c.signedIn())
		{
			if (c.isTradesTurnedOff())
			{
				return "You switched off syncing your trades: it stays off.";
			}
			return c.getProblem() == null ? null : c.getProblem() == CloudSnapshot.Problem.SESSION_EXPIRED
				|| c.getProblem() == CloudSnapshot.Problem.SIGNED_OUT_ELSEWHERE ? "Your trades stay on this computer until you sign in again."
				: "You aren't signed in. Try again.";
		}
		switch (c.getSync())
		{
			case OFF:
				return c.isShareOffers() ? "Your trades stay on this computer. Your live offers are still sent." : "Your trades stay on this computer.";
			case OFFLINE:
			case SITE_ERROR:
				return "Your trades are safe here and sync once it is back.";
			case PLUGIN_TOO_OLD:
				return "Restart RuneLite to update it. Your trades are safe here.";
			default:
				return null;
		}
	}

	static String problem(CloudSnapshot.Problem p)
	{
		switch (p)
		{
			case CODE_EXPIRED:
				return "The code ran out";
			case DENIED:
				return "The sign-in was refused on the site";
			case NO_CONNECTION:
				return "No connection to osrs.cloud";
			case SESSION_EXPIRED:
				return "Your sign-in ran out";
			case SIGNED_OUT_ELSEWHERE:
				return "Signed out in another RuneLite window";
			default:
				return "osrs.cloud has a problem";
		}
	}

	static String clock(long atMs, ZoneId zone)
	{
		return ClockTime.of(Instant.ofEpochMilli(atMs).atZone(zone));
	}
}
