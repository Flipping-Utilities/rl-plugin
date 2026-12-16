package com.flippingutilities.v2.settings;

/** Exposes {@link BuildInfo#from} to tests in other packages. */
public final class BuildInfoAccess
{
	private BuildInfoAccess()
	{
	}

	public static BuildInfo from(String version, String channel)
	{
		return BuildInfo.from(version, channel);
	}
}
