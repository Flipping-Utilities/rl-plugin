package com.flippingutilities.v2.migration;

import lombok.Value;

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
		/** Large history: the preview is ready, waiting for the user's choice. Stats stay on v1. */
		WIZARD,
		/** Upgraded, not confirmed: the v1 file keeps being written (wizard path included). */
		MIGRATED,
		/** Confirmed ("Looks right"): the v1 file is no longer written. */
		CONFIRMED,
		/** "Couldn't finish": stats stay on v1, nothing is lost. */
		FAILED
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

	public static MigrationStatus queued(String hash, String name, String file)
	{
		return new MigrationStatus(hash, name, file, State.QUEUED, 0, 0, 0, null, 0, 0, false, false, 0, null, null, null);
	}

	public MigrationStatus running(double progress, long done, long total)
	{
		return new MigrationStatus(accountHash, displayName, v1File, State.RUNNING, progress, done, total, mode, v1AllTime,
			v2AllTime, large, auto, cutover, preview, null, null);
	}

	public MigrationStatus wizard(MigrationPreview p)
	{
		return new MigrationStatus(accountHash, displayName, v1File, State.WIZARD, 1, 0, 0, null, p.getV1AllTime(),
			p.getV2AllTime(), true, false, 0, p, null, null);
	}

	/** The file waits for its account's login. */
	public MigrationStatus waiting()
	{
		return new MigrationStatus(accountHash, displayName, v1File, State.WAITING, 0, 0, 0, mode, v1AllTime, v2AllTime,
			large, auto, cutover, preview, null, null);
	}

	/** Same status with the account learned at login (null arguments keep what is known). */
	public MigrationStatus withIds(String hash, String name)
	{
		return new MigrationStatus(hash != null ? hash : accountHash, name != null ? name : displayName, v1File, state,
			progress, done, total, mode, v1AllTime, v2AllTime, large, auto, cutover, preview, error, details);
	}

	/** The wizard's choice, kept while it is applied. */
	public MigrationStatus chose(MigrationMode m)
	{
		return new MigrationStatus(accountHash, displayName, v1File, state, progress, done, total, m, v1AllTime, v2AllTime,
			large, auto, cutover, preview, error, details);
	}

	public MigrationStatus failed(String error, String details)
	{
		return new MigrationStatus(accountHash, displayName, v1File, State.FAILED, 0, 0, 0, mode, v1AllTime, v2AllTime,
			large, auto, cutover, preview, error, details);
	}

	public static MigrationStatus migrated(String hash, String name, String file, boolean confirmed, MigrationMode mode,
		long v1, long v2, boolean large, boolean auto, long cutover)
	{
		return new MigrationStatus(hash, name, file, confirmed ? State.CONFIRMED : State.MIGRATED, 1, 0, 0, mode, v1, v2,
			large, auto, cutover, null, null, null);
	}

	public boolean isUpgraded()
	{
		return state == State.MIGRATED || state == State.CONFIRMED;
	}
}
