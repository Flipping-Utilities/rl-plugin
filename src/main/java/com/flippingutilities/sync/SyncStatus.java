package com.flippingutilities.sync;

import lombok.Getter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Outcome of the last sync pass, shown in the login panel.
 */
@Getter
public final class SyncStatus
{
	private final long at;
	private final boolean ok;
	private final String error;
	private final int pushed;
	private final int pulled;
	private final int rejected;
	private final List<String> blockedAccounts;
	private final long lastSuccessAt;

	private SyncStatus(long at, boolean ok, String error, int pushed, int pulled, int rejected, List<String> blocked, long lastSuccessAt)
	{
		this.at = at;
		this.ok = ok;
		this.error = error;
		this.pushed = pushed;
		this.pulled = pulled;
		this.rejected = rejected;
		this.blockedAccounts = Collections.unmodifiableList(blocked);
		this.lastSuccessAt = lastSuccessAt;
	}

	public static SyncStatus idle()
	{
		return new SyncStatus(0, false, null, 0, 0, 0, new ArrayList<>(), 0);
	}

	static final class Builder
	{
		private final long at;
		private final long previousSuccessAt;
		private int pushed;
		private int pulled;
		private int rejected;
		private final List<String> blocked = new ArrayList<>();

		Builder(long at, long previousSuccessAt)
		{
			this.at = at;
			this.previousSuccessAt = previousSuccessAt;
		}

		void pushed(int n)
		{
			pushed += n;
		}

		void pulled(int n)
		{
			pulled += n;
		}

		void rejected(int n)
		{
			rejected += n;
		}

		void blocked(String rsn)
		{
			blocked.add(rsn);
		}

		SyncStatus success()
		{
			return new SyncStatus(at, true, null, pushed, pulled, rejected, blocked, at);
		}

		SyncStatus failure(String error)
		{
			return new SyncStatus(at, false, error, pushed, pulled, rejected, blocked, previousSuccessAt);
		}
	}
}
