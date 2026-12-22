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

package com.flippingutilities.ui.uiutilities;

import com.flippingutilities.ui.flipping.FlippingPanel;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.SpriteID;
import net.runelite.client.game.SpriteManager;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.PluginPanel;
import net.runelite.client.ui.components.IconTextField;
import net.runelite.client.util.ColorUtil;
import net.runelite.client.util.LinkBrowser;
import net.runelite.client.util.QuantityFormatter;
import net.runelite.client.util.SwingUtil;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.Icon;
import javax.swing.ImageIcon;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JToggleButton;
import javax.swing.SwingUtilities;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Point;
import java.awt.Window;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.font.TextAttribute;
import java.awt.image.BufferedImage;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.text.NumberFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * This class contains various methods that the UI uses to format their visuals.
 */
@Slf4j
public class UIUtilities
{
	private static final NumberFormat PRECISE_DECIMAL_FORMATTER = new DecimalFormat(
		"#,###.###",
		DecimalFormatSymbols.getInstance(Locale.ENGLISH)
	);
	private static final NumberFormat DECIMAL_FORMATTER = new DecimalFormat(
		"#,###.#",
		DecimalFormatSymbols.getInstance(Locale.ENGLISH)
	);
	private static final NumberFormat PER_ITEM_TWO_DECIMALS_FORMATTER = new DecimalFormat(
		"#,##0.##",
		DecimalFormatSymbols.getInstance(Locale.ENGLISH)
	);
	private static final NumberFormat PER_ITEM_ONE_DECIMAL_FORMATTER = new DecimalFormat(
		"#,##0.#",
		DecimalFormatSymbols.getInstance(Locale.ENGLISH)
	);
	/** Per-item values below this keep up to two decimals. */
	private static final double PER_ITEM_TWO_DECIMALS_BELOW = 10;
	/** Per-item values below this (and from {@link #PER_ITEM_TWO_DECIMALS_BELOW} up) keep up to one decimal. */
	private static final double PER_ITEM_ONE_DECIMAL_BELOW = 100;

	/**
	 * This method calculates the red-yellow-green gradient factored by the percentage or max gradient.
	 *
	 * @param percentage  The percentage representing the value that needs to be gradiated.
	 * @param gradientMax The max value representation before the gradient tops out on green.
	 * @return A color representing a value on a red-yellow-green gradient.
	 */
	public static Color gradiatePercentage(float percentage, int gradientMax)
	{
		if (percentage < gradientMax * 0.5)
		{
			return (percentage <= 0) ? CustomColors.TOMATO
				: ColorUtil.colorLerp(CustomColors.TOMATO, ColorScheme.GRAND_EXCHANGE_ALCH, percentage / gradientMax * 2);
		}
		else
		{
			return (percentage >= gradientMax) ? ColorScheme.GRAND_EXCHANGE_PRICE
				: ColorUtil.colorLerp(ColorScheme.GRAND_EXCHANGE_ALCH, ColorScheme.GRAND_EXCHANGE_PRICE, percentage / gradientMax * 0.5);
		}
	}

	/**
	 * Functionally the same as {@link QuantityFormatter#quantityToRSDecimalStack(int, boolean)},
	 * except this allows for formatting longs.
	 *
	 * @param quantity Long to format
	 * @param precise  If true, allow thousandths precision if {@code currentQuantityInTrade} is larger than 1 million.
	 *                 Otherwise have at most a single decimal
	 * @return Formatted number string.
	 */
	public static synchronized String quantityToRSDecimalStack(long quantity, boolean precise)
	{
		if (quantity > -10_000 && quantity < 10_000)
		{
			return QuantityFormatter.formatNumber(quantity);
		}

		// Convert before abs so Long.MIN_VALUE has a positive display magnitude too.
		double magnitude = Math.abs((double) quantity);
		int power = (int) Math.log10(magnitude);

		// Output thousandths for values above a million
		NumberFormat format = precise && power >= 6
			? PRECISE_DECIMAL_FORMATTER
			: DECIMAL_FORMATTER;

		int suffix = power / 3;
		return format.format(quantity / Math.pow(10, suffix * 3))
			+ new String[] {"", "K", "M", "B", "T", "Qa", "Qi"}[suffix];
	}

