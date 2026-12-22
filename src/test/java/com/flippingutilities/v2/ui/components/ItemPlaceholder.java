package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import javax.swing.ImageIcon;

/**
 * Icon-sized stand-in for item sprites in the offline renders (sidebar and in-game previews have no ItemManager): one
 * neutral tile with a "?", so a missing sprite always looks the same and never like a real item.
 */
public final class ItemPlaceholder
{
	private static final Color TILE = new Color(0x33, 0x33, 0x33);
	private static final Color EDGE = new Color(0x48, 0x48, 0x48);

	private ItemPlaceholder()
	{
	}

	/** 36 x 32 like RuneLite item images; {@code name} is unused (kept so callers needn't change). */
	public static ImageIcon icon(String name)
	{
		BufferedImage img = new BufferedImage(36, 32, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = img.createGraphics();
		try
		{
			Theme.hints(g);
			g.setColor(TILE);
			g.fillRoundRect(6, 4, 24, 24, 6, 6);
			g.setColor(EDGE);
			g.drawRoundRect(6, 4, 23, 23, 6, 6);
			String initial = "?";
			g.setFont(Theme.regular());
			FontMetrics fm = g.getFontMetrics();
			g.setColor(Theme.LIGHT);
			g.drawString(initial, 6 + (24 - fm.stringWidth(initial)) / 2, 4 + (24 - fm.getHeight()) / 2 + fm.getAscent());
		}
		finally
		{
			g.dispose();
		}
		return new ImageIcon(img);
	}
}
