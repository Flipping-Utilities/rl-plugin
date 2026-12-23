package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.TradeChoice;
import java.util.List;

/**
 * "Delete a trade…" on a row of an item's list: which of its trades (or, for a recipe, that it was one at all). A deleted
 * trade stays in the list, where it can be brought back.
 */
public class TakeBackScreen extends ChoiceScreen
{
	public TakeBackScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav, "takeBack", "Delete a trade", "You can bring a deleted trade back from the item's list.", "Nothing here can be deleted any more.");
	}

	@Override
	List<TradeChoice> choices(int itemId, String historyKey)
	{
		return ctl.sources().getActions().tradesOf(ctl.scope(), itemId, historyKey);
	}

	@Override
	ChangePreview preview(int itemId, String choice)
	{
		return ctl.sources().getActions().previewTakeBack(itemId, choice);
	}

	@Override
	ActionResult apply(int itemId, String choice)
	{
		return ctl.sources().getActions().takeBack(itemId, choice);
	}

	@Override
	String impossible()
	{
		return "This can't be deleted any more.";
	}
}
