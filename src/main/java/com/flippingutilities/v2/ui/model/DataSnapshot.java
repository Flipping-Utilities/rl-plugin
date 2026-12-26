package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Value;
import net.runelite.client.util.Filepath;

/** What the Data page shows of the account in scope (or of all of them). */
@Value
@Builder(toBuilder = true)
public class DataSnapshot
{
	/** {@link Account#unsent}: osrs.cloud has the account, but what of it isn't known now. */
	public static final int NOT_KNOWN = -2;

	/** False: 2.0 isn't running (yet). */
	boolean running;
	/** The accounts 2.0 records, of the scope: what a backup or a spreadsheet of it holds. */
	@Builder.Default
	List<AccountRef> recorded = Collections.emptyList();
	/** The one account of the scope; null for all accounts, or without any. */
	Account account;
	/** Accounts deleted on this computer, newest first (whatever the scope). */
	@Builder.Default
	List<Deleted> deleted = Collections.emptyList();

	@Value
	@Builder(toBuilder = true)
	public static class Account
	{
		AccountRef ref;
		/** 2.0 records it; false: its upgrade isn't done, it can only be deleted. */
		boolean recorded;
		/** Its automatic backups that can be restored, newest first. */
		@Builder.Default
		List<Backup> backups = Collections.emptyList();
		@Builder.Default
		V1 v1 = V1.NONE;
		/** Its 1.x file's name, or the one 2.0 would write. */
		String v1File;
		/** It was upgraded from a 1.x file: the upgrade can be reviewed again. */
		boolean canReview;
		/** Why it can't be deleted now, or null. */
		String deleteBlocked;
		/** Trades of it that osrs.cloud doesn't have: none of them comes back from there. Null: osrs.cloud has nothing of the account. Or {@link #NOT_KNOWN}. */
		@Builder.Default
		Integer unsent = 0;
		/** Deleting can take the 1.x file along (else it stays for a 1.x client). */
		boolean v1Deletable;
		/** 1.x histories nobody logged in to: one of them can be this account's, from before its name changed. */
		@Builder.Default
		List<OldName> oldNames = Collections.emptyList();
	}

	/** A 1.x history that waits for its account. */
	@Value
	@Builder(toBuilder = true)
	public static class OldName
	{
		String file;
		String name;
		/** What it holds is known: the player can tell whose it is. */
		boolean read;
		/** Only the other RuneLite client knows. */
		boolean elsewhere;
		int offers;
		/** Of its first and its last offer; 0: it has none. */
		int firstYear;
		int lastYear;
		/** All time, as 1.x showed it. */
		long profit;
		/** The file is damaged: 1.x's backup of it, which has to take its place first. Else null. */
		String backup;
		/** Another account here has this name now, and gets the file when it logs in. */
		boolean taken;
	}

	/** The account's 1.x file. */
	public enum V1
	{
		/** New in 2.0. */
		NONE,
		/** Not upgraded yet: it is all there is. */
		ONLY,
		/** Kept as it was at the upgrade. */
		KEPT,
		/** 2.0 keeps it packed: a 1.x client finds nothing until it is put back. */
		PACKED,
		/** The same, but a 1.x client started a new file under its name. */
		PACKED_AND_STARTED_AGAIN,
	}

	/** An automatic backup: 2.0 takes one before it replaces or removes a history. */
	@Value
	public static class Backup
	{
		Filepath file;
		/** What came after it, as in the file name: "before-restore", "before-delete"... */
		String reason;
		long at;
	}

	@Value
	public static class Deleted
	{
		String key;
		String name;
		long at;
		/** The player didn't delete it: the account that has the same history. Else null. */
		String twiceOf;
	}
}
