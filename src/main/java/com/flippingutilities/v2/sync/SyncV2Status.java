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
}
