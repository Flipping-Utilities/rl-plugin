package com.flippingutilities.v2.ui.model;

import com.flippingutilities.v2.sync.SyncV2Status;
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

	/** Accounts (ids) with the same 1.x trades as another one, that aren't synced as their own. */
	@Builder.Default
	java.util.Map<String, Shared> sharedWith = java.util.Collections.emptyMap();

	/** The account, or 1.x file, with the same trades. */
	@Value
	public static class Shared
	{
		String name;
		SyncV2Status.Shared.Why why;
	}

	/** An account of this computer. */
	@Value
	public static class Account
	{
		String id;
		String name;
		/** Synced once the player signs in; else it stays on this computer. */
		boolean synced;
		/** Why osrs.cloud doesn't have it any more, so nothing of it is synced until it is sent again; null: it does, or it never had it. */
		Gone gone;
		/** It went off by itself: the account of this computer that has the same history. Else null. */
		String sameAs;

		public Account(String id, String name, boolean synced, Gone gone, String sameAs)
		{
			this.id = id;
			this.name = name;
			this.synced = synced;
			this.gone = gone;
			this.sameAs = sameAs;
		}

		public Account(String id, String name, boolean synced, Gone gone)
		{
			this(id, name, synced, gone, null);
		}
	}

	public enum Gone
	{
		/** The player removed it there, and has to allow it there first. */
		REMOVED,
		/** It was there and isn't any more, for whatever reason. */
		VANISHED,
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
	/** What is sent, by name, also before the player signs in. */
	@Builder.Default
	List<Account> accounts = Collections.emptyList();
	/** Names of old files whose account isn't known: they aren't sent. */
	@Builder.Default
	List<String> unknownFiles = Collections.emptyList();
	/** Results that aren't sent because they use items bought on an account that stays here. */
	int linkedWaiting;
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

	public boolean signedIn()
	{
		return signIn == SignIn.SIGNED_IN;
	}
}
