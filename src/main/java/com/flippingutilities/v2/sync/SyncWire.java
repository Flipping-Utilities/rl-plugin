package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/** Wire values of the site's sync v2 API ({@code /api/sync/v2}, the site's docs/player-sync.md). */
public final class SyncWire
{
	/** The protocol of the requests and answers below. */
	public static final int PROTOCOL = 2;
	/**
	 * The protocols this plugin can speak, oldest first: sent as {@code X-FU-Protocol} on every request. 3 has the requests and
	 * answers of 2. A plugin that lists it sends an account's results after their trades and fills, and keeps what the player
	 * excluded: the builds before it can damage an account's results at its first sign-in, so the site can refuse them (426).
	 */
	public static final List<Integer> PROTOCOLS = Collections.unmodifiableList(java.util.Arrays.asList(PROTOCOL, 3));
	/** Request headers: the plugin version and the protocols it speaks (a site that doesn't know them ignores them). */
	public static final String CLIENT_HEADER = "X-FU-Client";
	public static final String PROTOCOL_HEADER = "X-FU-Protocol";
	/**
	 * The site's {@code minClient} is honoured from this plugin version on. Builds before 2.0 carry sync v2 behind a
	 * hidden setting (testers) and predate the version numbers {@code minClient} is written in: the site's current
	 * {@code "2.0.0"} would lock every one of them out. A site that must refuse them answers 426 instead.
	 */
	static final int ENFORCE_MIN_CLIENT_FROM_MAJOR = 2;

	private SyncWire()
	{
	}

	/** {@code GET hello}. {@code cursor}/{@code resync} are null without a token. */
	@Value
	@Builder
	public static class Hello
	{
		int protocol;
		/**
		 * Every protocol the site speaks, when it says (a later site may keep older ones for older plugins). Empty: only
		 * {@link #protocol}.
		 */
		@Builder.Default
		List<Integer> protocols = Collections.emptyList();
		int schema;
		int taxVersion;
		String minClient;
		int maxPushRecords;
		int maxPull;
		long leaseTtlMs;
		long leaseRenewMs;
		/**
		 * Feature {@code seen}: pushes may carry it, every answer names the user's latest rev, and the last page of a pull ends
		 * there. Without it the client pulls every round.
		 */
		boolean seen;
		/** Feature {@code trade-moves} ({@link SyncLedger#tradeMoves}). */
		boolean tradeMoves;
		Long cursor;
		boolean resync;

		/** Whether this plugin can talk to the site: one of the site's protocols is one this plugin speaks. */
		public boolean speaks(List<Integer> ours)
		{
			if (protocols != null && !protocols.isEmpty())
			{
				for (Integer p : protocols)
				{
					if (p != null && ours.contains(p))
					{
						return true;
					}
				}
				return false;
			}
			return ours.contains(protocol);
		}
	}

	/** {@code POST lease}. */
	@Value
	@Builder(toBuilder = true)
	public static class Lease
	{
		String accountId;
		boolean held;
		long epoch;
		long expiresAt;
		long acquiredRev;
		boolean heldByOther;
		/** How long a lease granted now lasts, and what is left of this one (0: an older site). */
		long ttlMs;
		long expiresInMs;
		/** Ask again after this long (0: an older site, as the hello said). */
		long renewMs;
		/** The user's latest rev, null from an older site. */
		Long rev;
	}

	/**
	 * {@code POST push}: one result per pushed record, in the order sent. {@code sideVoids} counts what the push voided on the
	 * site besides (it comes with the next pull). {@code cursor} is the user's rev after the push: not a pull cursor, other
	 * devices' records may sit below it, unless this client had seen everything up to {@code base}, the rev before it (null
	 * from an older site).
	 */
	@Value
	@Builder
	public static class PushResponse
	{
		@Builder.Default
		List<SyncResult> results = Collections.emptyList();
		int sideVoids;
		Long base;
		Long cursor;
	}

	/**
	 * A pulled record with the storage metadata the pushing device sent along (journal keys {@code @a}, {@code @i}, kept
	 * by the site as unknown keys): its arrival time there, so every PC replays the same lines in the same order, and
	 * the items it concerns (transactions and voids don't name them). Null when the record came without them (the site's
	 * own writes, an older client).
	 */
	@Value
	public static class Remote
	{
		LedgerRecord record;
		Long arrivedAt;
		int[] items;

		public static Remote of(LedgerRecord record)
		{
			return new Remote(record, null, null);
		}
	}

	@Value
	@Builder
	public static class PullPage
	{
		@Builder.Default
		List<Remote> records = Collections.emptyList();
		long cursor;
		boolean hasMore;
		/** Records of the page this plugin version couldn't read (a newer plugin's format): not in {@link #records}. */
		int unreadable;
	}

	/**
	 * The id the site answers a pushed record under (its {@code recordId}): {@code t:s} for a fill, the key of a
	 * suggestion, {@code i} for every other kind. Null when the record has none.
	 */
	public static String idOf(LedgerRecord record)
	{
		JsonObject json = RecordCodec.toJson(record);
		switch (record.kind())
		{
			case "f":
				return str(json, "t") + ":" + raw(json, "s");
			case "sug":
				return str(json, "key");
			default:
				return str(json, "i");
		}
	}

	private static String str(JsonObject o, String key)
	{
		JsonElement e = o.get(key);
		return e == null || e.isJsonNull() ? null : e.getAsString();
	}

	private static String raw(JsonObject o, String key)
	{
		JsonElement e = o.get(key);
		return e == null || e.isJsonNull() ? "undefined" : e.getAsString();
	}

	/**
	 * Whether plugin {@code client} is older than the site's {@code minClient}, comparing major.minor.patch (a
	 * pre-release suffix such as {@code -beta.3} is ignored: a beta of the minimum release may talk to the site). False
	 * when either is missing or unreadable (a dev build) or the plugin predates {@link #ENFORCE_MIN_CLIENT_FROM_MAJOR}.
	 */
	public static boolean tooOld(String client, String minClient)
	{
		int[] c = version(client), m = version(minClient);
		if (c == null || m == null || c[0] < ENFORCE_MIN_CLIENT_FROM_MAJOR)
		{
			return false;
		}
		for (int i = 0; i < 3; i++)
		{
			if (c[i] != m[i])
			{
				return c[i] < m[i];
			}
		}
		return false;
	}

	/** major.minor.patch of a version string, missing parts 0; null when it doesn't start with a number. */
	static int[] version(String v)
	{
		if (v == null)
		{
			return null;
		}
		String core = v.trim();
		int cut = core.length();
		for (int i = 0; i < core.length(); i++)
		{
			char ch = core.charAt(i);
			if (ch == '-' || ch == '+' || ch == ' ')
			{
				cut = i;
				break;
			}
		}
		core = core.substring(0, cut);
		if (core.isEmpty() || !Character.isDigit(core.charAt(0)))
		{
			return null;
		}
		String[] parts = core.split("\\.");
		int[] out = new int[3];
		try
		{
			for (int i = 0; i < Math.min(3, parts.length); i++)
			{
				out[i] = parts[i].isEmpty() ? 0 : Integer.parseInt(parts[i]);
			}
		}
		catch (NumberFormatException e)
		{
			return null;
		}
		return out;
	}
}
