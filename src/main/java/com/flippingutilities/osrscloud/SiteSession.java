package com.flippingutilities.osrscloud;

import lombok.Data;

import java.util.UUID;

/**
 * Account-wide osrs.cloud state, stored in the plugin's root folder (shared by the regular and hardcore histories)
 * as {@value #FILE_NAME}.json.
 */
@Data
public class SiteSession
{
	public static final String FILE_NAME = "osrscloud.special";

	/** better-auth session token from the device login; null when logged out. */
	@lombok.ToString.Exclude
	private String sessionToken;
	/** Site user id (the Convex JWT sub) of the session, once known. */
	private String userId;
	/** Display name of the site user, for the login panel. */
	private String userName;
	/** Identifies this install: sync v2's lease identity is derived from it ({@code DeviceIdentity}). */
	private String deviceId = UUID.randomUUID().toString();

	public boolean isLoggedIn()
	{
		return sessionToken != null && !sessionToken.isEmpty();
	}
}
