package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/** The osrs.cloud account of this computer: the sign-in, how the sync does, and what may be sent. Never holds a token. */
@Value
@Builder(toBuilder = true)
public class CloudSnapshot
{
	public enum SignIn
	{
		SIGNED_OUT,
		/** Asking the site for a code. */
		STARTING,
		/** The user approves {@link CloudSnapshot#getCode()} on the page that opened. */
		CODE,
		SIGNED_IN,
	}

	/** Why the last sign-in failed, or why nobody is signed in any more. */
	public enum Problem
	{
		CODE_EXPIRED,
		DENIED,
		NO_CONNECTION,
		SITE_ERROR,
		/** The site ended the session. */
		SESSION_EXPIRED,
		/** Signed out in another RuneLite window. */
		SIGNED_OUT_ELSEWHERE,
	}

	public enum Sync
	{
		/** The user turned it off. */
		OFF,
		/** The history is still loading, or the first round runs. */
		STARTING,
		/** This install's first sync starts at {@link CloudSnapshot#getNextAt()}. */
		LATER,
		SYNCED,
		/** Another RuneLite window of this computer does it. */
		OTHER_WINDOW,
		/** No connection: tried again by itself. */
		OFFLINE,
		/** The site answers with an error: tried again by itself. */
		SITE_ERROR,
		/** The site needs a newer plugin. */
		PLUGIN_TOO_OLD;

		/** Worth telling on the header button. */
		public boolean isProblem()
		{
			return this == OFFLINE || this == SITE_ERROR || this == PLUGIN_TOO_OLD;
		}
	}

	/** The older login of the Flopper Discord bot, which gets the live offers for its messages. */
	public enum Bot
	{
		SIGNED_OUT,
		SIGNING_IN,
		/** The token was refused, or couldn't be checked. */
		FAILED,
		/** Its login ran out: a new token is needed. */
		EXPIRED,
		/** Signed in, nobody is logged in to the game. */
		WAITING,
		SENDING,
		/** Signed in, but the last offers couldn't be sent. */
		TROUBLE;

		public boolean signedIn()
		{
			return this == WAITING || this == SENDING || this == TROUBLE;
		}
	}

	@Builder.Default
	SignIn signIn = SignIn.SIGNED_OUT;
	/** Null: none. */
	Problem problem;
	String code;
	/** When the code runs out. */
	long codeExpiresAt;
	/** Null until the site said. */
	String userName;
	@Builder.Default
	Sync sync = Sync.OFF;
	/** The last time everything was in sync, 0: not since the start. */
	long syncedAt;
	/** LATER: when it starts. OFFLINE, SITE_ERROR: the next try. */
	long nextAt;
	/** Accounts the site has under another osrs.cloud user: they aren't synced. */
	@Builder.Default
	List<String> othersAccounts = Collections.emptyList();
	boolean syncTrades;
	/** The player switched it off: signing in leaves it off. */
	boolean tradesTurnedOff;
	boolean shareOffers;
	boolean cloudPrices;
	/** The anonymous health report is sent by this build. */
	boolean healthReport;
	@Builder.Default
	Bot bot = Bot.SIGNED_OUT;

	public boolean signedIn()
	{
		return signIn == SignIn.SIGNED_IN;
	}
}
