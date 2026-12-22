package com.flippingutilities.v2.ui.components;

import com.flippingutilities.ui.itemview.ItemIcons;
import javax.swing.JLabel;
import javax.swing.SwingConstants;

/**
 * An item's picture in a row. RuneLite's item images are 36 px wide with the picture in the first {@link #WIDTH}: the box
 * shows exactly that part, so nothing is cut at the sides.
 */
final class ItemIconBox extends JLabel
{
	static final int WIDTH = 32;

	private final ItemIcons icons;
	private int item = -1;

	ItemIconBox(ItemIcons icons)
	{
		this.icons = icons;
		setHorizontalAlignment(SwingConstants.LEFT);
		setVerticalAlignment(SwingConstants.CENTER);
	}

	void show(int itemId)
	{
		if (itemId != item)
		{
			item = itemId;
			setIcon(null);
			if (itemId > 0 && icons != null)
			{
				icons.apply(itemId, this);
			}
		}
	}
}
