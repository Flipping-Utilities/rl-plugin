package com.flippingutilities.v2.ui.components;

import java.awt.Dimension;
import java.awt.Graphics2D;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import javax.swing.SwingConstants;

/**
 * One line of the item page's list: words at the left, an amount (or what is known instead) at the right. As a heading it
 * stands for a day or a longer stretch, with its arrow and its total; as a row it opens for its figures.
 */
public final class ResultLine extends PressRow
{
	private static final int ROW_H = 20;
	private static final int HEAD_H = 20;
	private static final int WHEN_W = 29;

	private final boolean heading;
	private List<Seg> left = Collections.emptyList();
	private List<Seg> right = Collections.emptyList();
	/** Null = no arrow. */
	private Boolean open;
	private Glyph glyph;
	private String when = "";

	public ResultLine(boolean heading)
	{
		this.heading = heading;
	}

	/** How long ago, in its own column before the words. */
	public void when(String when)
	{
		if (!when.equals(this.when))
		{
			this.when = when;
			repaint();
		}
	}

	/** @param glyph drawn before the words in amber (it needs a look), or null */
	public ResultLine set(Glyph glyph, List<Seg> left, List<Seg> right, Boolean open)
	{
		if (glyph != this.glyph || !left.equals(this.left) || !right.equals(this.right) || !Objects.equals(open, this.open))
		{
			this.glyph = glyph;
			this.left = left;
			this.right = right;
			this.open = open;
			repaint();
		}
		return this;
	}

	public String text()
	{
		StringBuilder sb = new StringBuilder();
		left.forEach(s -> sb.append(s.getText()));
		sb.append(right.isEmpty() ? "" : " | ");
		right.forEach(s -> sb.append(s.getText()));
		return sb.toString();
	}

	@Override
	public String accessibleText()
	{
		return (when.isEmpty() ? "" : when + " ago, ") + text().replace(" | ", ", ").replace(Seg.ARROW, "to") + (open == null ? "" : open ? ", open" : ", folded");
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, heading ? HEAD_H : ROW_H);
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		if (!heading || isHover())
		{
			g.setColor(isHover() ? Theme.HOVER : Theme.CARD);
			g.fillRect(0, 0, w, h);
		}
		int x = heading ? 0 : 6;
		if (heading && open != null)
		{
			(open ? Glyph.CHEVRON_DOWN : Glyph.CHEVRON_RIGHT).paint(g, x, 6, 8, Theme.LIGHT);
			x += 12;
		}
		if (!when.isEmpty())
		{
			Txt.paintSegs(g, Collections.singletonList(Seg.of(when, Theme.QUIET)), Theme.small(), SwingConstants.LEFT, x, 0, WHEN_W, h);
			x += WHEN_W;
		}
		if (glyph != null)
		{
			glyph.paint(g, x, (h - 11) / 2, 11, Theme.WARN);
			x += 14;
		}
		int end = w - 6;
		int rightW = Txt.width(g, right, Theme.regular());
		Txt.paintSegs(g, right, Theme.regular(), SwingConstants.RIGHT, end - rightW, 0, rightW, h);
		int leftW = Txt.width(g, left, Theme.small());
		int room = end - rightW - (rightW == 0 ? 0 : 6) - x;
		Txt.paintSegs(g, left, Theme.small(), SwingConstants.LEFT, x, 0, room, h);
		if (heading && room - leftW > 8)
		{
			g.setColor(Theme.RULE);
			g.fillRect(x + leftW + 6, h / 2, room - leftW - 6, 1);
		}
	}
}
