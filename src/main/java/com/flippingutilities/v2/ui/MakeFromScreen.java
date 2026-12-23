package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.TradeChoice;
import java.util.List;

/** "Made from parts…" on a sale: counts it as made with one of the item's recipes, at what the parts cost. */
public class MakeFromScreen extends ChoiceScreen
{
	public MakeFromScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav, "makeFrom", "Made from parts", "Uses parts you bought before this sale.", "This sale can't be counted as made any more.");
	}

	@Override
	List<TradeChoice> choices(int itemId, String historyKey)
	{
		return ctl.sources().getActions().recipesOf(ctl.scope(), itemId, historyKey);
	}

	@Override
	ChangePreview preview(int itemId, String choice)
	{
		return ctl.sources().getActions().previewMakeFrom(itemId, choice);
	}

	@Override
	ActionResult apply(int itemId, String choice)
	{
		return ctl.sources().getActions().makeFrom(itemId, choice);
	}

	@Override
	String impossible()
	{
		return "You hadn't bought any of the parts before this sale.";
	}
}
