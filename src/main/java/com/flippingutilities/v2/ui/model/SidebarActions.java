package com.flippingutilities.v2.ui.model;

import com.flippingutilities.v2.model.WriteoffMode;
import java.time.LocalDate;
import java.util.Collections;
import java.util.List;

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
		SWAP,
		/** Delete a trade, bring it back, undo a recipe. */
		EDIT_TRADES
	}

	boolean supports(Kind kind);

	ActionResult resetSession(AccountScope scope);

	/** A view filter: profit and lists ignore everything before {@code day}; null shows everything again. */
	ActionResult hideHistoryBefore(AccountScope scope, LocalDate day);

	ActionResult setStarred(AccountScope scope, int itemId, String itemName, boolean starred);

	/** Whether the item is starred on an account of the scope. */
	boolean starred(AccountScope scope, int itemId);

	/** What typing in the GE search lists the starred item (its first account's), or null when it isn't starred. */
	default String searchCode(AccountScope scope, int itemId)
	{
		return null;
	}

	/** Changes that code on every account of the scope that starred the item. */
	default ActionResult setSearchCode(AccountScope scope, int itemId, String itemName, String code)
	{
		return ActionResult.failed("Not available yet");
	}

	/** What a history row is made of that can be taken back; empty when nothing can (any more). */
	default List<TradeChoice> tradesOf(AccountScope scope, int itemId, String historyKey)
	{
		return Collections.emptyList();
	}

	/** What {@link #takeBack} changes, or null when it can't be done any more. */
	default ChangePreview previewTakeBack(int itemId, String choiceKey)
	{
		return null;
	}

	/** Deletes the trade (it counts nowhere, and stays in the item's history as deleted), or undoes the recipe. */
	default ActionResult takeBack(int itemId, String choiceKey)
	{
		return ActionResult.failed("Not available yet");
	}

	/** @param historyKey a {@link HistoryKind#DELETED} row */
	default ActionResult bringBack(int itemId, String historyKey)
	{
		return ActionResult.failed("Not available yet");
	}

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

	/** What pairing a sale the other way gives; null when it can't change. */
	SwapPreview previewSwap(AccountScope scope, int itemId, String historyKey);

	ActionResult applySwap(AccountScope scope, int itemId, String historyKey);

	/** The recipes a sale can be counted as made with. */
	default List<TradeChoice> recipesOf(AccountScope scope, int itemId, String historyKey)
	{
		return Collections.emptyList();
	}

	/** What {@link #makeFrom} changes; null when none of the parts was bought before the sale. */
	default ChangePreview previewMakeFrom(int itemId, String choiceKey)
	{
		return null;
	}

	/** Counts the sale as made from the recipe's parts, at what they cost. */
	default ActionResult makeFrom(int itemId, String choiceKey)
	{
		return ActionResult.failed("Not available yet");
	}
}
