package com.flippingutilities.v2.settings;

/**
 * The osrs.cloud hosts the plugin talks to. The setting ({@code siteUrl}) defaults to empty, which means
 * "the host below": RuneLite writes every config default into the profile on first run, so a non-empty default
 * would be frozen into 50k profiles and a later host change would never reach them (review M29). Only a value the
 * user typed overrides it.
 */
public final class OsrsCloudHosts
{
	/** The site (login, trade sync, live GE slots, self-check). Change here, in one release, to move every user. */
	public static final String SITE = "https://beta.osrs.cloud";

	private OsrsCloudHosts()
	{
	}

	/** The configured site, or {@link #SITE} when the setting is empty. */
	public static String site(String configured)
	{
		return orDefault(configured, SITE);
	}

	private static String orDefault(String configured, String fallback)
	{
		return configured == null || configured.trim().isEmpty() ? fallback : configured.trim();
	}
}
