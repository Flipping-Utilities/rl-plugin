package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;

/**
 * Unresolved sales and their suggestions. Seam for W4 (detectors stream suggestions with stable keys, a best guess,
 * its gp effect and a confidence). Until W4 lands the sidebar uses a stub.
 * <p>
 * Threading: called on the sidebar worker thread. {@link #preview} runs on a copy of the ledger (W2 preview API).
 */
public interface UnresolvedSource
{
	UnresolvedSnapshot unresolved(AccountScope scope);

	/** Null when the key is gone (resolved meanwhile). */
	UnresolvedDetail detail(AccountScope scope, String key);

	/** Profit of {@code period} and the Unresolved total before/after applying a choice. */
	ChangePreview preview(AccountScope scope, String key, String choiceId, Period period, long nowMs);

	/** The pre-2.0 backlog, grouped for bulk answers. */
	default OlderSnapshot older(AccountScope scope)
	{
		return OlderSnapshot.EMPTY;
	}

	/** Answers given this month, newest first (each can be undone). */
	default List<ResolvedRow> resolved(AccountScope scope)
	{
		return Collections.emptyList();
	}

	/** What "Always do this…" would add for a choice, or null when the choice can't become a rule. */
	default RuleSummary rule(AccountScope scope, String key, String choiceId)
	{
		return null;
	}

	/** The Unresolved view was opened: the "new" badge counts from now. */
	default void markSeen(AccountScope scope)
	{
	}

	UnresolvedSource NONE = new UnresolvedSource()
	{
		@Override
		public UnresolvedSnapshot unresolved(AccountScope scope)
		{
			return UnresolvedSnapshot.EMPTY;
		}

		@Override
		public UnresolvedDetail detail(AccountScope scope, String key)
		{
			return null;
		}

		@Override
		public ChangePreview preview(AccountScope scope, String key, String choiceId, Period period, long nowMs)
		{
			return ChangePreview.NONE;
		}
	};
}
