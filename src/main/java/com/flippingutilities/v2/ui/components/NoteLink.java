package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;

/**
 * Small words in a line of a card, with an optional shape before them. With a press action they are underlined, and the
 * part that takes the press is taller than the words.
 */
final class NoteLink extends PressRow
{
	static final int H = 22;
	private static final int BASELINE = 16;
	private static final int GLYPH = 12;

	private Glyph glyph;
	private String text = "";
	private Color color = Theme.DETAIL;
	private boolean link;

	/** Empty text hides it. */
	void show(Glyph glyph, String text, Color color, Runnable action)
	{
		onPress(action);
		boolean asLink = action != null;
		if (!text.equals(this.text) || !color.equals(this.color) || glyph != this.glyph || asLink != link)
		{
			this.glyph = glyph;
			this.text = text;
			this.color = color;
			link = asLink;
			repaint();
		}
		setVisible(!text.isEmpty());
	}

	@Override
	public String accessibleText()
	{
		return text;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(getFontMetrics(Theme.small()).stringWidth(text) + (glyph == null ? 0 : GLYPH) + 4, H);
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		Color c = !isHover() ? color : color.equals(Theme.LINK) ? Theme.LINK_HOVER : color.brighter();
		int x = 2;
		if (glyph != null)
		{
			glyph.paint(g, x - 1, BASELINE - 10, 9, c);
			x += GLYPH;
		}
		int end = Seg.of(text, c).paint(g, Theme.small(), x, BASELINE);
		if (link)
		{
			g.setColor(c);
			g.fillRect(x, BASELINE + 1, end - x - 1, 1);
		}
	}
}
