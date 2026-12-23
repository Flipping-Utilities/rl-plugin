package com.flippingutilities.v2.data;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import net.runelite.client.util.Filepath;

/**
 * Everything the Data screen shows and does, per account. The seams other streams implement:
 * <ul>
 *     <li>{@link #migration} — W3 (migration state, Looks right / Review…);</li>
 *     <li>{@link #v1File} — W1 (the frozen v1 file and its escape hatch);</li>
 *     <li>{@link #groups}, {@link #previewGroupChange} — W2 (account groups, previewed recalculation);</li>
 *     <li>{@link #rules}, {@link #turnOffRule} — W2 (standing rules from decisions/policies);</li>
 *     <li>{@link #backup}, {@link #restore} — W1 (JSONL backup/restore);</li>
 *     <li>{@link #csv} — W1 (CSV over trade/fill/transaction records; 1.x files until then).</li>
 * </ul>
 * {@link V1DataModel} is today's implementation over the 1.x files, with the 2.0-only parts reporting "not yet".
 * Every method is called off the EDT except the plain getters used while painting ({@link #accounts}, statuses).
 */
public interface DataModel
{
	/** An account, keyed by its account hash when known (renaming doesn't fork it), else its file name. */
	final class Account
	{
		public final String key;
		/** Current RSN. */
		public final String name;
		/** Older names of the same account, for the tooltip. */
		public final List<String> formerNames;
		public final boolean loggedIn;

		public Account(String key, String name, List<String> formerNames, boolean loggedIn)
		{
			this.key = key;
			this.name = name;
			this.formerNames = formerNames == null ? Collections.emptyList() : formerNames;
			this.loggedIn = loggedIn;
		}

		@Override
		public String toString()
		{
			return name;
		}
	}

	/** Where the account is in the 2.0 upgrade (W3). */
	final class Migration
	{
		public enum State
		{
			/** 2.0 is not running. */
			NOT_AVAILABLE,
			/** The ledger is being built in the background (or waits for the account's login). */
			IN_PROGRESS,
			/** The review's numbers are ready: the setup window lets the user rebuild the account in another mode. */
			NEEDS_SETUP,
			/**
			 * "Couldn't finish": the account records in 2.0 from an empty history meanwhile, its 1.x file is kept; Retry
			 * rebuilds from it.
			 */
			FAILED,
			/** Upgraded in the recommended mode, not reviewed yet: "Looks right" or "Review…". */
			WAITING_FOR_CONFIRMATION,
			/** The user confirmed it (or reviewed it). */
			CONFIRMED
		}

		public final State state;
		/** "Recalculated", "Old until now, new from now on", "Fresh start"... or null. */
		public final String choice;
		/** One line, e.g. "All time 20.5B → 24.3B". */
		public final String detail;
		/** "Review…" is available: the account was upgraded from a 1.x file still there. */
		public final boolean canReview;

		public Migration(State state, String choice, String detail, boolean canReview)
		{
			this.state = state;
			this.choice = choice;
			this.detail = detail;
			this.canReview = canReview;
		}
	}

	/** The 1.x file of the account (frozen at the upgrade; written by 2.0 only on request). */
	final class V1File
	{
		public enum State
		{
			/** The 1.x file is the only store (no 2.0 storage in this build yet). */
			ONLY_STORE,
			/**
			 * Upgraded: the file stays as it was at the upgrade. A 1.x client's later saves are imported; 2.0 writes it
			 * only through "Write my 2.0 trades into it".
			 */
			FROZEN,
			/** Upgraded and confirmed long ago: 2.0 keeps the file compressed, and can put it back. A 1.x client finds none. */
			COMPRESSED,
			/** The account has no 1.x file (new in 2.0); "Write my 2.0 trades" creates one. */
			NONE
		}

		public final State state;
		public final String fileName;
		/** When 2.0 last wrote it on request (null = never). */
		public final Instant lastWritten;
		/** When it was frozen (the upgrade), or null. */
		public final Instant stoppedAt;
		/** COMPRESSED: a 1.x client has a file under the name all the same, one it started since. */
		public final boolean startedSince;
		/** ... which it saved over the file after it was restored. */
		public final boolean savedOver;

		public V1File(State state, String fileName, Instant lastWritten, Instant stoppedAt)
		{
			this(state, fileName, lastWritten, stoppedAt, false, false);
		}

		public V1File(State state, String fileName, Instant lastWritten, Instant stoppedAt, boolean startedSince, boolean savedOver)
		{
			this.startedSince = startedSince;
			this.savedOver = savedOver;
			this.state = state;
			this.fileName = fileName;
			this.lastWritten = lastWritten;
			this.stoppedAt = stoppedAt;
		}
	}

	/** An account group: accounts whose holdings match together (one group per account). */
	final class Group
	{
		public final String id;
		public final String name;
		public final List<String> memberKeys;

		public Group(String id, String name, List<String> memberKeys)
		{
			this.id = id;
			this.name = name;
			this.memberKeys = memberKeys;
		}
	}

	/** The effect of a membership change, shown before it is applied. */
	final class GroupPreview
	{
		/** False when the preview can't be computed yet (no 2.0 ledger in this build). */
		public final boolean available;
		/** e.g. "Recalculates 41 sales: all time 20.5B → 20.7B". */
		public final String summary;

		public GroupPreview(boolean available, String summary)
		{
			this.available = available;
			this.summary = summary;
		}
	}

