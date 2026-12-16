package com.flippingutilities.v2.sync;

/** What {@link SyncV2Engine} needs from the plugin besides the ledger and the transport. */
public interface SyncV2Host
{
	/** "osrs", "osrs-hc" or "rs3": the game of the loaded profile. */
	String game();

	/** The logged-in account (unsigned account hash), or null when logged out. */
	String account();

	/** Stable id of this install (never "site"). The lease is held per device. */
	String deviceId();

	/** Whether syncing is enabled and the user is signed in to the site. */
	boolean enabled();

	/** The last pulled rev for {@code game}, 0 when never synced. */
	long loadCursor(String game);

	void saveCursor(String game, long cursor);
}