	/**
	 * Formats a per-item gp value such as an average price or profit each. A fraction of a gp is a
	 * large share of a cheap item's price (a 1.5 gp/ea margin is not "1 gp/ea"), so values under 10gp keep
	 * up to two decimals and values under 100gp keep up to one. Larger values are rounded to whole gp.
	 */
	public static synchronized String formatPerItem(double value)
	{
		String withDecimals = formatPerItemDecimals(value);
		return withDecimals != null ? withDecimals : QuantityFormatter.formatNumber(Math.round(value));
	}

	/**
	 * Same as {@link #formatPerItem(double)}, but values of 10k and above are abbreviated
	 * like {@link #quantityToRSDecimalStack(long, boolean)}.
	 */
	public static synchronized String formatPerItemStack(double value, boolean precise)
	{
		String withDecimals = formatPerItemDecimals(value);
		return withDecimals != null ? withDecimals : quantityToRSDecimalStack(Math.round(value), precise);
	}

	/**
	 * @return the value with its decimals if it is small enough to keep any, otherwise null
	 */
	private static String formatPerItemDecimals(double value)
	{
		double hundredths = roundTo(value, 100);
		if (Math.abs(hundredths) < PER_ITEM_TWO_DECIMALS_BELOW)
		{
			return PER_ITEM_TWO_DECIMALS_FORMATTER.format(hundredths);
		}
		double tenths = roundTo(value, 10);
		if (Math.abs(tenths) < PER_ITEM_ONE_DECIMAL_BELOW)
		{
			return PER_ITEM_ONE_DECIMAL_FORMATTER.format(tenths);
		}
		return null;
	}

	private static double roundTo(double value, int scale)
	{
		// Adding 0.0 turns -0.0 into 0.0, so tiny losses don't render as "-0".
		return Math.round(value * scale) / (double) scale + 0.0;
	}

	/**
	 * A dialog showing the panel. A Swing component has only one parent, and some panels are shown from more than one
	 * dialog (the profile/login panel opens from both the classic and the 2.0 sidebar), so the dialog takes the panel
	 * back each time it is packed or shown, closing the other dialog if that one still shows it.
	 */
	public static JDialog createModalFromPanel(Component parent, JComponent panel)
	{
		JDialog modal = new JDialog()
		{
			@Override
			public void pack()
			{
				adoptPanel();
				super.pack();
			}

			@Override
			public void setVisible(boolean visible)
			{
				if (visible)
				{
					adoptPanel();
				}
				super.setVisible(visible);
			}

			private void adoptPanel()
			{
				if (panel.getParent() == getContentPane())
				{
					return;
				}
				Window previous = SwingUtilities.getWindowAncestor(panel);
				getContentPane().add(panel);
				if (previous != null && previous != this && previous.isVisible())
				{
					previous.setVisible(false);
				}
			}
		};
		modal.add(panel);
		modal.setLocationRelativeTo(parent);
		return modal;
	}

	public static JPanel stackPanelsVertically(List<JPanel> panels, int gap) {
		JPanel mainPanel = new JPanel();
		stackPanelsVertically(panels, mainPanel, gap);
		return mainPanel;
	}

	//make this take a supplier to supply it with the desired margin wrapper.
	public static void stackPanelsVertically(List<JPanel> panels, JPanel mainPanel, int vGap)
	{
		mainPanel.setLayout(new BoxLayout(mainPanel, BoxLayout.Y_AXIS));

		int index = 0;
		for (JPanel panel : panels)
		{
			if (index == 0)
			{
				mainPanel.add(panel);
				index++;
			}
			else
			{
				mainPanel.add(Box.createVerticalStrut(vGap));
				mainPanel.add(panel);
			}
		}
	}

	/**
	 * for some reason ColorUtil.wrapWithColorTag() doesn't work sometimes, but using this
	 * diff method of coloring does
	 */
	public static String colorText(String s, Color color) {
		return String.format("<span style='color:%s;'>%s</span>",ColorUtil.colorToHexCode(color), s);
	}

	/**
	 * on popups, setForeground doesn't color things appropriately, its always more
	 * dull than the actual color. This method uses html to specify the
	 * color which for some reason displays a much more accurate color than setForeground.
	 */
	public static void recolorLabel(JLabel label, Color c) {
		label.setText("<html>" + colorText(label.getText(), c) + "</html>");
	}

	public static String buildWikiLink(int itemId) {
		//https://prices.runescape.wiki/osrs/item/2970
		return "https://prices.runescape.wiki/osrs/item/" + itemId;
	}

	public static String buildOurWebsiteLink(int itemId) {
		return "https://prices.osrs.cloud/item/" + itemId + "?utm_source=plugin";
	}

