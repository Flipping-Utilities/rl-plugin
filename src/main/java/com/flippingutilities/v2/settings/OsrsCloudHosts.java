package com.flippingutilities.v2.settings;

/**
 * The osrs.cloud hosts the plugin talks to. The settings ({@code siteUrl}, {@code convexUrl}) default to empty, which
 * means "the hosts below": RuneLite writes every config default into the profile on first run, so a non-empty default
 * would be frozen into 50k profiles and a later host change would never reach them (review M29). Only a value the
 * user typed overrides these.
 */
public final class OsrsCloudHosts
{
	/** The site (login, trade sync, self-check). Change here, in one release, to move every user. */
	public static final String SITE = "https://beta.osrs.cloud";
	/** The Convex deployment receiving live GE slots. */
	public static final String CONVEX = "https://c.osrs.cloud";

	private OsrsCloudHosts()
	{
	}

	/** The configured site, or {@link #SITE} when the setting is empty. */
	public static String site(String configured)
	{
		return orDefault(configured, SITE);
	}

	/** The configured Convex deployment, or {@link #CONVEX} when the setting is empty. */
	public static String convex(String configured)
	{
		return orDefault(configured, CONVEX);
	}

	private static String orDefault(String configured, String fallback)
	{
		return configured == null || configured.trim().isEmpty() ? fallback : configured.trim();
	}
}
