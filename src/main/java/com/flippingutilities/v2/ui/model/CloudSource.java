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

	/** Whether an account of {@link CloudSnapshot#getAccounts} is synced, or stays on this computer. */
	default void sync(String accountId, boolean on)
	{
	}

	/** Everything of an account that is {@link CloudSnapshot.Account#getGone gone} from osrs.cloud goes up again, if it takes it. */
	default void sendAgain(String accountId)
	{
	}

	CloudSource NONE = new CloudSource()
	{
	};
}
