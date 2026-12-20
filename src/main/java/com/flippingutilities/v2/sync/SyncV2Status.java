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

	State state;
	String detail;
	long cursor;
	int pushed;
	int pulled;
	/** Records the site rejected in this tick (validator codes in the log). */
	int rejected;
	long nextAttemptAt;
	/** Lines the site refused for good: they never reach it (validator codes in the log). */
	int refusedForGood;
	/** Pulled voids of transactions this PC doesn't have (ignored here). */
	long orphanVoids;
	/**
	 * Accounts refused a lease or a push this session because this PC never played them (their history only came from
	 * the site or other devices): their writer, or the site, writes their results.
	 */
	int notPlayedHere;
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
