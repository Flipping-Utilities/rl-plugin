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
 *   only while it is a writer ({@link #setWriter}, or every account this PC plays in local mode, {@link #setWriterAll};
 *   never an account it doesn't play, {@link #playedHere}). Otherwise it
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
	 * A round starts: nothing of {@code leftOut} is offered by {@link #pending} or taken by {@link #applyRemote} from now on. An
	 * account that isn't left out any more is one of {@link #newFolders}: what the site got meanwhile was let pass.
	 */
	void round(Set<String> leftOut);

	/** In the middle of a round, or without one: nothing of these is offered from now on. The rest is as {@link #round} left it. */
	void leaveOut(Set<String> leftOut);

	/**
	 * After a round: the accounts with something that is due and didn't go. Not what waits for a set time after a refusal, nor for an account
	 * that is left out.
	 */
	Set<String> sending();

	/** Accounts with trades another one has too, where nothing tells whose they are, so neither sends them; with that one. */
	java.util.Map<String, String> shares();

	/** Results that stay on this PC because they use items bought on an account that is left out (status). */
	int linkedWaiting();

	/** The round had more lines of accounts nobody plays now than it may offer ({@link #pending}): the next one goes on. */
	boolean laneFull();

	/**
	 * Up to {@code max} local lines not yet accepted by the server, oldest first, those of the accounts played now before all
	 * others. {@code derivedOf} null: facts and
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
	void unsent(List<Outgoing> sent);

	/**
	 * Records pulled from the server (rev order), written by other devices or by the site. Idempotent. Returns the
	 * accounts some of whose records couldn't be applied on this PC (not open here, or read-only): the sync client pulls
	 * them again once {@link #canApply} says so, rather than skipping them for good.
	 */
	Set<String> applyRemote(List<SyncWire.Remote> records, Set<String> only);

	/**
	 * A pull goes over its pages ({@code true}), or that is over: it has them all, stopped for now or was cut off. What was read in between
	 * can lack what the next page brings.
	 */
	void pulling(boolean on);

	/** End of a pull: recalculates what the pulled records touched (repairs where this client writes). */
	void pullDone();

	/**
	 * The pull reached the site's latest rev (every page, and every held account pulled again): what this client holds
	 * now is everything the site has. Accounts first synced here compare their own upgrade with the site's history then.
	 * Returns true when that changed what is pending (sync again soon).
	 */
	boolean pulledAll();

	/**
	 * Accounts whose derived lines the site refused (another result holds their units): the sync client pulls their
	 * whole history again, then the ledger recalculates them. Each is returned once.
	 */
	Set<String> takeRepairs();

	/** Accounts the site says belong to another osrs.cloud user: not synced here (status). */
	Set<String> foreignAccounts();

	/** Accounts the player removed on the site: not synced here until they are allowed there again (status). */
	Set<String> removedAccounts();

	/** The site says the player removed this account there. */
	void removedThere(String account);

	/** Those of {@link #removedAccounts} that the site just doesn't know any more (status). */
	Set<String> vanishedAccounts();

	/** The site doesn't know this account. It never did, as long as its record hasn't gone up; or it was deleted there. */
	void notRegistered(String account);

	/** Lines the site refused for good (never sent again): they don't reach the site (status). */
	int refusedForGood();

	/**
	 * Accounts whose own upgrade waits for its first complete pull to be reconciled with the site's history: none of
	 * their lines goes up before, and they don't write (N2: what they would derive counts this PC's 1.x results).
	 */
	Set<String> unreconciled();

	/**
	 * Accounts whose folder is new here (first seen, deleted and opened again, restored, rebuilt): the pull position is the
	 * profile's and says nothing about what such a folder holds, so their history is pulled again from the start. Kept in
	 * the folder itself, so a crash between its creation and the pull forgets nothing.
	 *
	 * @param stillHeld the accounts a pull from an earlier rev is saved for
	 */
	Set<String> newFolders(Set<String> stillHeld);

	/**
	 * These {@link #newFolders} are pulled from the start now. {@code byCursor}: by the profile's own pull, which is at 0;
	 * else as held accounts.
	 */
	void pullsAgain(Set<String> accounts, boolean byCursor);

	/** The profile's own pull runs from rev 0: an account whose folder it creates misses nothing. */
	void pullsEverything(boolean on);

	/** Every page of these held accounts is applied. */
	void pulledAgain(Set<String> accounts);

	/** Feature {@code trade-moves}: a trade an account gives back can be uploaded for another one of the user. */
	void tradeMoves(boolean can);

	/** The record format the site reads ({@code schema} of its hello): what an older one would cut or refuse waits for a newer. */
	void siteSchema(int schema);

	/** An answer didn't fit the format the last hello said (the site is being replaced by a newer one): ask again. */
	boolean schemaInDoubt();

	/** Accounts whose repairs stopped: the site kept refusing what this PC derives (status). */
	Set<String> repairsStopped();

	/** Pulled voids of transactions this PC doesn't have, ignored this session (status). */
	long orphanVoids();

	/**
	 * Whether this PC plays {@code account}: logged in here, or offers recorded here. Only such an account is ever leased,
	 * written or has its derived lines pushed from this PC; one whose data all came from the site or other devices (what
	 * this PC derives of it only replays pulled records) stays a follower, in local mode too.
	 */
	boolean playedHere(String account);

	/** Whether pulled records of {@code account} can be applied here now. */
	boolean canApply(String account);

	/** Whether this client writes the automatic results of {@code account} (see the class comment). */
	void setWriter(String account, boolean writer);

	/**
	 * Local mode: sync is off, or can't reach the site for long, so this client writes the results of every account it
	 * plays ({@link #playedHere}) on its own; the others stay followers. Results another device's lease refuses later
	 * are dropped ({@link #dropDerived}).
	 */
	void setWriterAll(boolean writer);

	/**
	 * Whether the ledger is in follow mode: no account writes its automatic results unless sync made it a writer (or
	 * local mode, {@link #setWriterAll}). Off when sync was off at the start (signed out): every account wrote its own.
	 */
	boolean follows();

	/**
	 * Sync starts over a ledger that wrote every account on its own (signed in after the start): follow mode from now on.
	 * Called in local mode ({@link #setWriterAll} true), so the accounts played here keep writing until their leases
	 * settle, exactly as when coming back online.
	 */
	void startFollowing();

	/**
	 * Accounts with work only a writer can do: derived lines not pushed yet, or a derivation that differs from what is
	 * stored (a choice or a fact no writer handled). The sync client asks for their lease.
	 */
	Set<String> needsWriter();

	/** The site took these, and another PC had written there since this one last pulled. Called before {@link #acknowledged}. */
	void sentBehind(List<Outgoing> sent);

	/** Whether an account sends nothing yet, as another PC can still be sending its orders: the site is asked again soon. */
	boolean waitsForOthers();

	/** Whether another PC wrote to the site since this one last pulled, as far as is known when a round starts or has pulled. */
	void behind(boolean others);

	/** The site answered a lease of the account, held or not: it knows now that a plugin writes its results. */
	void leased(String account);

	/**
	 * Another device writes {@code account}: its derived lines this client hasn't had accepted are dropped locally
	 * (they never reached the site; the holder's results replace them). Called only after {@link #pulledAll}: a line the
	 * site has came back with the pull and counts as accepted, so it is never dropped (B1).
	 */
	void dropDerived(String account);

	/** The server's data was reset ({@code hello.resync}): put every local record back in the outbox. */
	void resendAll();

	/** The player wants everything of the account sent again: kept with its state until the site has it. Any thread, never waits. */
	void sendAgain(String account);

	/** Accounts to {@link #resend}, also those asked for before a restart. Sync thread. */
	Set<String> toSendAgain();

	/** Accounts whose new acct record waits until the site says that it still has the account ({@link #confirmed}). */
	Set<String> unconfirmed();

	/** The site has this account, by its answer just now. */
	void confirmed(String account);

	/** The same for one account ({@link SyncV2Engine#sendAgain}), and it is asked about anew if the site didn't take it. Sync thread, between pushes. */
	void resend(String account);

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
