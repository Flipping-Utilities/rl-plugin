package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.util.Objects;

/**
 * "No buy found ———— Answer all 5 ›": what the questions under it have in common, and the way to answer them together.
 * With one question there is nothing to answer together: then it is a plain title.
 */
public final class ReviewHeading extends PressRow
{
	private static final int HEIGHT = 23;
	private static final int BASELINE = 17;

	private final String title;
	private String link;

	public ReviewHeading(String title)
	{
		this.title = title;
	}

	/** @param link what a press does, or null */
	public void set(String link, Runnable open)
	{
		onPress(link == null ? null : open);
		if (!Objects.equals(link, this.link))
		{
			this.link = link;
			repaint();
		}
	}

	/** What a press does, or null. */
	public String link()
	{
		return link;
	}

	@Override
	public String accessibleText()
	{
		return title + (link == null ? "" : ", " + link);
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, HEIGHT);
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		int x = Seg.of(title, Theme.LIGHT).paint(g, Theme.regular(), 0, BASELINE) + 6;
		int end = w;
		if (link != null)
		{
			FontMetrics fm = g.getFontMetrics(Theme.small());
			Color c = isHover() ? Theme.LINK_HOVER : Theme.LINK;
			int from = w - 11 - fm.stringWidth(link);
			Seg.of(link, c).paint(g, Theme.small(), from, BASELINE);
			Glyph.CHEVRON_RIGHT.paint(g, w - 9, BASELINE - 9, 9, c);
			end = from - 6;
		}
		if (end - x > 6)
		{
			g.setColor(Theme.RULE);
			g.fillRect(x, BASELINE - 5, end - x, 1);
		}
	}
}
