package com.flippingutilities.v2.ui;

/** Navigation between the sidebar's views: two tabs, and drill-ins that always have a back. */
public interface Nav
{
	void showTab(String tab);

	void openItem(int itemId, String name);

	void openHoldings();

	/** Holdings, with the row of this item open. */
	default void openHolding(int itemId)
	{
		openHoldings();
	}

	void openUnresolved();

	void openUnresolvedDetail(String key);

	/** The page of one sale moves on to another: back still goes where it came from. */
	default void showUnresolvedDetail(String key)
	{
		openUnresolvedDetail(key);
	}

	/** Many alike, answered at once ({@link com.flippingutilities.v2.ui.model.UnresolvedGroup}). */
	default void openUnresolvedGroup(String groupKey)
	{
		say("Not available");
	}

	/** The pre-2.0 backlog, answered in bulk. */
	void openUnresolvedOlder();

	/** Answers given lately, with undo. */
	void openUnresolvedResolved();

	void openSwap(int itemId, String itemName, String historyKey);

	/** "Delete this trade…" of a history row. */
	default void openTakeBack(int itemId, String itemName, String historyKey)
	{
		say("Not available");
	}

	/** "Made from parts…" of a sale. */
	default void openMakeFrom(int itemId, String itemName, String historyKey)
	{
		say("Not available");
	}

	/** The settings: osrs.cloud, backup and data, the in-game options, and help. */
	void openSettings();

	/** The osrs.cloud sign-in and sync. */
	default void openCloud()
	{
		say("Not available");
	}

	/** Backup, restore, spreadsheet, delete, the 1.x file. */
	default void openData()
	{
		say("Not available");
	}

	/**
	 * Backup and data, at the 1.x history of the account's old name: to add it, or to take it out again. The sidebar goes to the account.
	 *
	 * @param accountId null: the one picked in the sidebar, else the one logged in; with neither the page opens as it is
	 */
	default void openOldName(String accountId)
	{
		openData();
	}

	void back();

	/** A plain message toast (no undo). */
	void say(String message);

	/** Opens the upgrade window (W3 wizard) on the scoped account. */
	default void openMigration()
	{
		say("The full review opens in the migration window");
	}

	/** Settings > "Offer setup hotkeys...". */
	default void openOfferSetup()
	{
		say("Not available");
	}

	/** Settings > "Custom recipes...". */
	default void openCustomRecipes()
	{
		say("Not available");
	}

	/** The GE history tab's untracked trades (opens with the in-game GE history). */
	default void openGeImport()
	{
		say("Not available");
	}
}
