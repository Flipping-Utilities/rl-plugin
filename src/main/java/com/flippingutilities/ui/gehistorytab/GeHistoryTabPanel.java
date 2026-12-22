package com.flippingutilities.ui.gehistorytab;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.ui.uiutilities.UIUtilities;
import com.flippingutilities.v2.data.GeHistoryDedup;
import com.flippingutilities.v2.data.GeHistoryImport;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.widgets.Widget;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.FontManager;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The panel that holds a view of the items in the trade history tab in the ge. This is so that users can manually add
 * trades they did while not using runelite (those trades will be in the GE trade history tab, assuming they are complete
 * and not too long ago).
 */
@Slf4j
public class GeHistoryTabPanel extends JPanel
{
	public JPanel geHistoryTabOffersPanel;
	public JLabel statusTextLabel;
	public Set<Integer> selectedOfferIds;
	public Set<Integer> highlightedPanels;
	public List<OfferEvent> offersFromHistoryTab;
	public JButton addOffersButton;
	public Widget[] geHistoryTabWidgets;
	public List<GeHistoryTabOfferPanel> offerPanels;
	public List<List<OfferEvent>> matchingOffers;
	/** Reads recent tracked trades and writes imported ones (the 1.x history today, the journal store with W1). */
	private final GeHistoryImport importer;
	FlippingPlugin plugin;
	private static final int ORIGINAL_WIDGET_COLOR = 16750623;

	public GeHistoryTabPanel(FlippingPlugin plugin, GeHistoryImport importer) {
		this.plugin = plugin;
		this.importer = importer;
		this.offerPanels = new ArrayList<>();
		this.geHistoryTabOffersPanel = new JPanel();
		this.selectedOfferIds = new HashSet<>();
		this.highlightedPanels = new HashSet<>();
		geHistoryTabOffersPanel.setBorder((new EmptyBorder(5, 6, 0, 6)));
		geHistoryTabOffersPanel.setBackground(ColorScheme.DARK_GRAY_COLOR);
		setLayout(new BorderLayout());
		add(createTitlePanel(), BorderLayout.NORTH);
		add(createOfferContainer(), BorderLayout.CENTER);
	}

	private JPanel createTitlePanel() {
		JPanel titlePanel = new JPanel(new BorderLayout());
		titlePanel.setBackground(ColorScheme.DARKER_GRAY_COLOR);
		titlePanel.setBorder(new EmptyBorder(5,5,10,5));
		JLabel titleText = new JLabel("Grand Exchange History", SwingConstants.CENTER);
		titleText.setFont(new Font("Verdana", Font.BOLD, 15));

		JPanel statusPanel = new JPanel(new BorderLayout(0, 5));
		statusPanel.setBorder(new EmptyBorder(7,0,0,0));
		statusPanel.setBackground(ColorScheme.DARKER_GRAY_COLOR);

		statusTextLabel = new JLabel("0 items selected", SwingConstants.CENTER);
		statusTextLabel.setForeground(ColorScheme.GRAND_EXCHANGE_PRICE);
		statusTextLabel.setBackground(ColorScheme.DARKER_GRAY_COLOR);
		statusTextLabel.setFont(FontManager.getRunescapeBoldFont());

		addOffersButton = new JButton("Add selected offers");
		addOffersButton.setFont(FontManager.getRunescapeBoldFont());
		addOffersButton.setForeground(ColorScheme.GRAND_EXCHANGE_PRICE);
		addOffersButton.setFocusPainted(false);
		addOffersButton.setVisible(false);
		addOffersButton.addMouseListener(new MouseAdapter()
		{
			@Override
			public void mouseClicked(MouseEvent e)
			{
				if (e.getButton() == MouseEvent.BUTTON1)
				{
					addSelectedOffers();
				}
			}
		});

		statusPanel.add(addOffersButton, BorderLayout.CENTER);
		statusPanel.add(statusTextLabel, BorderLayout.NORTH);

		titlePanel.add(titleText, BorderLayout.CENTER);
		titlePanel.add(statusPanel, BorderLayout.SOUTH);
 		return titlePanel;
	}

	private List<GeHistoryDedup.Key> tabKeys() {
		return offersFromHistoryTab.stream().map(GeHistoryImport::keyOf).collect(Collectors.toList());
	}

	/**
	 * Adds the ticked entries that are still untracked: a multiset match against the account's recent trades, run
	 * right before writing, so no trade is imported twice (double click, or adding the same entries again).
	 */
	private void addSelectedOffers() {
		List<Integer> toAdd = GeHistoryDedup.toImport(tabKeys(), selectedOfferIds,
			importer.recentTracked(GeHistoryDedup.RECENT_TRADES));
		List<OfferEvent> selectedOffers = toAdd.stream().map(idx -> offersFromHistoryTab.get(idx)).collect(Collectors.toList());
		int skipped = selectedOfferIds.size() - toAdd.size();
		highlightedPanels.addAll(toAdd);
		importer.add(selectedOffers);
		lastAddResult = "Added " + toAdd.size() + (skipped > 0 ? ", " + skipped + " already in your history" : "");
		matchingOffers = offersFromHistoryTab.stream().map(o -> plugin.findOfferMatches(o,5)).collect(Collectors.toList());
		rebuild(offersFromHistoryTab, matchingOffers, geHistoryTabWidgets, true);
	}

