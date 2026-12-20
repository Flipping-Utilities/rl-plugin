package com.flippingutilities.v2.data;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import net.runelite.client.util.Filepath;

/**
 * Everything the Data screen shows and does, per account. The seams other streams implement:
 * <ul>
 *     <li>{@link #migration} — W3 (migration state, Redo setup…);</li>
 *     <li>{@link #v1File} — W1 (v1 dual-write until the account confirms);</li>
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
			/** No 2.0 storage in this build yet (or 2.0 is off: classic sidebar). */
			NOT_AVAILABLE,
			/** The ledger is being built in the background (or waits for the account's login). */
			IN_PROGRESS,
			/** A large history waits for the user's choice in the setup window. */
			NEEDS_SETUP,
			/** "Couldn't finish": the account stays on 1.x, nothing is lost. */
			FAILED,
			/** Upgraded in the background, waiting for "Looks right" (the 1.x file is still written). */
			WAITING_FOR_CONFIRMATION,
			/** The user confirmed a choice. */
			CONFIRMED
		}

		public final State state;
		/** "Recalculated", "Old until now, new from now on", "Fresh start"... or null. */
		public final String choice;
		/** One line, e.g. "All time 20.5B → 24.3B". */
		public final String detail;
		public final boolean canRedo;

		public Migration(State state, String choice, String detail, boolean canRedo)
		{
			this.state = state;
			this.choice = choice;
			this.detail = detail;
			this.canRedo = canRedo;
		}
	}

	/** The 1.x file of the account (W1 dual-write). */
	final class V1File
	{
		public enum State
		{
			/** The 1.x file is the only store (no 2.0 storage in this build yet). */
			ONLY_STORE,
			/** 2.0 keeps the 1.x file up to date until the account confirms its upgrade. */
			DUAL_WRITE,
			/** Confirmed: the 1.x file is no longer written. */
			STOPPED
		}

		public final State state;
		public final String fileName;
		public final Instant lastWritten;
		public final Instant stoppedAt;

		public V1File(State state, String fileName, Instant lastWritten, Instant stoppedAt)
		{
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

	/** Opens the migration wizard again (W3). Only called when {@link Migration#canRedo}. */
	void redoSetup(Account account);

	V1File v1File(Account account);

	/**
	 * Null when the upgrade can be confirmed from the Data screen (the same "Looks right" as the sidebar card), otherwise
	 * why not.
	 */
	default String confirmUpgradeUnavailableReason(Account account)
	{
		return "Comes with the 2.0 storage";
	}

	/** "Looks right": confirms the account's upgrade; the 1.x file is no longer written. Off the EDT. */
	default void confirmUpgrade(Account account)
	{
		throw new UnsupportedOperationException("Comes with the 2.0 storage");
	}

	/**
	 * Null when "Keep the 1.x file updated" can be turned back on for this confirmed account (before going back to
	 * 1.x), otherwise why not.
	 */
	default String keepV1UpdatedUnavailableReason(Account account)
	{
		return "Comes with the 2.0 storage";
	}

	/** 2.0 writes the 1.x file again (until the next confirmation). Off the EDT. */
	default void keepV1Updated(Account account)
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

	/** Version and channel for About, e.g. "2.0.0-beta.3 (beta)". */
	String buildLabel();
}
