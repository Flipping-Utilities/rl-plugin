package com.flippingutilities.v2.sync;

import java.io.IOException;
import java.util.List;

/**
 * The site's sync v2 endpoints, blocking. {@link HttpSyncTransport} talks to the site; tests plug in a fake or the
 * real site. Throws {@link IOException} for network failures and {@link SyncException} for error answers.
 */
public interface SyncTransport
{
	SyncWire.Hello hello(Long since) throws IOException, SyncException;

	/**
	 * Takes, renews or releases the account's lease.
	 *
	 * @param playing whether the account is logged in here. The site shows when an account's game was last open from this,
	 *                so a lease asked for only because work waits must not say it
	 * @param idle    nothing changed for a while: the site may answer a longer interval
	 */
	SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release, boolean playing, boolean idle)
		throws IOException, SyncException;

	/**
	 * Account-scoped records without {@code ac} get the outgoing line's account.
	 *
	 * @param seen this client has seen every rev up to this one: the site refuses derived lines when somebody wrote since.
	 *             Null: no such condition
	 */
	SyncWire.PushResponse push(String game, String deviceId, long since, Long seen, List<SyncLedger.Outgoing> records)
		throws IOException, SyncException;

	SyncWire.PullPage pull(String game, long since, int limit) throws IOException, SyncException;
}
