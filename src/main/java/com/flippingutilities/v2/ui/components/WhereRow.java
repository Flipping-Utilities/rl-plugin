package com.flippingutilities.v2.ui.components;

import java.awt.Dimension;
import java.awt.Graphics2D;

/** "Stats tab -> Profit": what 1.x called something, and where it is now. It goes there. */
public final class WhereRow extends PressRow
{
	private static final int HEIGHT = 20;
	private static final int ARROW_X = 80;

	private final String was;
	private final String is;

	public WhereRow(String was, String is)
	{
		this.was = was;
		this.is = is;
	}

	@Override
	public String accessibleText()
	{
		return was + ": now in " + is;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, HEIGHT);
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		g.setColor(isHover() ? Theme.HOVER : Theme.CARD);
		g.fillRect(0, 0, w, h);
		Seg.of(was, Theme.DETAIL).paint(g, Theme.small(), 6, 14);
		Glyph.ARROW.paint(g, ARROW_X, 5, 10, Theme.DETAIL);
		Seg.of(is, Theme.TEXT).paint(g, Theme.small(), ARROW_X + 18, 14);
		Glyph.CHEVRON_RIGHT.paint(g, w - 13, 6, 8, Theme.TEXT);
	}
}
