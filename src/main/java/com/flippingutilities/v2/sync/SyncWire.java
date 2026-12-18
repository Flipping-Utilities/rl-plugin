package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.model.LedgerRecord;
import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/** Wire values of the site's sync v2 API ({@code /api/sync/v2}, the site's docs/player-sync.md). */
public final class SyncWire
{
	public static final int PROTOCOL = 2;

	private SyncWire()
	{
	}

	/** {@code GET hello}. {@code cursor}/{@code resync} are null without a token. */
	@Value
	@Builder
	public static class Hello
	{
		int protocol;
		int schema;
		int taxVersion;
		String minClient;
		int maxPushRecords;
		int maxPull;
		long leaseTtlMs;
		long leaseRenewMs;
		Long cursor;
		boolean resync;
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
	}

	@Value
	@Builder
	public static class PushResponse
	{
		@Builder.Default
		List<SyncResult> results = Collections.emptyList();
		/** Transactions the server voided as a side effect (displaced, cascades); they come back on the next pull. */
		@Builder.Default
		List<String> sideVoids = Collections.emptyList();
		long cursor;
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
	}
}
