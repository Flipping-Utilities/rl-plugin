package com.flippingutilities.v2.ui;

/** What the sidebar needs from the plugin around it. Keeps {@code FlippingPlugin} wiring to one small adapter. */
public interface SidebarHost
{
	/** The plugin's version, on the Settings page. */
	String version();

	/** Opens RuneLite's own settings page of the plugin: every option about what shows in the game. */
	default void openPluginSettings()
	{
	}

	/** Opens the upgrade window (W3: set up, preview, carry-in, progress) on an account (null: the first needing it). */
	default void openMigration(String accountId)
	{
	}

	SidebarHost NONE = () -> "2.0";
}
