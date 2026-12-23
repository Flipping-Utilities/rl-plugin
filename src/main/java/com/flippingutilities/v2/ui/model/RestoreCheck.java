package com.flippingutilities.v2.ui.model;

import lombok.Value;
import net.runelite.client.util.Filepath;

/** What restoring a backup would do, checked before anything changes. */
@Value
public class RestoreCheck
{
	Filepath file;
	/** Why it can't be restored, or null. */
	String refused;
	String accountId;
	String name;
	/** When the backup was made, 0 when it doesn't say. */
	long madeAt;
	/** Orders the account has here since then: they aren't in the backup. */
	int since;

	public static RestoreCheck refused(String why)
	{
		return new RestoreCheck(null, why, null, null, 0, 0);
	}
}
