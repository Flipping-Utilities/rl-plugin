package com.flippingutilities.controller;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.Option;
import com.flippingutilities.model.PartialOffer;
import com.flippingutilities.ui.offereditor.OfferEditorContainerPanel;
import com.flippingutilities.ui.widgets.SlotStateDrawer;
import com.flippingutilities.utilities.WikiDataSource;
import com.flippingutilities.v2.ingame.LiveLoop;
import com.flippingutilities.v2.settings.LiveOptions;
import com.flippingutilities.v2.settings.ProfileOptions;

import javax.swing.SwingUtilities;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** What the 2.0 live loop sees of the plugin: a thin view over its v1 data and panels. */
class LiveLoopHost implements LiveLoop.Host
{
	private final FlippingPlugin plugin;

	LiveLoopHost(FlippingPlugin plugin)
	{
		this.plugin = plugin;
	}

	@Override
	public String loggedInAccount()
	{
		return plugin.getCurrentlyLoggedInAccount();
	}

	@Override
	public Map<String, AccountData> accounts()
	{
		DataHandler data = plugin.getDataHandler();
		return data == null ? Collections.emptyMap() : data.accountsForSync();
	}

	@Override
	public Function<Integer, Map<String, PartialOffer>> partialsFor(AccountData account)
	{
		if (account.getRecipeFlipGroups() == null || account.getRecipeFlipGroups().isEmpty())
		{
			return itemId -> Collections.emptyMap();
		}
		return itemId -> plugin.getRecipeHandler().getOfferIdToPartialOffer(account.getRecipeFlipGroups(), itemId);
	}

	@Override
	public List<Option> options()
	{
		return liveOptions().options();
	}

	/** The profile options (2.0's owner of accountwide.json), or none before they are loaded. */
	private LiveOptions liveOptions()
	{
		ProfileOptions p = plugin.getProfileOptions();
		return p == null ? LiveOptions.NONE : p;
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

	@Override
	public String takeInstaMigrationNotice()
	{
		return liveOptions().takeInstaMigrationNotice();
	}
}
