package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.WhereRow;

/** Where everything of 1.x is now: a row each, which goes there. */
final class WhereGuide extends Stack
{
	WhereGuide(SidebarController ctl, Nav nav)
	{
		super(1);
		Runnable trade = () -> nav.showTab(SidebarViewState.TAB_TRADE);
		row("Slots tab", "Trade, on top", trade);
		row("Flipping tab", "Trade, or search", trade);
		row("Favorites", "Trade, Starred", trade);
		row("Stats tab", "Profit", () -> nav.showTab(SidebarViewState.TAB_PROFIT));
		row("Recipe flips", "Profit, Recipes", () ->
		{
			ctl.state().setByRecipe(true);
			ctl.save();
			nav.showTab(SidebarViewState.TAB_PROFIT);
		});
		row("CSV export", "Settings, Data", nav::openAbout);
	}

	private void row(String was, String is, Runnable go)
	{
		WhereRow r = new WhereRow(was, is);
		r.onPress(go);
		add(r);
	}
}
