package com.flippingutilities.controller;

import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.HoldingsSnapshot;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.model.OlderSnapshot;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import com.flippingutilities.v2.ui.model.ResolvedRow;
import com.flippingutilities.v2.ui.model.RuleSummary;
import com.flippingutilities.v2.ui.model.SearchHit;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.SwapPreview;
import com.flippingutilities.v2.ui.model.TradeChoice;
import com.flippingutilities.v2.ui.model.UnresolvedDetail;
import com.flippingutilities.v2.ui.model.UnresolvedGroup;
import com.flippingutilities.v2.ui.model.UnresolvedSnapshot;
import com.flippingutilities.v2.ui.model.UnresolvedSource;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Supplier;

/**
 * Implementations of the sidebar interfaces that forward every call to whatever {@code current} returns at that
 * moment. The sidebar's sources are built once, while what backs them (2.0's runtime and its Unresolved service)
 * starts and stops with the history folder. Written out by hand (no reflection proxies: Plugin
 * Hub review, review M30); DelegatesTest checks that each method is forwarded, those with a default too.
 */
final class Delegates
{
	private Delegates()
	{
	}

	static LedgerSource ledger(Supplier<? extends LedgerSource> current)
	{
		return new LedgerSource()
		{
			@Override
			public List<AccountRef> accounts()
			{
				return current.get().accounts();
			}

			@Override
			public long sessionStartMs(AccountScope scope)
			{
				return current.get().sessionStartMs(scope);
			}

			@Override
			public ProfitSnapshot profit(AccountScope scope, Period period, long nowMs)
			{
				return current.get().profit(scope, period, nowMs);
			}

			@Override
			public HoldingsSnapshot holdings(AccountScope scope, long nowMs)
			{
				return current.get().holdings(scope, nowMs);
			}

			@Override
			public ItemPageSnapshot item(AccountScope scope, int itemId, ItemQuery query, long nowMs)
			{
				return current.get().item(scope, itemId, query, nowMs);
			}

			@Override
			public List<SearchHit> traded(AccountScope scope)
			{
				return current.get().traded(scope);
			}

			@Override
			public String toString()
			{
				return "Delegates.ledger";
			}
		};
	}