	public static IconTextField createSearchBar(ScheduledExecutorService executor, Consumer<IconTextField> onSearch) {
		final Future<?>[] runningRequest = {null};
		IconTextField searchBar = new IconTextField();
		searchBar.setIcon(IconTextField.Icon.SEARCH);
		searchBar.setPreferredSize(new Dimension(PluginPanel.PANEL_WIDTH - 20, 32));
		searchBar.setBackground(CustomColors.DARK_GRAY_LIGHTER);
		searchBar.setHoverBackgroundColor(ColorScheme.DARKER_GRAY_HOVER_COLOR);
		searchBar.setMinimumSize(new Dimension(0, 35));
		searchBar.addActionListener(e -> executor.execute(() -> onSearch.accept(searchBar)));
		searchBar.addClearListener(()-> onSearch.accept(searchBar));
		searchBar.addKeyListener(new KeyAdapter() {
			@Override
			public void keyPressed(KeyEvent e) {
				if (runningRequest[0] != null)
				{
					runningRequest[0].cancel(false);
				}
				runningRequest[0] = executor.schedule(() -> onSearch.accept(searchBar), 250, TimeUnit.MILLISECONDS);
			}
		});
		return searchBar;
	}

	public static void makeLabelUnderlined(JLabel label) {
		Font font = label.getFont();
		Map attributes = font.getAttributes();
		attributes.put(TextAttribute.UNDERLINE, TextAttribute.UNDERLINE_ON);
		label.setFont(font.deriveFont(attributes));
	}

	public static JToggleButton createToggleButton() {
		JToggleButton toggleButton = new JToggleButton(Icons.TOGGLE_OFF);
		toggleButton.setSelectedIcon(Icons.TOGGLE_ON);
		SwingUtil.removeButtonDecorations(toggleButton);
		//toggleButton.setPreferredSize(new Dimension(25, 0));
		SwingUtil.addModalTooltip(toggleButton, "Turn off", "Turn on");
		return toggleButton;
	}

	public static void addPopupOnHover(JComponent component, JPopupMenu popup, boolean above) {
		//can't really achieve this well with a modal (Jdialog) cause it opens up a window with an "X" button
		//and so on. Whereas this just opens up popup menu with no border so this is more suited for the on hover
		//popups.
		//TODO why does thus even have to be a popup menu? Can't this just be a jlabel or jpanel?
		//^ bc the jlabel and jpanel can't just show anywhere on the screen unfortunately. Maybe I'm doing something
		//wrong but it seems only things like popups can be arbitrarily rendered anywhere
		component.addMouseListener(new MouseAdapter() {
			@Override
			public void mouseEntered(MouseEvent e) {
				Point location  = component.getLocationOnScreen();
				int y = above? location.y - popup.getHeight(): location.y + component.getHeight();
				popup.setLocation(location.x, y);
				popup.setVisible(true);
			}

			@Override
			public void mouseExited(MouseEvent e) {
				popup.setVisible(false);
			}
		});
	}

	public static JLabel createIcon(ImageIcon base, ImageIcon hover, String url, String tooltip) {
		JLabel iconLabel = new JLabel(base);
		iconLabel.setToolTipText(tooltip);
		iconLabel.addMouseListener(new MouseAdapter() {
			@Override
			public void mousePressed(MouseEvent e) {
				LinkBrowser.browse(url);
			}

			@Override
			public void mouseEntered(MouseEvent e) {
				iconLabel.setIcon(hover);
			}

			@Override
			public void mouseExited(MouseEvent e) {
				iconLabel.setIcon(base);
			}
		});
		return iconLabel;
	}

	public static String maybePluralize(String word, int count) {
		if (count > 1) {
			return word + "s";
		}
		return word;
	}

	/**
	 * Example:
	 * You have the string "1234567", which is too large for displaying purposes.
	 * You want a string of only length 6 and it should clearly convey some truncation
	 * occurred, like "123..."
	 *
	 * truncateText("12345678999999", 6) = "123..."
	 * truncateText("1234567", 6) = "123..."
	 * truncateText("123456", 6) = "123456"
	 *
	 * @param text text to be truncated
	 * @param length desired length, including the ellipses
	 * @return truncated text
	 */
	public static String truncateText(String text, int length) {
		String ellipses = "...";
		if (length <= ellipses.length()) {
			return text;
		}
		if (text.length() <= length) {
			return text;
		}

		return text.substring(0, length - ellipses.length()) + ellipses;
	}
}
