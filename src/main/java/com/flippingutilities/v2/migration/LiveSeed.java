package com.flippingutilities.v2.migration;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.v2.live.LimitWindow;
import com.flippingutilities.v2.live.SessionState;
import com.google.gson.JsonObject;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * What the live tracker carries over from a v1 file at the upgrade: the buy-limit windows still running and the
 * session (start and active time). Written into {@code account.json} (section {@link #SECTION}) by the upgrade; the
 * account's player applies it once to its {@code session.json} ({@link SessionState#seededFrom}). The v1 file's last
 * offers are not carried over: their ids are not the history's, and the login burst re-reads every slot anyway.
 */
public final class LiveSeed
{
	/** The {@code account.json} section the upgrade writes. */
	public static final String SECTION = "liveSeed";

	private LiveSeed()
	{
	}

	/** The v1 file's running limit windows (reset after {@code now}) and its session. */
	public static SessionState of(AccountData data, long now)
	{
		Map<Integer, LimitWindow> limits = new TreeMap<>();
		if (data.getTrades() != null)
		{
			for (FlippingItem item : data.getTrades())
			{
				if (item == null || item.getHistory() == null || item.getGeLimitResetTime() == null)
				{
					continue;
				}
				long resetAt = item.getGeLimitResetTime().toEpochMilli();
				long used = item.getItemsBoughtThisLimitWindow();
				if (resetAt > now && used > 0)
				{
					limits.merge(item.getItemId(), new LimitWindow(used, resetAt),
						(a, b) -> new LimitWindow(a.getUsed() + b.getUsed(), Math.max(a.getResetAt(), b.getResetAt())));
				}
			}
		}
		Long start = data.getSessionStartTime() == null ? null : data.getSessionStartTime().toEpochMilli();
		return SessionState.builder()
			.limits(Collections.unmodifiableMap(limits))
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
