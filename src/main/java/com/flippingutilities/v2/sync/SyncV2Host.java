package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.settings.BuildInfo;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import lombok.Value;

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

	/**
	 * Accounts the player keeps on this computer (unsigned account hashes): nothing of them is sent or taken, and no lease is
	 * held. Throws when that isn't known: nothing may be sent then.
	 */
	default Set<String> leftOut()
	{
		return Collections.emptySet();
	}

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

	/** The plugin version (checked against the site's {@code minClient}; an unreadable-records mark is per version). */
	default String clientVersion()
	{
		return BuildInfo.get().version();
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

	/** Where pulled records this plugin version couldn't read start, or null ({@link Unreadable}). */
	default Unreadable loadUnreadable(String game)
	{
		return null;
	}

	/** Saves (null: clears) the unreadable-records mark, next to the cursor. */
	default void saveUnreadable(String game, Unreadable mark)
	{
	}

	/**
	 * Pulled records plugin {@code version} couldn't read (a newer plugin's format) were skipped from cursor {@code rev}
	 * on. The pull goes on past them; once the plugin version changes, the pull starts again from {@code rev}, so an
	 * update reads what an older version skipped (applying is idempotent).
	 */
	@Value
	class Unreadable
	{
		long rev;
		String version;
	}
}
