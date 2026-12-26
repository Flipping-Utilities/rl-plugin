package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Value;
import lombok.With;

/**
 * What the first start of 2.0 has to say: where the upgrade of each 1.x history is, and whether What's new was seen. All of
 * it comes from the upgrade's own state, so nothing here can say a history is safe that isn't.
 */
@Value
public class FirstRunState
{
	/** Nothing is known (2.0 isn't running yet): shows nothing. */
	public static final FirstRunState NONE = new FirstRunState(false, false, Collections.emptyList(), Collections.emptyList(), null, Collections.emptyList());

	/** The accounts were looked up: without a 1.x history in either list, this is somebody new. */
	boolean known;
	/** What's new wasn't dismissed yet. */
	boolean whatsNew;
	/** The 1.x histories of the accounts in view. */
	List<Upgrade> mine;
	/** Those of the other accounts that wait for a login. */
	List<Upgrade> waiting;
	/** What goes to osrs.cloud now, null when nothing does. */
	Sends sends;
	/** What the user should know about storage (another client writes, saving fails, deletions wait); never null. */
	@With
	List<Notice> notices;

	/** Everything that has a 1.x history here is one this profile knew in 1.x. */
	public boolean isNewUser()
	{
		return known && mine.isEmpty() && waiting.isEmpty();
	}

	/** The upgrade of one account's 1.x file. */
	@Value
	@Builder(toBuilder = true)
	public static class Upgrade
	{
		public enum State
		{
			/** The file is there; it is read into 2.0 when its account logs in (1.x never wrote whose it is). */
			WAITING,
			LOADING,
			LOADED,
			/** It couldn't be read; the file is untouched. */
			FAILED
		}

		State state;
		String accountId;
		String displayName;
		/** The account's earlier name, when its history was saved under that; else null. */
		String oldName;
		/** What the file holds; 0 while unknown. */
		int offers;
		int sinceYear;
		/** The all-time profit 1.x showed, and what 2.0 counted when it was loaded. */
		long v1AllTime;
		long v2AllTime;
		/** The past counts as 1.x showed it (the 2.0 rules made too big a difference). */
		boolean kept;
		/** The 1.x file is damaged and 1.x's backup of it was read: when that was saved ("12 Mar 2026"), or null. */
		String backupOf;
		/** The user saw the figures ("Got it"). */
		boolean confirmed;
		/** Loading: 0..1, or -1 when unknown. */
		double progress;
		/** Loading: every offer is in, the totals are being made (on a big history that takes longer than reading it). */
		boolean addingUp;
		String error;
		/** Text for "Copy details" (failure only). */
		String details;

		/** The upgrade stopped because nothing more fits on the disk. */
		public boolean isDiskFull()
		{
			String e = error == null ? "" : error.toLowerCase(java.util.Locale.ROOT);
			return e.contains("no space left") || e.contains("not enough space");
		}
	}

	/** What the user agreed to send to osrs.cloud. */
	@Value
	public static class Sends
	{
		boolean trades;
		boolean offers;
	}

	/** A storage notice (review B1, M2/M3, M5), shown until it clears. */
	@Value
	public static class Notice
	{
		public enum Kind
		{
			/** Another RuneLite client plays this account; this one's trades wait (on disk too) until it lets go. */
			OTHER_CLIENT,
			/** Saving failed: kept in memory and retried ({@code count} failures in a row). */
			SAVE_FAILING,
			/** {@code count} trades were removed from the 1.x file outside 2.0: "Keep them", or "Review..." trade by trade. */
			DELETIONS_PENDING,
			/** A newer plugin version (another client on the profile) wrote the account: shown only; its trades wait for it. */
			NEWER_VERSION,
			/**
			 * Once: a 1.x client saved the account's 1.x file and 2.0 imported it ({@code detail}: the file). Offers to
			 * write 2.0's trades into the file (the user may be going back to 1.x), or dismiss.
			 */
			ONE_X_SAVED,
			/** A 1.x client that was open when the 1.x file was restored saved its shorter copy over it. "Restore it again". */
			ONE_X_FILE_SHRANK,
			/** {@code count} of the user's choices have no effect on the history made anew ("Apply" in the review). Dismiss. */
			CHOICES_LOST,
			/** A review or a rebuild the player asked for couldn't be done; {@code detail} is why. Dismiss. */
			NOT_CALCULATED,
			/** Another account, {@code detail}, has the history 1.x saved under this one's name. Until it is taken out of that one. */
			HISTORY_ELSEWHERE
		}

		Kind kind;
		String accountId;
		String displayName;
		long count;
		/** SAVE_FAILING: the error; DELETIONS_PENDING and the 1.x ones: the file name. */
		String detail;
	}
}
