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

package com.flippingutilities.ui;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.ui.flipping.FlippingPanel;
import com.flippingutilities.ui.login.LoginPanel;
import com.flippingutilities.ui.slots.SlotsPanel;
import com.flippingutilities.ui.statistics.StatsPanel;
import com.flippingutilities.ui.uiutilities.CustomColors;
import com.flippingutilities.ui.uiutilities.FastTabGroup;
import com.flippingutilities.ui.uiutilities.Icons;
import com.flippingutilities.ui.uiutilities.UIUtilities;
import com.flippingutilities.v2.data.V1DataModel;
import com.flippingutilities.v2.data.ui.DataScreen;
import net.runelite.client.ui.components.TitleCaseListCellRenderer;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.PluginPanel;
import net.runelite.client.ui.components.materialtabs.MaterialTab;
import net.runelite.client.ui.components.materialtabs.MaterialTabGroup;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.ItemEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.HashSet;
import java.util.Set;

@Slf4j
public class MasterPanel extends PluginPanel
{
	@Getter
	private JComboBox<String> accountSelector;
	private FlippingPlugin plugin;
	private FastTabGroup tabGroup;
	private JDialog loginModal;
	/** Per-account data (export/import, delete, groups...) and About; replaces the 1.x settings modal. */
	private DataScreen dataScreen;
	static final String DATA_VIEW = "data";

	/**
	 * THe master panel is always present. The components added to it are components that should always be visible
	 * regardless of whether you are looking at the flipping panel or the statistics panel. The tab group to switch
	 * between the flipping and stats panel, the account selector dropdown menu, and the settings button are all examples
	 * of components that are always present, hence they are on the master panel.
	 *
	 * @param flippingPanel FlippingPanel represents the main tool of the plugin.
	 * @param statPanel     StatPanel represents useful performance statistics to the user.
	 */
	public MasterPanel(FlippingPlugin plugin,
					   FlippingPanel flippingPanel,
					   StatsPanel statPanel,
					   SlotsPanel slotsPanel,
					   LoginPanel loginPanel)
	{
		super(false);

		this.plugin = plugin;

		setLayout(new BorderLayout());

		JPanel mainDisplay = new JPanel();

		loginModal = UIUtilities.createModalFromPanel(this, loginPanel);
		loginPanel.addOnViewChange(() -> {
			if (loginModal.isVisible()) {
				loginModal.pack();
				loginModal.setLocation(this.getLocationOnScreen().x - loginModal.getWidth() - 10 , Math.max(this.getLocationOnScreen().y,0) - loginModal.getHeight()/2 + 100);
			}
		});
		loginModal.pack();

		accountSelector = accountSelector();
		tabGroup = tabSelector(mainDisplay, flippingPanel, statPanel, slotsPanel);
		dataScreen = new DataScreen(new V1DataModel(plugin), plugin.getExecutor(), this::selectPreviouslySelectedTab);
		tabGroup.addView(dataScreen, DATA_VIEW);

		JPanel header = createHeader(accountSelector, tabGroup, loginModal);
		header.setBorder(BorderFactory.createCompoundBorder(
				BorderFactory.createMatteBorder(0,0,4,0, ColorScheme.DARKER_GRAY_COLOR.darker()),
				BorderFactory.createEmptyBorder(0,0,5,0)));

		add(header, BorderLayout.NORTH);
		add(mainDisplay, BorderLayout.CENTER);
	}

	/**
	 * The header is at the top of the panel. It is the component that contains the account selector dropdown, the
	 * settings button to the right of the dropdown, and the tab selector which allows a user to select either the
	 * flipping or stats tab.
	 *
	 * @param accountSelector the account selector dropdown
	 * @param tabSelector     a tab group with allows a user to select either the flipping or stats tab to view.
	 * @return a jpanel representing the header.
	 */
	private JPanel createHeader(JComboBox accountSelector, MaterialTabGroup tabSelector, JDialog loginModal)
	{
		//one row: profile button, account selector (hidden with a single account), Data button. The GitHub / Twitter /
		//Discord links that took a row of their own moved to Data > About (W9, B5)
		JPanel topRow = new JPanel(new BorderLayout(4, 0));
		topRow.setBackground(CustomColors.DARK_GRAY);
		topRow.add(createProfileButton(loginModal), BorderLayout.WEST);
		topRow.add(accountSelector, BorderLayout.CENTER);
		topRow.add(createDataButton(), BorderLayout.EAST);
		topRow.setBorder(new EmptyBorder(2,0,6,0));

		JPanel header = new JPanel(new BorderLayout());
		header.setBackground(CustomColors.DARK_GRAY);
		header.add(topRow, BorderLayout.NORTH);
		header.add(tabSelector, BorderLayout.SOUTH);
		header.setBorder(new EmptyBorder(0,0,3,0));
		return header;
	}

