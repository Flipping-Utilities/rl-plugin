package com.flippingutilities.v2.ui.model;

import com.flippingutilities.v2.model.WriteoffMode;
import java.time.LocalDate;

/**
 * Edits the sidebar can make. Each one is a decision (W2 writes a decision record), returns a toast message and an
 * undo, and never deletes anything. Seam for the W2 preview/apply API.
 * <p>
 * Threading: called on the sidebar worker thread; implementations post to the ledger thread and wait for the
 * result. Unsupported actions are hidden ({@link #supports}), never shown disabled without a reason.
 */
public interface SidebarActions
{
	enum Kind
	{
		RESET_SESSION,
		HIDE_HISTORY,
		STAR,
		MOVE,
		MARK_GONE,
		RESOLVE,
		SWAP
	}

	boolean supports(Kind kind);

	ActionResult resetSession(AccountScope scope);

	/** A view filter: profit and lists ignore everything before {@code day}; null shows everything again. */
	ActionResult hideHistoryBefore(AccountScope scope, LocalDate day);

	ActionResult setStarred(AccountScope scope, int itemId, String itemName, boolean starred);

	/** Whether the item is starred on an account of the scope. */
	boolean starred(AccountScope scope, int itemId);

	ChangePreview previewMove(AccountScope scope, String holdingKey, MoveTarget target, long qty);

	/** @param future "future whips too": a standing rule for later buys of the item */
	ActionResult move(AccountScope scope, String holdingKey, MoveTarget target, long qty, boolean future);

	/** Mark as gone asks each time: count as a loss, or just close it (no profit change). */
	ActionResult markGone(AccountScope scope, String holdingKey, long qty, WriteoffMode mode);

	/** Accept the best guess of an Unresolved row (its check mark). */
	ActionResult acceptGuess(AccountScope scope, String suggestionKey);

	/** "Leave unresolved" from the list (its cross): out of profit, won't ask again. */
	ActionResult dismiss(AccountScope scope, String suggestionKey);

	ActionResult acceptAllSure(AccountScope scope);

	/**
	 * @param input  what the user typed for choices that need it ("Enter what it cost…": a gp amount such as "1.4b";
	 *               "From another account…": an account name), else null
	 * @param always "Always do this…": also a rule for future trades
	 */
	ActionResult applyChoice(AccountScope scope, String suggestionKey, String choiceId, String input, boolean always);

	/** {@link #applyChoice} where "Always do this…" may also change past sales ({@code alsoPast}; default future only). */
	default ActionResult applyChoice(AccountScope scope, String suggestionKey, String choiceId, String input, boolean always,
		boolean alsoPast)
	{
		return applyChoice(scope, suggestionKey, choiceId, input, always);
	}

	/** One bulk answer for a group of the pre-2.0 backlog ({@link OlderGroup}). */
	default ActionResult answerOlder(AccountScope scope, String groupKey, String answerId)
	{
		return ActionResult.failed("Not available yet");
	}

	/** Undo an answer listed in "Resolved this month". */
	default ActionResult undoResolved(AccountScope scope, String resolvedKey)
	{
		return ActionResult.failed("Not available yet");
	}

	/** Null when the sale can't change pairing. */
	SwapPreview previewSwap(AccountScope scope, int itemId, String historyKey);

	ActionResult applySwap(AccountScope scope, int itemId, String historyKey, int laterBuyIndex);
}
