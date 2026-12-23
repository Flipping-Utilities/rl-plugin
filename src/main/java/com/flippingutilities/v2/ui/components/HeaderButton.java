package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.util.Collections;
import java.util.Objects;
import javax.swing.SwingConstants;

/** A quiet button of the header row: a shape, and a word next to it when the shape alone would leave a question. */
public final class HeaderButton extends PressRow
{
	private static final int SIZE = 24;
	private static final int ICON = 14;

	private Glyph glyph;
	/** Null: only the shape. */
	private String word;
	private String name;
	private Color color = Theme.TEXT;

	public HeaderButton(Runnable action)
	{
		onPress(action);
	}

	/** @param name what it does: the tooltip and the accessible name */
	public HeaderButton set(Glyph glyph, String word, String name)
	{
		if (glyph != this.glyph || !Objects.equals(word, this.word) || !Objects.equals(name, this.name))
		{
			this.glyph = glyph;
			this.word = word;
			this.name = name;
			setToolTipText(name);
			revalidate();
			repaint();
		}
		return this;
	}

	/** Amber when it needs a look. */
	public HeaderButton color(Color color)
	{
		if (!color.equals(this.color))
		{
			this.color = color;
			repaint();
		}
		return this;
	}

	public String word()
	{
		return word;
	}

	@Override
	public String accessibleText()
	{
		return name;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(SIZE + (word == null ? 0 : getFontMetrics(Theme.small()).stringWidth(word) + 2), SIZE);
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		g.setColor(isHover() ? Theme.HOVER : Theme.CARD2);
		g.fillRect(0, 0, w, h);
		g.setColor(Theme.EDGE);
		g.drawRect(0, 0, w - 1, h - 1);
		glyph.paint(g, 5, (h - ICON) / 2, ICON, color);
		if (word != null)
		{
			Txt.paintSegs(g, Collections.singletonList(Seg.of(word, color)), Theme.small(), SwingConstants.LEFT, ICON + 8, 0,
				w - ICON - 9, h);
		}
	}
}