	private JLabel createDataButton() {
		JLabel dataButton = new JLabel(Icons.SETTINGS_ICON_OFF);
		dataButton.setToolTipText("Data: export, backup, account groups, delete an account, About");
		dataButton.setBorder(new EmptyBorder(0,6,0,2));
		dataButton.addMouseListener(new MouseAdapter() {
			@Override
			public void mousePressed(MouseEvent e) {
				dataScreen.rebuild();
				tabGroup.showView(DATA_VIEW);
			}

			@Override
			public void mouseEntered(MouseEvent e) {
				dataButton.setIcon(Icons.SETTINGS_ICON);
			}

			@Override
			public void mouseExited(MouseEvent e) {
				dataButton.setIcon(Icons.SETTINGS_ICON_OFF);
			}
		});
		return dataButton;
	}

	private JLabel createProfileButton(JDialog loginModal) {
		MasterPanel m = this;
		JLabel profileButton = new JLabel(Icons.USER);
		plugin.getApiAuthHandler().subscribeToLogin(() -> {
			SwingUtilities.invokeLater(() -> {
				profileButton.setIcon(Icons.USER_LOGGED_IN);
				JPopupMenu profilePopup = new JPopupMenu();
				profilePopup.add(new JLabel("Click to open your profile page!"));
				UIUtilities.addPopupOnHover(profileButton, profilePopup, false);
			});
		});
		profileButton.setBorder(new EmptyBorder(0,2,0,6));
		profileButton.addMouseListener(new MouseAdapter() {
			@Override
			public void mousePressed(MouseEvent e) {
				loginModal.pack();
				loginModal.setLocation(m.getLocationOnScreen().x - loginModal.getWidth() - 10, Math.max(m.getLocationOnScreen().y - loginModal.getHeight()/2,0) + 100);
				loginModal.setVisible(true);
			}

			@Override
			public void mouseEntered(MouseEvent e) {
				if (!plugin.getApiAuthHandler().isHasValidJWT()) {
					profileButton.setIcon(Icons.USER_HOVER);
				}
			}

			@Override
			public void mouseExited(MouseEvent e) {
				ImageIcon icon = plugin.getApiAuthHandler().isHasValidJWT()? Icons.USER_LOGGED_IN:Icons.USER;
				profileButton.setIcon(icon);
			}
		});

		JPopupMenu profilePopup = new JPopupMenu();
		profilePopup.add(new JLabel("Click to login!"));
		UIUtilities.addPopupOnHover(profileButton, profilePopup, false);
		return profileButton;
	}

	/**
	 * This is the dropdown at the top of the header which allows the user to select which account they want to view.
	 * Its only set to visible if the user has more than once account with a trading history.
	 *
	 * @return the account selector.
	 */
	private JComboBox accountSelector()
	{
		JComboBox viewSelectorDropdown = new AccountSelector();
		//keep it hidden until setupAccSelectorDropdown populates it. An empty combo box has a null selection,
		//which the title case renderer can't render, so painting the panel while it is empty crashes the client.
		viewSelectorDropdown.setVisible(false);
		viewSelectorDropdown.setBackground(CustomColors.DARK_GRAY_LIGHTER);
		viewSelectorDropdown.getAccessibleContext().setAccessibleName("Account");
		viewSelectorDropdown.setForeground(ColorScheme.GRAND_EXCHANGE_PRICE);
		//TitleCaseListCellRenderer calls value.toString() and so throws on a null selection
		TitleCaseListCellRenderer titleCaseRenderer = new TitleCaseListCellRenderer();
		viewSelectorDropdown.setRenderer((list, value, index, isSelected, cellHasFocus) ->
			titleCaseRenderer.getListCellRendererComponent(list, value == null ? "" : value, index, isSelected, cellHasFocus));

		viewSelectorDropdown.setBorder(BorderFactory.createCompoundBorder(
			BorderFactory.createMatteBorder(1,1,1,1, ColorScheme.DARKER_GRAY_COLOR.darker()),
			BorderFactory.createEmptyBorder(4,2,4,2)));
		viewSelectorDropdown.setToolTipText("Select which of your account's trades list you want to view");
		viewSelectorDropdown.addItemListener(event ->
		{
			if (event.getStateChange() == ItemEvent.SELECTED)
			{
				String selectedName = (String) event.getItem();
				plugin.changeView(selectedName);
			}
		});

		return viewSelectorDropdown;
	}

