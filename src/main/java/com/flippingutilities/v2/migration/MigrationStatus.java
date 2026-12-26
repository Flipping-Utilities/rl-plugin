package com.flippingutilities.v2.migration;

import lombok.Value;
import lombok.With;

/** Where one account is in the 2.0 upgrade, as the UI sees it (immutable; published by the runtime). */
@Value
public class MigrationStatus
{
	public enum State
	{
		/** Waiting its turn (all accounts run one after the other in the background). */
		QUEUED,
		/** The file doesn't record its account: converted at that account's next login (numbers already known). */
		WAITING,
		/** Converting or building; {@link #progress} 0..1, or −1 while building (no estimate). */
		RUNNING,
		/** The wizard's numbers for a file not upgraded yet (upgrades run in the recommended mode without asking). */
		WIZARD,
		/** Upgraded, not reviewed: the banner offers "Looks right" or "Review…". The v1 file is frozen either way. */
		MIGRATED,
		/** The user said "Looks right" (or reviewed it). The v1 file is frozen as for every upgraded account. */
		CONFIRMED,
		/**
		 * "Review…" of an upgraded account: the wizard's numbers, recomputed from its (frozen) v1 file. Applying a mode
		 * rebuilds the account ({@code V2Runtime.rebuild}); its 2.0 trades and choices are carried over.
		 */
		REVIEW,
		/**
		 * "Couldn't finish". With {@link #open}, the account records in 2.0 from an empty journal meanwhile (the v1 file
		 * is kept; "Retry" rebuilds from it); otherwise the file waits for its account's login.
		 */
		FAILED
	}

	/** What the 1.x file holds, known once it was read (also while it waits for its account's login). */
	@Value
	public static class Found
	{
		int offers;
		/** When its first offer was, epoch ms; 0 when it has none. */
		long since;
		/** When its last one was; 0 when it has none. */
		long until;
		/** The all-time profit 1.x showed. */
		long v1AllTime;
	}

	/**
	 * The all-time profit of the account's two 1.x files together, as 1.x and as 2.0 counts it. {@link #v1AllTime} and {@link #v2AllTime}
	 * are those of the file it took over then.
	 */
	@Value
	public static class Both
	{
		long v1AllTime;
		long v2AllTime;
	}

	String accountHash;
	String displayName;
	String v1File;
	State state;
	double progress;
	/** Offers converted so far and in total (progress line). */
	long done;
	long total;
	MigrationMode mode;
	long v1AllTime;
	long v2AllTime;
	boolean large;
	boolean auto;
	long cutover;
	MigrationPreview preview;
	String error;
	String details;
	/**
	 * The account's journal is open in 2.0 (its stats come from the ledger): upgraded, being reviewed or rebuilt, or a
	 * failed upgrade that opened an empty journal.
	 */
	boolean open;
	/** Null until the file was read, and after a restart. */
	@With
	Found found;
	/** Another RuneLite client upgrades this file: this one only knows it is there ({@code State.WAITING}). */
	@With
	boolean elsewhere;
	/** The name 1.x saved the history under that this account took over, or null: it is its own. */
	@With
	String takenFrom;
	/** The account syncs and osrs.cloud has its history: the past stays counted as it was at the upgrade. */
	@With
	boolean onSite;
	/** The account syncs and isn't on osrs.cloud yet: it goes there by itself, and is {@link #onSite} then. */
	@With
	boolean goesUp;
	/** The 1.x file is damaged, and 1.x's own backup of it is read instead: when that was saved, epoch ms. 0: the file itself. */
	@With
	long backupAt;
	/** Null but for an account that took over a 1.x file besides its own ({@code V2Runtime.claim}). */
	@With
	Both both;

	public static MigrationStatus queued(String hash, String name, String file)
	{
		return new MigrationStatus(hash, name, file, State.QUEUED, 0, 0, 0, null, 0, 0, false, false, 0, null, null, null,
			false, null, false, null, false, false, 0, null);
	}

