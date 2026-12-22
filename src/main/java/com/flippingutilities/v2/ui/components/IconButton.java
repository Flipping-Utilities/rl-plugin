package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;

/** A button that is only a drawn symbol. Its name is both its tooltip and what a screen reader says. */
public class IconButton extends PressRow
{
	private final int width;
	private final int height;
	private final int size;
	private Glyph glyph;
	private Color color;
	private String name;

	public IconButton(int width, int height, int size)
	{
		this.width = width;
		this.height = height;
		this.size = size;
	}

	public IconButton set(Glyph glyph, Color color, String name)
	{
		if (glyph != this.glyph || !color.equals(this.color))
		{
			this.glyph = glyph;
			this.color = color;
			repaint();
		}
		if (!name.equals(this.name))
		{
			this.name = name;
			setToolTipText(name);
		}
		return this;
	}

	@Override
	public String accessibleText()
	{
		return name;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(width, height);
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		if (isHover())
		{
			g.setColor(Theme.HOVER);
			g.fillRect(0, 0, w, h);
		}
		if (glyph != null)
		{
			glyph.paint(g, (w - size) / 2, (h - size) / 2, size, color);
		}
	}
}