	/**
	 * Adds the tabs for the flipping panel and stats panel onto the main display panel. These tabs can then
	 * be clicked to view the flipping/stats panel
	 *
	 * @param mainDisplay   the panel on which the tabs will be put and on which either the flipping or stats panel will be
	 *                      rendered
	 * @return
	 */
	private FastTabGroup tabSelector(JPanel mainDisplay, JPanel flippingPanel, JPanel statPanel, JPanel slotsPanel)
	{
		FastTabGroup tabGroup = new FastTabGroup(mainDisplay);
		MaterialTab flippingTab = new MaterialTab("flipping", tabGroup, flippingPanel);
		MaterialTab statisticsTab = new MaterialTab("stats", tabGroup, statPanel);
		MaterialTab slotsTab = new MaterialTab("slots", tabGroup, slotsPanel);

		tabGroup.addTab(slotsTab);
		tabGroup.addTab(flippingTab);
		tabGroup.addTab(statisticsTab);

		tabGroup.select(flippingTab);
		return tabGroup;
	}

	public Set<String> getViewSelectorItems()
	{
		Set<String> items = new HashSet<>();
		for (int i = 0; i < accountSelector.getItemCount(); i++)
		{
			items.add(accountSelector.getItemAt(i));
		}
		return items;
	}

	public void addView(JPanel panel, String name) {
		tabGroup.addView(panel, name);
	}

	public void showView(String name) {
		tabGroup.showView(name);
	}

	public void selectPreviouslySelectedTab() {
		tabGroup.selectPreviouslySelectedTab();
	}

	/**
	 * There are certain views that should not be viewable unless the user is logged in because they require the
	 * currently logged in account. This method is used to revert back to a "safe" previously selected tab that is
	 * safe to view when an account is logged out.
	 */
	public void revertToSafeDisplay() {
		tabGroup.revertToSafeDisplay();
	}

	/**
	 * sets up the account selector dropdown that lets you change which account's trade list you
	 * are looking at.
	 */
	public void setupAccSelectorDropdown(Set<String> currentAccounts) {
		//this is invoked on the game client thread during startup, but it mutates the account
		//selector (a swing combo box whose listener rebuilds the panels), so bounce to the edt
		if (!SwingUtilities.isEventDispatchThread()) {
			SwingUtilities.invokeLater(() -> setupAccSelectorDropdown(currentAccounts));
			return;
		}

		//the selector is set up again when switching between the regular and hardcore trade histories
		accountSelector.removeAllItems();

		//adding an item causes the event listener (changeView) to fire which causes stat panel
		//and flipping panel to rebuildItemsDisplay. I think this only happens on the first item you add.
		accountSelector.addItem(FlippingPlugin.ACCOUNT_WIDE);

		currentAccounts.forEach(displayName -> accountSelector.addItem(displayName));

		//sets the account selector dropdown to visible or not depending on whether the config option has been
		//selected and there are > 1 accounts.
		if (currentAccounts.size() > 1) {
			accountSelector.setVisible(true);
		} else {
			accountSelector.setVisible(false);
		}
	}

	/**
	 * The account dropdown. FlippingPlugin and OsrsCloudHandler add, remove, select and show accounts from the client
	 * thread (logins, account files changing on disk, osrs.cloud sync), and a swing component may only be changed on
	 * the EDT, so those changes hop there. An account is only ever listed once, even when two of those deferred adds
	 * for the same name were queued before either ran.
	 */
	static class AccountSelector extends JComboBox<String>
	{
		@Override
		public void addItem(String item)
		{
			if (!SwingUtilities.isEventDispatchThread())
			{
				SwingUtilities.invokeLater(() -> addItem(item));
				return;
			}
			if (getModel() instanceof DefaultComboBoxModel && ((DefaultComboBoxModel<?>) getModel()).getIndexOf(item) >= 0)
			{
				return;
			}
			super.addItem(item);
		}

		@Override
		public void removeItem(Object item)
		{
			if (!SwingUtilities.isEventDispatchThread())
			{
				SwingUtilities.invokeLater(() -> removeItem(item));
				return;
			}
			super.removeItem(item);
		}

		@Override
		public void removeAllItems()
		{
			if (!SwingUtilities.isEventDispatchThread())
			{
				SwingUtilities.invokeLater(this::removeAllItems);
				return;
			}
			super.removeAllItems();
		}

		@Override
		public void setSelectedItem(Object item)
		{
			if (!SwingUtilities.isEventDispatchThread())
			{
				SwingUtilities.invokeLater(() -> setSelectedItem(item));
				return;
			}
			super.setSelectedItem(item);
		}

		@Override
		public void setVisible(boolean visible)
		{
			if (!SwingUtilities.isEventDispatchThread())
			{
				SwingUtilities.invokeLater(() -> setVisible(visible));
				return;
			}
			super.setVisible(visible);
		}
	}

	/**
	* Use to dispose the underlying login dialog on shutdown.
	*/
	public void dispose() {
		loginModal.dispose();
	}
}
