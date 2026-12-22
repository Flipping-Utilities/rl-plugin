package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.IntUnaryOperator;
import javax.swing.SwingConstants;

/**
 * "! Needs a look 2 ———— if filled": what a group of rows is and how many there are, a note next to it, and at the right
 * a caption for the figures below or the headings of a table's columns, so the rows don't repeat them. With a press
 * action it folds its group.
 */
public class GroupHeader extends PressRow
{
	private static final int HEIGHT = 16;
	private static final int BASELINE = 13;

	/** A heading that is a component of its own (it sorts), and how far it ends from the right edge at a given width. */
	private static final class Column
	{
		final Component component;
		final IntUnaryOperator right;

		Column(Component component, IntUnaryOperator right)
		{
			this.component = component;
			this.right = right;
		}
	}

	private final Glyph glyph;
	private final Color color;
	private final String title;
	private String count = "";
	private String note;
	/** A second thing to know, as strong as the title ("2 free slots"), with its shape; null = none. */
	private Glyph extraGlyph;
	private String extra;
	private String caption;
	private int captionRight;
	/** Free pixels above, between this group and the one before. */
	private int air;
	private final List<Column> columns = new ArrayList<>();
	/** Null = doesn't fold. */
	private Boolean open;

	/** @param glyph drawn before the title, or null */
	public GroupHeader(Glyph glyph, String title, Color color)
	{
		this.glyph = glyph;
		this.title = title;
		this.color = color;
	}

	public GroupHeader count(long n)
	{
		String c = String.valueOf(n);
		if (!c.equals(count))
		{
			count = c;
			repaint();
		}
		return this;
	}

	/** Small words after the count ("2 free slots", "on Novitas"), or null. */
	public GroupHeader note(String note)
	{
		if (!Objects.equals(note, this.note))
		{
			this.note = note;
			repaint();
		}
		return this;
	}

	/** Something the player can act on, next to the title and just as bright; a null glyph takes it away. */
	public GroupHeader extra(Glyph glyph, String text)
	{
		if (glyph != extraGlyph || !Objects.equals(text, extra))
		{
			extraGlyph = glyph;
			extra = text;
			repaint();
		}
		return this;
	}

	/** What the figures below are; ends {@code right} px before the right edge. Left out when there is no room. */
	public GroupHeader caption(String caption, int right)
	{
		if (!Objects.equals(caption, this.caption))
		{
			this.caption = caption;
			captionRight = right;
			repaint();
		}
		return this;
	}

	public GroupHeader air(int air)
	{
		if (air != this.air)
		{
			this.air = air;
			revalidate();
			repaint();
		}
		return this;
	}

	/** Adds a heading as wide as it prefers. */
	public GroupHeader column(Component heading, IntUnaryOperator right)
	{
		columns.add(new Column(heading, right));
		add(heading);
		return this;
	}

	/** Shows the fold arrow. */
	public GroupHeader open(boolean open)
	{
		if (this.open == null || this.open != open)
		{
			this.open = open;
			repaint();
		}
		return this;
	}

	public String text()
	{
		return title + (count.isEmpty() ? "" : " " + count) + (note == null ? "" : " " + note) + (extraGlyph == null ? "" : ", " + extra);
	}

	@Override
	public String accessibleText()
	{
		return text() + (caption == null ? "" : ", " + caption) + (open == null ? "" : open ? ", shown" : ", folded");
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, HEIGHT + air);
	}

	@Override
	public void doLayout()
	{
		for (Column c : columns)
		{
			int w = c.component.getPreferredSize().width;
			// the air above belongs to what can be pressed
			c.component.setBounds(getWidth() - c.right.applyAsInt(getWidth()) - w, 0, w, getHeight());
		}
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		g.translate(0, air);
		int x = 0;
		if (glyph != null)
		{
			glyph.paint(g, x, 1, 11, color);
			x += 15;
		}
		List<Seg> text = new ArrayList<>(Arrays.asList(Seg.of(title, isHover() ? Theme.TEXT : color),
			Seg.of(count.isEmpty() ? "" : " " + count, Theme.TEXT)));
		if (note != null)
		{
			text.add(Seg.of("   " + note, Theme.DETAIL, Theme.small()));
		}
		int textW = Txt.width(g, text, Theme.regular());
		Txt.paintSegs(g, text, Theme.regular(), SwingConstants.LEFT, x, BASELINE - 14, textW + 1, 16);
		x += textW + 6;
		if (open != null)
		{
			(open ? Glyph.CHEVRON_DOWN : Glyph.CHEVRON_RIGHT).paint(g, x - 1, 3, 8, Theme.TEXT);
			x += 12;
		}
		if (extraGlyph != null)
		{
			extraGlyph.paint(g, x + 4, 1, 11, Theme.TEXT);
			x = Seg.of(extra, Theme.TEXT).paint(g, Theme.regular(), x + 19, BASELINE) + 6;
		}
		int end = w;
		for (Column c : columns)
		{
			end = c.component.isVisible() ? Math.min(end, c.component.getX() - 6) : end;
		}
		if (caption != null)
		{
			List<Seg> s = Collections.singletonList(Seg.of(caption, Theme.DETAIL));
			int captionW = Txt.width(g, s, Theme.small());
			int cx = w - captionRight - captionW;
			if (cx >= x)
			{
				s.get(0).paint(g, Theme.small(), cx, BASELINE);
				end = cx - 6;
			}
		}
		if (end - x > 6)
		{
			g.setColor(Theme.RULE);
			g.fillRect(x, 7, end - x, 1);
		}
	}
}
