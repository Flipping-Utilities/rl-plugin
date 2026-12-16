package com.flippingutilities.sync;

import com.flippingutilities.flips.FlipAlgorithm;
import com.flippingutilities.model.AccountData;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * What the {@link SyncEngine} needs from the plugin. The plugin implementation runs data operations on the client
 * thread (where the trade history is mutated); tests run them directly.
 */
public interface SyncHost
{
	/** "osrs" or "osrs-hc", the game of the loaded history. */
	String game();

	/** Changes whenever the loaded history is replaced (eg hopping between hardcore and regular worlds). */
	long dataGeneration();

	/** Whether trade syncing is enabled in the config. */
	boolean syncEnabled();

	/** Loaded accounts by display name. Only touched inside {@link #onDataThread}. */
	Map<String, AccountData> accounts();

	<T> T onDataThread(Callable<T> op) throws Exception;

	SyncCursor loadCursor();

	void saveCursor(SyncCursor cursor);

	/** Name and ge limit of an item, called on the data thread. */
	String itemName(int itemId);

	int geLimit(int itemId);

	/** Creates an empty local account for an account that only exists on the site. Called on the data thread. */
	AccountData createAccount(String displayName);

	/** The given accounts were changed by the sync (saved later, views rebuilt). Called on the data thread. */
	void dataChanged(Set<String> accountNames, boolean historyChanged);

	FlipAlgorithm localFlipAlgorithm();

	Long localHybridCutoverAt();

	/** Adopts the flip calculation preference stored on the site. */
	void applyRemotePrefs(FlipAlgorithm algorithm, Long hybridCutoverAt);

	/**
	 * True when 2.0 writes this account's file: trades pulled into 1.x's copy would never be saved, so the pull stops
	 * before them without moving its cursor (review M12; they are fetched again once 2.0 takes pulled trades).
	 */
	default boolean ownedBy2(String accountName)
	{
		return false;
	}
}
