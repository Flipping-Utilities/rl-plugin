package com.flippingutilities.v2.ui;

/**
 * What the sidebar needs from the plugin around it: the profile/login button, plugin settings and the switch back to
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

	/** Opens RuneLite's configuration panel on this plugin. */
	void openPluginSettings();

	/** Switches the side panel back to the classic sidebar (a config toggle). */
	void useClassicSidebar();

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
		public void openPluginSettings()
		{
		}

		@Override
		public void useClassicSidebar()
		{
		}
	};
}
