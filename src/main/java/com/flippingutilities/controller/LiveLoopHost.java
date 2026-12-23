package com.flippingutilities.controller;

import com.flippingutilities.ui.widgets.SlotStateDrawer;
import com.flippingutilities.utilities.WikiDataSource;
import com.flippingutilities.v2.ingame.LiveLoop;
import com.flippingutilities.v2.ingame.LiveOptions;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.settings.ProfileOptions;


/** What the 2.0 live loop sees of the plugin: the GE tracker, the options and the slot widgets. */
class LiveLoopHost implements LiveLoop.Host
{
	private final FlippingPlugin plugin;

	LiveLoopHost(FlippingPlugin plugin)
	{
		this.plugin = plugin;
	}

	@Override
	public GeOfferTracker tracker()
	{
		V2Integration v2 = plugin.v2();
		return v2 == null ? null : v2.recorder().tracker();
	}

	@Override
	public LiveOptions options()
	{
		// also set with LiveLoop.setOptions when they load; before that, none
		ProfileOptions p = plugin.getProfileOptions();
		return p == null ? LiveOptions.NONE : p;
	}

	@Override
	public WikiDataSource wikiSource()
	{
		return plugin.getCurrentWikiDataSource();
	}

	@Override
	public boolean pricesWanted()
	{
		return plugin.pricesWanted();
	}

	@Override
	public String game()
	{
		return plugin.currentGame();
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
