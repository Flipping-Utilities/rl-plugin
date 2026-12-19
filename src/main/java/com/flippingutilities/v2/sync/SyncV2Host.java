package com.flippingutilities.v2.sync;

import java.util.Collections;
import java.util.Map;
import java.util.Set;

/** What {@link SyncV2Engine} needs from the plugin besides the ledger and the transport. */
public interface SyncV2Host
{
	/** "osrs", "osrs-hc" or "rs3": the game of the loaded profile. */
	String game();

	/**
	 * Accounts logged in on this PC (unsigned account hashes), in this RuneLite client or another one of the profile:
	 * their leases are held. Empty when none.
	 */
	Set<String> accounts();

	/** Stable id of this install (never "site"). The lease is held per device. */
	String deviceId();

	/** Whether syncing is enabled and the user is signed in to the site. Off: local mode (every account written here). */
	boolean enabled();

	/**
	 * Another RuneLite client of the profile writes it and syncs it: this one does nothing (and doesn't go local).
	 */
	default boolean standby()
	{
		return false;
	}

	/** The last pulled rev for {@code game}, 0 when never synced. */
	long loadCursor(String game);

	void saveCursor(String game, long cursor);

	/** Per account, the cursor its held records must be pulled again from ({@link SyncLedger#applyRemote}). */
	default Map<String, Long> loadHeld(String game)
	{
		return Collections.emptyMap();
	}

	default void saveHeld(String game, Map<String, Long> held)
	{
	}
}
