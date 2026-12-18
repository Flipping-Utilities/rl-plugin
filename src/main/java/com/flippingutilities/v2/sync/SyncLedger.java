package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.model.LedgerRecord;
import java.util.List;
import java.util.Set;
import lombok.Value;

/**
 * What the sync client needs from the local ledger (journal + engine). This is the seam: the sync code only sees
 * {@link LedgerRecord}s, the store and the engine stay behind it. All methods are called from the sync thread; an
 * implementation hands the work to the ledger thread (records.md §15) and waits for it.
 *
 * <p>Contract the implementation must keep:</p>
 * <ul>
 *   <li><b>Writer flag.</b> The engine journals derived results (transactions, voids, engine movements) for an account
 *   only while it is a writer ({@link #setWriter}, or every account in local mode, {@link #setWriterAll}). Otherwise it
 *   journals facts and the user's choices, derives from them for display, and takes the writer's results as they come
 *   ({@link #applyRemote}). When the flag turns on, the sync client has pulled everything the previous holder wrote
 *   (pull-before-match), and the engine recalculates and repairs what waited for a writer.</li>
 *   <li><b>Remote records are adopted, not recomputed.</b> {@link #applyRemote} journals what other devices and the
 *   site wrote, verbatim, including transactions, voids and legacy results. It is idempotent (records come back after
 *   our own push). {@link #pullDone} then recalculates what they touched.</li>
 *   <li><b>Outbox.</b> {@link #pending} returns local lines the server has not accepted, oldest first, in two phases:
 *   facts and choices first (they need no lease), derived lines only for accounts this client writes. A line stays
 *   pending across restarts until it is accepted; a rejected one is retried later.</li>
 * </ul>
 */
public interface SyncLedger
{
	/**
	 * Up to {@code max} local lines not yet accepted by the server, oldest first. {@code derivedOf} null: facts and
	 * choices of every account (no derived line); otherwise the derived lines of those accounts only.
	 */
	List<Outgoing> pending(int max, Set<String> derivedOf);

	/**
	 * The server's answer for lines returned by {@link #pending}. Accepted ones ({@code ok}, {@code merged},
	 * {@code unchanged}) leave the outbox. Rejected ones are kept and retried later (the reason is a validator code, see
	 * the site's docs/player-sync.md); lease refusals ({@code LEASE_NOT_HELD}, {@code PULL_REQUIRED}) stay pending as
	 * they are until the lease is settled ({@link #dropDerived}).
	 */
	void acknowledged(List<Outgoing> sent, List<SyncResult> results);

	/** Lines returned by {@link #pending} whose push failed (offline, error): pending again, offered at the next push. */
	default void unsent(List<Outgoing> sent)
	{
	}

	/**
	 * Records pulled from the server (rev order), written by other devices or by the site. Idempotent. Returns the
	 * accounts some of whose records couldn't be applied on this PC (not open here, or read-only): the sync client pulls
	 * them again once {@link #canApply} says so, rather than skipping them for good.
	 */
	Set<String> applyRemote(List<SyncWire.Remote> records, Set<String> only);

	/** End of a pull: recalculates what the pulled records touched (repairs where this client writes). */
	void pullDone();

	/** Whether pulled records of {@code account} can be applied here now. */
	boolean canApply(String account);

	/** Whether this client writes the automatic results of {@code account} (see the class comment). */
	void setWriter(String account, boolean writer);

	/**
	 * Local mode: sync is off, or can't reach the site for long, so this client writes every account's results on its
	 * own. Results another device's lease refuses later are dropped ({@link #dropDerived}).
	 */
	void setWriterAll(boolean writer);

	/**
	 * Accounts with work only a writer can do: derived lines not pushed yet, or a derivation that differs from what is
	 * stored (a choice or a fact no writer handled). The sync client asks for their lease.
	 */
	Set<String> needsWriter();

	/**
	 * Another device writes {@code account}: its derived lines this client hasn't had accepted are dropped locally
	 * (they never reached the site; the holder's results replace them).
	 */
	void dropDerived(String account);

	/** The server's data was reset ({@code hello.resync}): put every local record back in the outbox. */
	void resendAll();

	/** One outbox line: the record, the account whose journal holds it, its arrival there and items, and a token. */
	@Value
	class Outgoing
	{
		String account;
		LedgerRecord record;
		long token;
		long arrivedAt;
		int[] items;

		public Outgoing(String account, LedgerRecord record, long token)
		{
			this(account, record, token, 0, null);
		}

		public Outgoing(String account, LedgerRecord record, long token, long arrivedAt, int[] items)
		{
			this.account = account;
			this.record = record;
			this.token = token;
			this.arrivedAt = arrivedAt;
			this.items = items;
		}
	}
}
