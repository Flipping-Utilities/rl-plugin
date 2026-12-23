package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.WhereRow;
import com.flippingutilities.v2.ui.components.WrapText;
import javax.swing.border.EmptyBorder;

/** Where everything of 1.x is now: a row each, which goes there. */
final class WhereGuide extends Stack
{
	/** Its login sent the offers to the bot: for its Discord messages, and for the slots page of the old site. */
	static final String FLOPPER = "The Flopper bot login and its messages are gone. Sign in to osrs.cloud instead. Alerts are in In-game options.";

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
		row("CSV export", "Settings, Data", nav::openData);
		Stack gone = new Stack(0).with(WrapText.small(FLOPPER, Theme.DETAIL));
		gone.setBorder(new EmptyBorder(4, 0, 0, 0));
		add(gone);
	}

	private void row(String was, String is, Runnable go)
	{
		WhereRow r = new WhereRow(was, is);
		r.onPress(go);
		add(r);
	}
}
