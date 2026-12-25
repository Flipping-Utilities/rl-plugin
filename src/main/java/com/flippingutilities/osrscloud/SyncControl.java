package com.flippingutilities.osrscloud;

import com.flippingutilities.v2.sync.SyncV2Status;

/**
 * What {@link OsrsCloudSession} needs of the running sync v2 ({@code SyncV2Wiring}): its status for the UI, "Sync now",
 * and a clean stop before the session is dropped.
 */
public interface SyncControl
{
	/** The last round's status. Never blocks. */
	SyncV2Status status();

	/** Sync at the next tick, even before the first sync's spread ends. Never blocks. */
	void syncNow();

	/**
	 * Everything this PC has of an account goes up once more at the next tick ({@code SyncV2Engine.sendAgain}; docs/v2/sync.md, "An
	 * account removed on the site"). Call it once the site allows the account again. Never blocks.
	 *
	 * @param account its hash
	 */
	void sendAgain(String account);

	/**
	 * The user signs out: push what waits and release the leases while the session is still valid, so another PC writes
	 * at once. Blocking (bounded by sync v2's stop budget); called on the osrs.cloud thread, between ticks.
	 */
	void signingOut();
}