	static SidebarActions actions(Supplier<? extends SidebarActions> current)
	{
		return new SidebarActions()
		{
			@Override
			public boolean supports(Kind kind)
			{
				return current.get().supports(kind);
			}

			@Override
			public ActionResult resetSession(AccountScope scope)
			{
				return current.get().resetSession(scope);
			}

			@Override
			public ActionResult hideHistoryBefore(AccountScope scope, LocalDate day)
			{
				return current.get().hideHistoryBefore(scope, day);
			}

			@Override
			public boolean starred(AccountScope scope, int itemId)
			{
				return current.get().starred(scope, itemId);
			}

			@Override
			public ActionResult setStarred(AccountScope scope, int itemId, String itemName, boolean starred)
			{
				return current.get().setStarred(scope, itemId, itemName, starred);
			}

			@Override
			public ActionResult move(AccountScope scope, String holdingKey, MoveTarget target, long qty, boolean future)
			{
				return current.get().move(scope, holdingKey, target, qty, future);
			}

			@Override
			public ActionResult markGone(AccountScope scope, String holdingKey, long qty, WriteoffMode mode)
			{
				return current.get().markGone(scope, holdingKey, qty, mode);
			}

			@Override
			public ActionResult acceptGuess(AccountScope scope, String suggestionKey)
			{
				return current.get().acceptGuess(scope, suggestionKey);
			}

			@Override
			public ActionResult dismiss(AccountScope scope, String suggestionKey)
			{
				return current.get().dismiss(scope, suggestionKey);
			}

			@Override
			public ActionResult acceptAllSure(AccountScope scope)
			{
				return current.get().acceptAllSure(scope);
			}

			@Override
			public ActionResult applyChoice(AccountScope scope, String suggestionKey, String choiceId, String input, boolean always)
			{
				return current.get().applyChoice(scope, suggestionKey, choiceId, input, always);
			}

			@Override
			public ActionResult applyChoice(AccountScope scope, String suggestionKey, String choiceId, String input, boolean always,
				boolean alsoPast)
			{
				return current.get().applyChoice(scope, suggestionKey, choiceId, input, always, alsoPast);
			}

			@Override
			public ActionResult answerGroup(AccountScope scope, String groupKey, String answerId)
			{
				return current.get().answerGroup(scope, groupKey, answerId);
			}

			@Override
			public ActionResult undoResolved(AccountScope scope, String resolvedKey)
			{
				return current.get().undoResolved(scope, resolvedKey);
			}

			@Override
			public SwapPreview previewSwap(AccountScope scope, int itemId, String historyKey)
			{
				return current.get().previewSwap(scope, itemId, historyKey);
			}

			@Override
			public ActionResult applySwap(AccountScope scope, int itemId, String historyKey)
			{
				return current.get().applySwap(scope, itemId, historyKey);
			}

			@Override
			public String searchCode(AccountScope scope, int itemId)
			{
				return current.get().searchCode(scope, itemId);
			}

			@Override
			public ActionResult setSearchCode(AccountScope scope, int itemId, String itemName, String code)
			{
				return current.get().setSearchCode(scope, itemId, itemName, code);
			}

			@Override
			public List<TradeChoice> tradesOf(AccountScope scope, int itemId, String historyKey)
			{
				return current.get().tradesOf(scope, itemId, historyKey);
			}

			@Override
			public ChangePreview previewTakeBack(int itemId, String choiceKey)
			{
				return current.get().previewTakeBack(itemId, choiceKey);
			}

			@Override
			public ActionResult takeBack(int itemId, String choiceKey)
			{
				return current.get().takeBack(itemId, choiceKey);
			}

			@Override
			public ActionResult bringBack(int itemId, String historyKey)
			{
				return current.get().bringBack(itemId, historyKey);
			}

			@Override
			public List<TradeChoice> recipesOf(AccountScope scope, int itemId, String historyKey)
			{
				return current.get().recipesOf(scope, itemId, historyKey);
			}

			@Override
			public ChangePreview previewMakeFrom(int itemId, String choiceKey)
			{
				return current.get().previewMakeFrom(itemId, choiceKey);
			}

			@Override
			public ActionResult makeFrom(int itemId, String choiceKey)
			{
				return current.get().makeFrom(itemId, choiceKey);
			}

			@Override
			public String toString()
			{
				return "Delegates.actions";
			}
		};
	}

	static UnresolvedSource unresolved(Supplier<? extends UnresolvedSource> current)
	{
		return new UnresolvedSource()
		{
			@Override
			public UnresolvedSnapshot unresolved(AccountScope scope)
			{
				return current.get().unresolved(scope);
			}

			@Override
			public UnresolvedDetail detail(AccountScope scope, String key)
			{
				return current.get().detail(scope, key);
			}

			@Override
			public ChangePreview preview(AccountScope scope, String key, String choiceId, String input)
			{
				return current.get().preview(scope, key, choiceId, input);
			}

			@Override
			public UnresolvedGroup group(AccountScope scope, String groupKey)
			{
				return current.get().group(scope, groupKey);
			}

			@Override
			public ChangePreview previewGroup(AccountScope scope, String groupKey, String answerId)
			{
				return current.get().previewGroup(scope, groupKey, answerId);
			}

			@Override
			public OlderSnapshot older(AccountScope scope)
			{
				return current.get().older(scope);
			}

			@Override
			public List<ResolvedRow> resolved(AccountScope scope)
			{
				return current.get().resolved(scope);
			}

			@Override
			public RuleSummary rule(AccountScope scope, String key, String choiceId)
			{
				return current.get().rule(scope, key, choiceId);
			}

			@Override
			public void markSeen(AccountScope scope)
			{
				current.get().markSeen(scope);
			}

			@Override
			public String toString()
			{
				return "Delegates.unresolved";
			}
		};
	}
}
