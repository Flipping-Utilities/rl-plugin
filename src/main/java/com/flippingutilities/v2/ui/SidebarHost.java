package com.flippingutilities.v2.ui;

/**
 * What the sidebar needs from the plugin around it: the profile/login button and the switch back to
 * the classic (1.x) sidebar. Keeps {@code FlippingPlugin} wiring to one small adapter.
 */
public interface SidebarHost
{
	/** Plugin version shown in About. */
	String version();

	/** Signed in to osrs.cloud (profile button state). */
	boolean signedIn();

	/** Opens the login / profile dialog. */
	void openProfile();

	/** Switches the side panel back to the classic sidebar (a config toggle). */
	void useClassicSidebar();

	/** Opens the per-account Data screen (W9: upgrade state, export, backup, delete). */
	default void openData()
	{
	}

	/** Opens the upgrade window (W3: set up, preview, carry-in, progress) on an account (null: the first needing it). */
	default void openMigration(String accountId)
	{
	}

	SidebarHost NONE = new SidebarHost()
	{
		@Override
		public String version()
		{
			return "2.0";
		}

		@Override
		public boolean signedIn()
		{
			return false;
		}

		@Override
		public void openProfile()
		{
		}

		@Override
		public void useClassicSidebar()
		{
		}
	};
}
