package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.model.LedgerRecord;
import java.util.List;
import lombok.Value;

/**
 * What the sync client needs from the local ledger (W1 journal + W2 engine). This is the seam: the sync code only sees
 * {@link LedgerRecord}s, the store and the engine stay behind it. All methods are called from the sync thread; an
 * implementation hands the work to the ledger thread (records.md §15) and waits for it.
 *
 * <p>Contract the implementation must keep:</p>
 * <ul>
 *   <li><b>Writer flag.</b> The engine may produce automatic results ({@code v2} transactions, voids of them) for an
 *   account only while {@link #setWriter} last said {@code true} for it. While {@code false} it journals facts and the
 *   user's own work (user transactions, decisions…) but never matches: those results come from the lease holder, via
 *   {@link #applyRemote}. When the flag turns {@code true} the sync client has already pulled everything the previous
 *   holder wrote (pull-before-match), so the engine may now match what is unmatched.</li>
 *   <li><b>Remote records are adopted, not recomputed.</b> {@link #applyRemote} journals what other devices and the
 *   site wrote: facts and choices go through the engine like local ones (minus matching while not the writer);
 *   transactions and voids are taken as they are. It must be idempotent (records come back after our own push).</li>
 *   <li><b>Outbox.</b> {@link #pending} returns local lines the server has not acknowledged, oldest first, and keeps
 *   returning them until {@link #acknowledged} accepts or rejects them, across restarts (the journal is the queue).</li>
 * </ul>
 */
public interface SyncLedger
{
	/** Up to {@code max} local records not yet acknowledged by the server, in journal order. */
	List<Outgoing> pending(int max);

	/**
	 * The server's answer for records returned by {@link #pending}. Accepted ones ({@code ok}, {@code merged},
	 * {@code unchanged}) leave the outbox. Rejected ones leave it too and are reported (the reason is a validator
	 * code, see the site's docs/player-sync.md): resending would fail again.
	 * Automatic records refused because of the lease are not passed here but to {@link #dropAutomatic}.
	 */
	void acknowledged(List<Outgoing> sent, List<SyncResult> results);

	/** Records pulled from the server (rev order), written by other devices or by the site. Idempotent. */
	void applyRemote(List<LedgerRecord> records);

	/** Whether this client is the writer of automatic results for {@code account} (see the class comment). */
	void setWriter(String account, boolean writer);

	/**
	 * Automatic records the server refused because this client no longer holds the account's lease (or holds it but had
	 * not pulled far enough): they were computed on a stale book. Remove them locally, without journaling voids; the
	 * holder's results arrive with the next pull, and the engine matches again if it becomes the writer.
	 */
	void dropAutomatic(String account, List<Outgoing> refused);

	/** The server's data was reset ({@code hello.resync}): put every local record back in the outbox. */
	void resendAll();

	/** One outbox line: the record, the account whose journal holds it, and a token the ledger uses to ack it. */
	@Value
	class Outgoing
	{
		String account;
		LedgerRecord record;
		long token;
	}
}
