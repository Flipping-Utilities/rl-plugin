package com.flippingutilities.v2.sync;

import lombok.Builder;
import lombok.Value;

/** What the last {@link SyncV2Engine#tick} did, for the sidebar and logs. */
@Value
@Builder(toBuilder = true)
public class SyncV2Status
{
	public enum State
	{
		/** Sync disabled or signed out. */
		IDLE,
		/** Synced; this client writes automatic results for the logged-in account. */
		WRITER,
		/** Synced; another PC holds the account's lease, so its results are pulled, not computed here. */
		FOLLOWER,
		/** Synced, no account logged in. */
		SYNCED,
		/** The last attempt failed (network, server); retrying with backoff. Local work is queued. */
		OFFLINE,
		/** The site speaks another protocol: update the plugin. */
		INCOMPATIBLE,
		/** The site refused the token. */
		UNAUTHORIZED,
	}

	/** Why it isn't syncing, for the user ({@link #getDetail()} is for logs). */
	public enum Reason
	{
		/** Another RuneLite client of this computer syncs for every client here. */
		OTHER_CLIENT,
		/** The first sync of this install is spread over some minutes, at {@link #getNextAttemptAt()}. */
		FIRST_SYNC_LATER,
		NO_CONNECTION,
		/** The site answered with an error. */
		SITE_ERROR,
		/** The site needs a newer plugin. */
		PLUGIN_TOO_OLD,
		SIGNED_OUT,
	}

	State state;
	/** Null while it syncs, or is off. */
	Reason reason;
	String detail;
	/** When the last round got through, 0 if none did in this session. */
	long syncedAt;
	long cursor;
	int pushed;
	int pulled;
	/** Records the site rejected in this tick (validator codes in the log). */
	int rejected;
	long nextAttemptAt;
	/** Lines the site refused for good: they never reach it (validator codes in the log). */
	int refusedForGood;
	/** Results that stay here because they use items bought on an account the player keeps on this computer. */
	int linkedWaiting;
	/** Pulled voids of transactions this PC doesn't have (ignored here). */
	long orphanVoids;
	/**
	 * Accounts refused a lease or a push this session because this PC never played them (their history only came from
	 * the site or other devices): their writer, or the site, writes their results.
	 */
	int notPlayedHere;
	/** Accounts (hashes) that aren't synced yet: something of them is due and goes with one of the next rounds. */
	@Builder.Default
	java.util.Set<String> sending = java.util.Collections.emptySet();
	/** Accounts (hashes) with trades that another one of this computer has too, which neither sends, as nothing tells whose they are. */
	@Builder.Default
	java.util.Map<String, String> shares = java.util.Collections.emptyMap();
	/** Per account (hash): how it syncs here, see {@link AccountState}. */
	@Builder.Default
	java.util.Map<String, AccountState> accounts = java.util.Collections.emptyMap();

	/** How one account syncs on this PC. */
	public enum AccountState
	{
		/** This PC writes its results (lease held and pulled, or local mode and played here). */
		WRITER,
		/** Another PC writes its results; this one sends facts and choices and takes the results. */
		FOLLOWER,
		/** The site has it under another osrs.cloud user: nothing of it is synced here. */
		OTHER_USER,
		/** The player keeps it on this computer: nothing of it is sent or taken. */
		LEFT_OUT,
		/** The player removed it on the site: nothing of it is synced here until it is allowed there again. */
		REMOVED,
		/** The site had it and doesn't know it any more: nothing of it is synced here until it is sent again ({@link SyncV2Engine#sendAgain}). */
		VANISHED,
		/** Its history is being pulled (again) before this PC may write it. */
		CATCHING_UP,
		/** Not on the site yet: its account record goes first. */
		REGISTERING,
		/** Its 1.x history, upgraded here, waits for a complete pull to be merged with the site's: nothing goes up yet. */
		MERGING,
		/** The site kept refusing results this PC derives, even after pulling the account again: they stay local. */
		REPAIRS_STOPPED,
	}
}
