package com.flippingutilities.controller;

import com.flippingutilities.model.Option;
import com.flippingutilities.ui.offereditor.OfferEditorContainerPanel;
import com.flippingutilities.ui.widgets.SlotStateDrawer;
import com.flippingutilities.utilities.WikiDataSource;
import com.flippingutilities.v2.ingame.LiveLoop;
import com.flippingutilities.v2.ingame.LiveOptions;
import com.flippingutilities.v2.live.GeOfferTracker;

import javax.swing.SwingUtilities;

/** What the 2.0 live loop sees of the plugin: the GE tracker, the options and a few panels. */
class LiveLoopHost implements LiveLoop.Host
{
	private final FlippingPlugin plugin;
	/** The default offer-setup options (the account-wide file); {@link LiveLoop#setOptions} replaces them. */
	private final LiveOptions options;

	LiveLoopHost(FlippingPlugin plugin)
	{
		this.plugin = plugin;
		this.options = new AccountWideLiveOptions(plugin);
	}

	@Override
	public GeOfferTracker tracker()
	{
		V2Integration v2 = plugin.v2();
		return v2 == null ? null : v2.tracker();
	}

	@Override
	public LiveOptions options()
	{
		return options;
	}

	@Override
	public void onOptionUsed(Option option)
	{
		SwingUtilities.invokeLater(() -> {
			OfferEditorContainerPanel editor = plugin.getFlippingPanel() == null ? null : plugin.getFlippingPanel().getOfferEditorContainerPanel();
			if (editor != null)
			{
				editor.highlightPressedOption(option);
			}
		});
	}

	@Override
	public WikiDataSource wikiSource()
	{
		return plugin.getCurrentWikiDataSource();
	}

	@Override
	public String game()
	{
		return plugin.currentGame();
	}

	@Override
	public int highlightedItemId()
	{
		return plugin.highlightedItemId();
	}

	@Override
	public void refreshSlotSprites()
	{
		SlotStateDrawer drawer = plugin.getSlotStateDrawer();
		if (drawer != null)
		{
			drawer.refreshSlotVisuals();
		}
	}

	@Override
	public boolean quickLookHovered()
	{
		SlotStateDrawer drawer = plugin.getSlotStateDrawer();
		return drawer != null && drawer.isQuickLookHovered();
	}
}
