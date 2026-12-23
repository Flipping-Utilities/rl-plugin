package com.flippingutilities.v2.ui.model;

/** osrs.cloud for the sidebar: its state, and what the user can do about it. Nothing here blocks: call it on the EDT. */
public interface CloudSource
{
	/** What the user can switch. */
	enum Option
	{
		SYNC_TRADES,
		SHARE_OFFERS,
		CLOUD_PRICES,
		HEALTH_REPORT,
	}

	default CloudSnapshot cloud()
	{
		return CloudSnapshot.builder().build();
	}

	/** Changes with everything {@link #cloud} shows, but not with every sync that went well. */
	default long version()
	{
		return 0;
	}

	/** The user read what is sent and signs in: the page to approve it on opens in the browser. */
	default void signIn()
	{
	}

	/** That page again. */
	default void openSignInPage()
	{
	}

	default void cancelSignIn()
	{
	}

	default void signOut()
	{
	}

	default void syncNow()
	{
	}

	default void set(Option option, boolean on)
	{
	}

	/** Signs in the Flopper Discord bot with its one-time token. */
	default void signInBot(String token)
	{
	}

	default void signOutBot()
	{
	}

	CloudSource NONE = new CloudSource()
	{
	};
}