	public MigrationStatus running(double progress, long done, long total)
	{
		return new MigrationStatus(accountHash, displayName, v1File, State.RUNNING, progress, done, total, mode, v1AllTime,
			v2AllTime, large, auto, cutover, preview, null, null, open, found, elsewhere, takenFrom, onSite, goesUp, backupAt, both);
	}

	public MigrationStatus wizard(MigrationPreview p)
	{
		return new MigrationStatus(accountHash, displayName, v1File, State.WIZARD, 1, 0, 0, null, p.getV1AllTime(),
			p.getV2AllTime(), true, false, 0, p, null, null, false, found, elsewhere, takenFrom, onSite, goesUp, backupAt, both);
	}

	/** An upgraded account's review: the wizard's numbers ({@code p}); the account stays open meanwhile. */
	public MigrationStatus review(MigrationPreview p)
	{
		return new MigrationStatus(accountHash, displayName, v1File, State.REVIEW, 1, 0, 0, mode, p.getV1AllTime(),
			p.getV2AllTime(), true, auto, cutover, p, null, null, true, found, elsewhere, takenFrom, onSite, goesUp, backupAt, both);
	}

	/** The file waits for its account's login. */
	public MigrationStatus waiting()
	{
		return new MigrationStatus(accountHash, displayName, v1File, State.WAITING, 0, 0, 0, mode, v1AllTime, v2AllTime,
			large, auto, cutover, preview, null, null, false, found, elsewhere, takenFrom, onSite, goesUp, backupAt, both);
	}

	/** Same status with the account learned at login (null arguments keep what is known). */
	public MigrationStatus withIds(String hash, String name)
	{
		return new MigrationStatus(hash != null ? hash : accountHash, name != null ? name : displayName, v1File, state,
			progress, done, total, mode, v1AllTime, v2AllTime, large, auto, cutover, preview, error, details, open, found, elsewhere, takenFrom, onSite, goesUp, backupAt, both);
	}

	/** The file isn't the account's that logged in under its name. */
	public MigrationStatus ofNobody()
	{
		return new MigrationStatus(null, displayName, v1File, state,
			progress, done, total, mode, v1AllTime, v2AllTime, large, auto, cutover, preview, error, details, open, found, elsewhere, takenFrom, onSite, goesUp, backupAt, both);
	}

	/** The wizard's choice, kept while it is applied. */
	public MigrationStatus chose(MigrationMode m)
	{
		return new MigrationStatus(accountHash, displayName, v1File, state, progress, done, total, m, v1AllTime, v2AllTime,
			large, auto, cutover, preview, error, details, open, found, elsewhere, takenFrom, onSite, goesUp, backupAt, both);
	}

	public MigrationStatus failed(String error, String details)
	{
		return new MigrationStatus(accountHash, displayName, v1File, State.FAILED, 0, 0, 0, mode, v1AllTime, v2AllTime,
			large, auto, cutover, preview, error, details, open, found, elsewhere, takenFrom, onSite, goesUp, backupAt, both);
	}

	/** Same status, with the account's journal open in 2.0 or not. */
	public MigrationStatus opened(boolean isOpen)
	{
		return new MigrationStatus(accountHash, displayName, v1File, state, progress, done, total, mode, v1AllTime,
			v2AllTime, large, auto, cutover, preview, error, details, isOpen, found, elsewhere, takenFrom, onSite, goesUp, backupAt, both);
	}

	public static MigrationStatus migrated(String hash, String name, String file, boolean confirmed, MigrationMode mode,
		long v1, long v2, boolean large, boolean auto, long cutover)
	{
		return new MigrationStatus(hash, name, file, confirmed ? State.CONFIRMED : State.MIGRATED, 1, 0, 0, mode, v1, v2,
			large, auto, cutover, null, null, null, true, null, false, null, false, false, 0, null);
	}

	/** True when the account's stats come from 2.0's ledger. */
	public boolean isUpgraded()
	{
		return open || state == State.MIGRATED || state == State.CONFIRMED;
	}
}
