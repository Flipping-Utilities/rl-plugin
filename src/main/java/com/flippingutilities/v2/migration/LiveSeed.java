package com.flippingutilities.v2.migration;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.v2.live.SessionState;
import com.google.gson.JsonObject;

/**
 * What the live tracker carries over from a v1 file at the upgrade: the session (start and active
 * time). Written into {@code account.json} (section {@link #SECTION}) by the upgrade; the
 * account's player applies it once to its {@code session.json} ({@link SessionState#seededFrom}). The v1 file's last
 * offers are not the tracker's: their ids are not the history's, and the login burst re-reads every slot anyway. Those its history
 * lacks are kept apart ({@link com.flippingutilities.v2.storage.v1.V1LastOffers}).
 */
public final class LiveSeed
{
	/** The {@code account.json} section the upgrade writes. */
	public static final String SECTION = "liveSeed";

	private LiveSeed()
	{
	}

	/** The v1 file's session. */
	public static SessionState of(AccountData data)
	{
		Long start = data.getSessionStartTime() == null ? null : data.getSessionStartTime().toEpochMilli();
		return SessionState.builder()
			.sessionStart(start)
			.sessionMs(Math.max(0, data.getAccumulatedSessionTimeMillis()))
			.build();
	}

	/** The seed an upgrade wrote, or null when the section is missing or empty (upgraded before seeds existed). */
	public static SessionState read(JsonObject accountState)
	{
		if (accountState == null || !accountState.has(SECTION) || !accountState.get(SECTION).isJsonObject()
			|| accountState.getAsJsonObject(SECTION).size() == 0)
		{
			return null;
		}
		return SessionState.read(accountState.getAsJsonObject(SECTION));
	}
}
