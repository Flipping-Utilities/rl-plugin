package com.flippingutilities.v2.privacy;

import java.util.function.BooleanSupplier;

/**
 * The one gate for optional requests to osrs.cloud servers (assets.osrs.cloud, prices/papi...): allowed when the user is
 * logged in to osrs.cloud, or turned on "Allow osrs.cloud requests without login" (Privacy &amp; sync, off by default).
 * Everyone else gets the built-in data and makes no such request.
 *
 * <p>Check it right before each request (both inputs can change at any time), and re-check when either changes (see
 * {@link #CONFIG_KEY} and the osrs.cloud login listeners).
 */
public final class OsrsCloudAccess
{
	/** FlippingConfig key of the "Allow osrs.cloud requests without login" setting. */
	public static final String CONFIG_KEY = "allowOsrsCloudWithoutLogin";

	private final BooleanSupplier loggedIn;
	private final BooleanSupplier allowedWithoutLogin;

	public OsrsCloudAccess(BooleanSupplier loggedIn, BooleanSupplier allowedWithoutLogin)
	{
		this.loggedIn = loggedIn;
		this.allowedWithoutLogin = allowedWithoutLogin;
	}

	public boolean isAllowed()
	{
		return safe(loggedIn) || safe(allowedWithoutLogin);
	}

	/** Why a request was or wasn't made, for logs. */
	public String reason()
	{
		if (safe(loggedIn))
		{
			return "logged in to osrs.cloud";
		}
		return safe(allowedWithoutLogin) ? "allowed without login" : "not logged in and requests without login are off";
	}

	private static boolean safe(BooleanSupplier s)
	{
		try
		{
			return s != null && s.getAsBoolean();
		}
		catch (RuntimeException e)
		{
			return false;
		}
	}
}
