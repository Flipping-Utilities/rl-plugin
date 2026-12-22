package com.flippingutilities.v2.ui.components;

import java.awt.Dimension;
import java.awt.Graphics2D;

/**
 * The heading of a table column that sorts by it. The mark after the word says so: two small arrows while it doesn't, one
 * pointing down (highest first) and an underline while it does. As tall as the header that holds it.
 */
public class SortHeading extends PressRow
{
	/** Room for the mark, right of the column's edge. */
	public static final int MARK_W = 9;

	private final String label;
	private boolean on;

	public SortHeading(String label, String tip, Runnable sort)
	{
		this.label = label;
		setToolTipText(tip);
		onPress(sort);
	}

	public void setOn(boolean on)
	{
		if (on != this.on)
		{
			this.on = on;
			repaint();
		}
	}

	@Override
	public String accessibleText()
	{
		return on ? "Sorted by " + label + ", highest first" : "Sort by " + label;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(getFontMetrics(Theme.small()).stringWidth(label) + MARK_W, 20);
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		Seg.of(label, on || isHover() ? Theme.TEXT : Theme.DETAIL).paint(g, Theme.small(), 0, h - 3);
		(on ? Glyph.SORTED : Glyph.SORT).paint(g, w - 7, h - 13, 7, on || isHover() ? Theme.TEXT : Theme.LIGHT);
		if (on)
		{
			g.setColor(Theme.SELECT);
			g.fillRect(0, h - 2, w, 2);
		}
	}
}