	/** A standing rule ("Always treat Twisted bow as Kept"), from a decision with apply-to-future. */
	final class Rule
	{
		public final String id;
		public final String text;
		public final Instant since;

		public Rule(String id, String text, Instant since)
		{
			this.id = id;
			this.text = text;
			this.since = since;
		}
	}

	/** The result of a backup restore. */
	final class RestoreReport
	{
		public final long added;
		public final long alreadyThere;
		public final long rejected;

		public RestoreReport(long added, long alreadyThere, long rejected)
		{
			this.added = added;
			this.alreadyThere = alreadyThere;
			this.rejected = rejected;
		}
	}

	List<Account> accounts();

	Migration migration(Account account);

	/**
	 * "Review…": recomputes the setup window's numbers from the account's 1.x file (in the background) and opens it;
	 * applying a choice there rebuilds the account (what 2.0 recorded since is kept). Only called when
	 * {@link Migration#canReview}. Off the EDT.
	 */
	void reviewUpgrade(Account account);

	V1File v1File(Account account);

	/**
	 * Null when the upgrade can be confirmed from the Data screen (the same "Looks right" as the sidebar card), otherwise
	 * why not.
	 */
	default String confirmUpgradeUnavailableReason(Account account)
	{
		return "Comes with the 2.0 storage";
	}

	/** "Looks right": records that the user reviewed the account's upgrade (the banner goes away). Off the EDT. */
	default void confirmUpgrade(Account account)
	{
		throw new UnsupportedOperationException("Comes with the 2.0 storage");
	}

	/** "Restore the 1.x file": writes a {@link V1File.State#COMPRESSED} one again. Off the EDT. */
	default void restoreV1File(Account account)
	{
		throw new UnsupportedOperationException("Comes with the 2.0 storage");
	}

	/**
	 * Null when "Write my 2.0 trades into the 1.x file" can run for this account (before going back to 1.x), otherwise
	 * why not.
	 */
	default String writeV1CopyUnavailableReason(Account account)
	{
		return "Comes with the 2.0 storage";
	}

	/**
	 * The escape hatch: 2.0 writes its trades into the account's 1.x file once (creating it when there is none), so a
	 * 1.x client shows them. Old-version clients must be closed first. Returns a one-line result. Off the EDT.
	 */
	default String writeV1Copy(Account account)
	{
		throw new UnsupportedOperationException("Comes with the 2.0 storage");
	}

	List<Group> groups();

	/** Computes what moving {@code account} into {@code groupId} (null = no group) would change. Off the EDT. */
	GroupPreview previewGroupChange(Account account, String groupId);

	/** Applies a previewed change. Off the EDT. */
	void applyGroupChange(Account account, String groupId);

	List<Rule> rules(Account account);

	/** Stops a standing rule for future trades (past changes are reverted from the item's Changes list). */
	void turnOffRule(Account account, Rule rule);

	HistoryCsv csv();

	/** What {@link #csv} knows the account by. Its key when it can: two accounts can seem to have the same name. */
	default String csvAccount(Account account)
	{
		return account.key;
	}

	/** Null when backup/restore works, otherwise why not (e.g. "Comes with the 2.0 storage"). */
	String backupUnavailableReason();

	/** {@link #backupUnavailableReason()} for one account (2.0 backs up upgraded accounts only). */
	default String backupUnavailableReason(Account account)
	{
		return backupUnavailableReason();
	}

	/** Writes a full-fidelity JSONL backup of the account. Off the EDT. */
	void backup(Account account, Filepath file) throws Exception;

	/** Restores a JSONL backup into the account (duplicates skipped). Off the EDT. */
	RestoreReport restore(Account account, Filepath file) throws Exception;

	/**
	 * What restoring {@code file} into the account would do, checked without changing anything (the whole file is
	 * read: a damaged or incomplete backup fails here). Shown before the restore runs. Off the EDT.
	 */
	default String restorePreview(Account account, Filepath file) throws Exception
	{
		return null;
	}

	/**
	 * Saves a copy of the account's 1.x file, as 1.x wrote it: a full backup of an account still on 1.x (put it back
	 * in the plugin folder to restore it). Used by "Export first…" when the 2.0 backup isn't available. Off the EDT.
	 */
	default void copyV1File(Account account, Filepath target) throws Exception
	{
		throw new UnsupportedOperationException("No 1.x file to copy");
	}

	/** Anonymised JSONL of every account's history, for the migration corpus. Off the EDT. */
	AnonymisedHistoryExport.Summary exportAnonymised(Filepath file) throws Exception;

	/** Null when the account can be deleted now, otherwise why not ("You're logged in on it"). */
	String deleteBlockedReason(Account account);

	/** Deletes the account's history from this computer. Off the EDT. */
	void delete(Account account) throws Exception;

	/**
	 * The name of the account's 1.x file when deleting can also delete it (the confirmation offers it), else null.
	 * Called on the EDT: reads published state only.
	 */
	default String deletableV1File(Account account)
	{
		return null;
	}

	/** 2.0 keeps the account's 1.x file compressed: that copy goes with the account. EDT: published state only. */
	default boolean compressedV1GoesAlong(Account account)
	{
		return false;
	}

	/** {@link #delete(Account)}, also deleting the account's 1.x file when {@code alsoV1File}. Off the EDT. */
	default void delete(Account account, boolean alsoV1File) throws Exception
	{
		delete(account);
	}

	/** Version and channel for About, e.g. "2.0.0-beta.3 (beta)". */
	String buildLabel();
}
