/*
 * Copyright (c) 2020, Belieal <https://github.com/Belieal>
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package com.flippingutilities.ui.flipping;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.ui.offereditor.OfferEditorContainerPanel;
import com.flippingutilities.ui.uiutilities.Icons;
import com.flippingutilities.ui.uiutilities.Paginator;
import com.flippingutilities.ui.uiutilities.IconButtons;
import com.flippingutilities.ui.uiutilities.UIUtilities;
import com.flippingutilities.utilities.Constants;
import com.flippingutilities.utilities.WikiRequestWrapper;
import com.google.common.base.Strings;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.game.ItemManager;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.components.IconTextField;
import net.runelite.client.ui.components.PluginErrorPanel;
import net.runelite.http.api.item.ItemPrice;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.time.Instant;
import java.util.*;
import java.util.List;
import java.util.stream.Collectors;

@Slf4j
public class FlippingPanel extends JPanel
{
	@Getter
	private static final String WELCOME_PANEL = "WELCOME_PANEL";
	private static final String ITEMS_PANEL = "ITEMS_PANEL";

	private final FlippingPlugin plugin;
	private final ItemManager itemManager;

	public final CardLayout cardLayout = new CardLayout();

	private final JPanel flippingItemsPanel = new JPanel();
	public final JPanel flippingItemContainer = new JPanel(cardLayout);

	//Keeps track of all items currently displayed on the panel. Only read or changed on the EDT.
	private ArrayList<FlippingItemPanel> activePanels = new ArrayList<>();

	//Only read or changed on the EDT (highlightItem/dehighlightItem hop there first).
	@Getter
	@Setter
	private boolean itemHighlighted = false;

	@Getter
	private Paginator paginator;

	//written on the edt by rebuild, read by GameUiChangesHandler on the client thread
	@Getter
	private volatile OfferEditorContainerPanel offerEditorContainerPanel;
	private IconTextField searchBar;

	private boolean currentlySearching;
	private boolean favoriteSelected;

	public FlippingPanel(final FlippingPlugin plugin)
	{
		super(false);

		this.plugin = plugin;
		this.itemManager = plugin.getItemManager();


		setLayout(new BorderLayout());
		setBackground(ColorScheme.DARK_GRAY_COLOR);

		//Holds all the item panels
		flippingItemsPanel.setLayout(new BoxLayout(flippingItemsPanel, BoxLayout.Y_AXIS));
		flippingItemsPanel.setBorder((new EmptyBorder(0, 8, 0, 7)));
		flippingItemsPanel.setBackground(ColorScheme.DARK_GRAY_COLOR);

		JPanel wrapper = new JPanel(new BorderLayout());
		wrapper.setBackground(ColorScheme.DARK_GRAY_COLOR);
		wrapper.add(flippingItemsPanel, BorderLayout.NORTH);

		JScrollPane scrollPane = new JScrollPane(wrapper);
		scrollPane.setBackground(ColorScheme.DARK_GRAY_COLOR);

		//Contains a greeting message when the items panel is empty.
		JPanel welcomeWrapper = new JPanel(new BorderLayout());
		welcomeWrapper.setBackground(ColorScheme.DARK_GRAY_COLOR);
		PluginErrorPanel welcomePanel = new PluginErrorPanel();
		welcomeWrapper.add(welcomePanel, BorderLayout.NORTH);

		//The welcome panel instructs the user on how to use the plugin
		//Shown whenever there are no items on the panel
		welcomePanel.setContent("Flipping Utilities",
			"Make offers for items to show up!");

		flippingItemContainer.add(scrollPane, ITEMS_PANEL);
		flippingItemContainer.add(welcomeWrapper, WELCOME_PANEL);

		searchBar = UIUtilities.createSearchBar(plugin.getExecutor(),
				(sBar) -> plugin.getClientThread().invoke(() -> this.updateSearch(sBar, plugin.viewItemsForCurrentView())));
		searchBar.setBorder(BorderFactory.createMatteBorder(1,1,1,1, ColorScheme.DARKER_GRAY_COLOR.darker()));

		final JPanel topPanel = new JPanel(new BorderLayout());
		topPanel.setBorder(new EmptyBorder(0,8,2,10));
		topPanel.add(searchBar, BorderLayout.CENTER);
		topPanel.add(this.createFavoriteButton(), BorderLayout.EAST);

		paginator = new Paginator(() -> rebuild(plugin.viewItemsForCurrentView()));
		paginator.setBackground(ColorScheme.DARK_GRAY_COLOR);
		paginator.setBorder(new MatteBorder(1,0,0,2, ColorScheme.DARK_GRAY_COLOR.darker()));
		paginator.setPageSize(10);

		//To switch between greeting and items panels
		cardLayout.show(flippingItemContainer, WELCOME_PANEL);
		add(topPanel, BorderLayout.NORTH);
		add(flippingItemContainer, BorderLayout.CENTER);
		add(paginator, BorderLayout.SOUTH);
		setBorder(new EmptyBorder(5,0,0,0));
	}

	/**
	 * Creates and renders the panel using the flipping items in the listed parameter.
	 * An item is only displayed if it contains a valid OfferInfo object in its history.
	 *
	 * @param flippingItems List of flipping items that the rebuildItemsDisplay will render.
	 */
	public void rebuild(List<FlippingItem> flippingItems)
	{
		SwingUtilities.invokeLater(() ->
		{
			activePanels.forEach(p -> p.popup.setVisible(false));
			activePanels.clear();
			flippingItemsPanel.removeAll();
			if (flippingItems == null)
			{
				cardLayout.show(flippingItemContainer, WELCOME_PANEL);
				return;
			}
			int vGap = 8;
			cardLayout.show(flippingItemContainer, ITEMS_PANEL);
			List<FlippingItem> itemsToDisplay = getItemsToDisplay(flippingItems);
			List<FlippingItem> itemsThatShouldHavePanels = itemsToDisplay.stream().filter(item -> item.getValidFlippingPanelItem()).collect(Collectors.toList());
			paginator.updateTotalPages(itemsThatShouldHavePanels.size());
			List<FlippingItem> itemsOnCurrentPage = paginator.getCurrentPageItems(itemsThatShouldHavePanels);
			List<FlippingItemPanel> newPanels = itemsOnCurrentPage.stream().map(item -> new FlippingItemPanel(plugin, itemManager.getImage(item.getItemId()), item)).collect(Collectors.toList());
			flippingItemsPanel.add(Box.createVerticalStrut(vGap));
			UIUtilities.stackPanelsVertically((List) newPanels, flippingItemsPanel, vGap);
			flippingItemsPanel.add(Box.createVerticalStrut(vGap));
			activePanels.addAll(newPanels);

			if (isItemHighlighted()) {
				offerEditorContainerPanel = new OfferEditorContainerPanel(plugin);
				offerEditorContainerPanel.selectPriceEditor();
				flippingItemsPanel.add(offerEditorContainerPanel);
				flippingItemsPanel.add(Box.createVerticalStrut(vGap));
			}

			if (activePanels.isEmpty() && !itemHighlighted)
			{
				cardLayout.show(flippingItemContainer, WELCOME_PANEL);
			}

			revalidate();
			repaint();
		});

	}

	/**
	 * Handles rebuilding the flipping panel when a new offer event comes in. There are several cases
	 * where we don't want to rebuildItemsDisplay either because it is unnecessary or visually annoying for a user.
	 * @param offerEvent the new offer that just came in
	 */
	public void onNewOfferEventRebuild(OfferEvent offerEvent) {
		//called on the client thread: the items are read there (where they change), the panel is changed on the edt
		onNewOfferEventRebuild(offerEvent.getItemId(), plugin.viewItemsForCurrentView());
	}

	private void onNewOfferEventRebuild(int itemId, List<FlippingItem> items) {
		if (!SwingUtilities.isEventDispatchThread()) {
			SwingUtilities.invokeLater(() -> onNewOfferEventRebuild(itemId, items));
			return;
		}
		boolean newOfferEventAlreadyAtTop = activePanels.size() > 0 && activePanels.get(0).getFlippingItem().getItemId() == itemId;
		if (newOfferEventAlreadyAtTop) {
			refreshPricesForFlippingItemPanel(itemId);
			return;
		}
		//it's annoying when you have searched an item up or an item is
		//highlighted and then the panel is rebuilt due to an offer coming in. This guard prevents that.
		if (!isItemHighlighted() && !currentlySearching) {
			rebuild(items);
		}
	}

	private List<FlippingItem> getItemsToDisplay(List<FlippingItem> tradeList) {
		List<FlippingItem> result = new ArrayList<>(tradeList);

		if (favoriteSelected && !isItemHighlighted()) {
			result = result.stream().filter(FlippingItem::isFavorite).collect(Collectors.toList());
		}
		result = getResultsForCurrentSearchQuery(result);
		sortByTime(result);
		return result;
	}

	private List<FlippingItem> getResultsForCurrentSearchQuery(List<FlippingItem> items) {
		String lookup = searchBar.getText().toLowerCase();
		if (!currentlySearching || Strings.isNullOrEmpty(lookup)) {
			return items;
		}
		Map<Integer, FlippingItem> currentFlippingItems = items.stream().collect(Collectors.toMap(f -> f.getItemId(), f -> f));
		List<FlippingItem> matchesInHistory = new ArrayList<>();
		List<FlippingItem> matchesNotInHistory = new ArrayList<>();
		for (ItemPrice itemInfo:  itemManager.search(lookup)) {
			if (currentFlippingItems.containsKey(itemInfo.getId())) {
				FlippingItem flippingItem = currentFlippingItems.get(itemInfo.getId());
				flippingItem.setValidFlippingPanelItem(true);
				matchesInHistory.add(flippingItem);
			}
			else {
				FlippingItem dummyFlippingItem = new FlippingItem(itemInfo.getId(), itemInfo.getName(), 0, Constants.DUMMY_ITEM);
				dummyFlippingItem.setValidFlippingPanelItem(true);
				matchesNotInHistory.add(dummyFlippingItem);
			}
		}

		List<FlippingItem> allMatches = new ArrayList<>();
		allMatches.addAll(matchesInHistory);
		allMatches.addAll(matchesNotInHistory);
		return allMatches;
	}

	private void sortByTime(List<FlippingItem> items) {
		items.sort((item1, item2) ->
		{
			if (item1 == null || item2 == null)
			{
				return -1;
			}
			if (item1.getLatestActivityTime() == null || item2.getLatestActivityTime() == null) {
				return -1;
			}

			return item2.getLatestActivityTime().compareTo(item1.getLatestActivityTime());
		});
	}

	//Clears all other items, if the item in the offer setup slot is presently available on the panel
	public void highlightItem(FlippingItem item)
	{
		if (!SwingUtilities.isEventDispatchThread()) {
			SwingUtilities.invokeLater(() -> highlightItem(item));
			return;
		}
		paginator.setPageNumber(1);
		itemHighlighted = true;
		rebuild(Collections.singletonList(item));
	}

	private JToggleButton createFavoriteButton() {
		JToggleButton favoriteButton = IconButtons.toggle("Show favorites only", Icons.SMALL_STAR_OFF_ICON,
			Icons.SMALL_STAR_HOVER_ICON, Icons.SMALL_STAR_ON_ICON);
		favoriteButton.addActionListener(event -> {
			favoriteSelected = favoriteButton.isSelected();
			paginator.setPageNumber(1);
			rebuild(plugin.viewItemsForCurrentView());
		});
		return favoriteButton;
	}

	//This is run whenever the PlayerVar containing the GE offer slot changes to its empty value (-1)
	// or if the GE is closed/history tab opened
	public void dehighlightItem()
	{
		//the items are read on the calling (client) thread, as before; the highlight flag is set on the edt by
		//highlightItem, so it is checked there too
		dehighlightItem(plugin.viewItemsForCurrentView());
	}

	private void dehighlightItem(List<FlippingItem> items)
	{
		if (!SwingUtilities.isEventDispatchThread()) {
			SwingUtilities.invokeLater(() -> dehighlightItem(items));
			return;
		}
		if (!itemHighlighted)
		{
			return;
		}
		itemHighlighted = false;
		rebuild(items);
	}

	/**
	 * Checks if a FlippingItem's margins (buy and sell price) are outdated and updates the tooltip.
	 * This method is called in FlippingPlugin every second by the scheduler.
	 */
	public void updateTimerDisplays()
	{
		if (!SwingUtilities.isEventDispatchThread()) {
			SwingUtilities.invokeLater(this::updateTimerDisplays);
			return;
		}
		for (FlippingItemPanel activePanel : activePanels)
		{
			activePanel.updateTimerDisplays();
			activePanel.updateWikiTimeLabels();
		}
	}

	public void onWikiRequest(WikiRequestWrapper wikiRequestWrapper, Instant timeOfRequestCompletion) {
		//called from the wiki fetch's http callback thread
		if (!SwingUtilities.isEventDispatchThread()) {
			SwingUtilities.invokeLater(() -> onWikiRequest(wikiRequestWrapper, timeOfRequestCompletion));
			return;
		}
		activePanels.forEach(panel -> panel.onWikiRequest(wikiRequestWrapper, timeOfRequestCompletion));
	}


	private void updateSearch(IconTextField searchBar, List<FlippingItem> items)
	{
		if (!SwingUtilities.isEventDispatchThread()) {
			SwingUtilities.invokeLater(() -> updateSearch(searchBar, items));
			return;
		}
		String lookup = searchBar.getText().toLowerCase();

		//Just so we don't mess with the highlight.
		if (isItemHighlighted())
		{
			currentlySearching = false;
			return;
		}

		//When the clear button is pressed, this is run.
		if (Strings.isNullOrEmpty(lookup))
		{
			paginator.setPageNumber(1);
			currentlySearching = false;
			rebuild(items);
			return;
		}

		searchBar.setIcon(IconTextField.Icon.SEARCH);
		currentlySearching = true;
		paginator.setPageNumber(1);
		rebuild(items);
	}

	public void refreshPricesForFlippingItemPanel(int itemId) {
		if (!SwingUtilities.isEventDispatchThread()) {
			SwingUtilities.invokeLater(() -> refreshPricesForFlippingItemPanel(itemId));
			return;
		}
		for (FlippingItemPanel panel:activePanels) {
			if (panel.getFlippingItem().getItemId() == itemId) {
				panel.setValueLabels();
			}
		}
	}
}