	/** Shown in the status line after an import, until the next rebuild from the game. */
	private String lastAddResult;

	private JPanel createOfferContainer() {
		JPanel geHistoryTabOfferContainer = new JPanel(new BorderLayout());
		JPanel wrapper = new JPanel(new BorderLayout());
		wrapper.setBackground(ColorScheme.DARK_GRAY_COLOR);
		wrapper.add(geHistoryTabOffersPanel, BorderLayout.NORTH);

		JScrollPane scrollWrapper = new JScrollPane(wrapper);
		scrollWrapper.setBackground(ColorScheme.DARK_GRAY_COLOR);
		scrollWrapper.getVerticalScrollBar().setPreferredSize(new Dimension(5, 0));
		scrollWrapper.getVerticalScrollBar().setBorder(new EmptyBorder(0, 0, 0, 0));

		geHistoryTabOfferContainer.add(scrollWrapper, BorderLayout.CENTER);
		geHistoryTabOfferContainer.setBorder(new EmptyBorder(5, 0, 0, 0));
		geHistoryTabOfferContainer.setBackground(ColorScheme.DARK_GRAY_COLOR);
		return geHistoryTabOfferContainer;
	}

	/** Runs on the EDT (a checkbox listener). */
	private void onCheckBoxChange(int offerId, boolean selected) {
		if (selected) {
			selectedOfferIds.add(offerId);
			colorWidgets(geHistoryTabWidgets, offerId, ColorScheme.GRAND_EXCHANGE_PRICE.getRGB());
		}
		else {
			if (selectedOfferIds.contains(offerId)) {
				selectedOfferIds.remove(offerId);
				colorWidgets(geHistoryTabWidgets, offerId, ORIGINAL_WIDGET_COLOR);
			}
		}
		statusTextLabel.setText(selectedOfferIds.size() + " items selected");
		addOffersButton.setVisible(selectedOfferIds.size() > 0);
	}

	/**
	 * Colors the ge history tab entry (name, quantity and price text) that matches an offer panel. Game widgets may only
	 * be changed on the client thread, and this is called from swing listeners, so the change is queued there.
	 */
	private void colorWidgets(Widget[] widgets, int offerId, int color) {
		if (widgets == null) {
			return;
		}
		plugin.getClientThread().invokeLater(() -> {
			int offset = offerId * 6;
			for (int child : new int[]{2, 3, 5}) {
				if (offset + child < widgets.length && widgets[offset + child] != null) {
					widgets[offset + child].setTextColor(color);
				}
			}
		});
	}

	public void rebuild(List<OfferEvent> offers, List<List<OfferEvent>> matchingOffers, Widget[] widgets, boolean keepHighlightedPanels) {
		SwingUtilities.invokeLater(() ->
		{
			Instant rebuildStart = Instant.now();
			offersFromHistoryTab = offers;
			this.matchingOffers = matchingOffers;
			geHistoryTabWidgets = widgets;
			selectedOfferIds.clear();
			if (!keepHighlightedPanels) {
				highlightedPanels.clear();
				lastAddResult = null;
			}
			offerPanels.clear();
			addOffersButton.setVisible(false);
			statusTextLabel.setText("0 items selected");
			geHistoryTabOffersPanel.removeAll();

			for (int i=0; i < offers.size();i++) {
				offerPanels.add(new GeHistoryTabOfferPanel(offers.get(i),matchingOffers.get(i), i, this::onCheckBoxChange));
			}
			UIUtilities.stackPanelsVertically((List) offerPanels, geHistoryTabOffersPanel, 4);
			highlightedPanels.forEach(idx -> offerPanels.get(idx).setAdded());
			//entries already in the history are marked; the untracked ones come ticked, ready to add
			boolean[] tracked = GeHistoryDedup.tracked(tabKeys(), importer.recentTracked(GeHistoryDedup.RECENT_TRADES));
			for (int i = 0; i < offerPanels.size(); i++) {
				if (highlightedPanels.contains(i)) {
					continue;
				}
				if (tracked[i]) {
					offerPanels.get(i).setTracked();
				} else {
					offerPanels.get(i).select();
				}
			}
			if (lastAddResult != null) {
				statusTextLabel.setText(lastAddResult + " · " + selectedOfferIds.size() + " selected");
			}
			revalidate();
			repaint();
			//log.info("GeHistoryTabPanel rebuildItemsDisplay took {}", Duration.between(rebuildStart, Instant.now()).toMillis());
		});
	}
}
