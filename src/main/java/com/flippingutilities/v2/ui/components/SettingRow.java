package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import javax.swing.SwingConstants;

/**
 * "Backup and data / Restore, spreadsheet, delete >": something to do or to set, and what it holds or how it does. A
 * press opens its page, or what belongs to it right under the row ({@link #open}). A title that ends with "…" asks for more in a
 * window of its own: no arrow.
 */
public final class SettingRow extends PressRow
{
	private static final int H = 36;
	private static final int CHEVRON = 9;

	private final String title;
	private Glyph glyph;
	private String state;
	private Color color = Theme.LIGHT;
	/** Null: it opens a page. */
	private Boolean open;
	private boolean leaves;
	private boolean off;

	public SettingRow(String title, String state, Runnable action)
	{
		this.title = title;
		this.state = state;
		onPress(action);
	}

	/** What is behind it, or how it does; the shape comes before it (null: none). */
	public SettingRow state(Glyph glyph, String state, Color color)
	{
		if (glyph != this.glyph || !Objects.equals(state, this.state) || !color.equals(this.color))
		{
			this.glyph = glyph;
			this.state = state;
			this.color = color;
			repaint();
		}
		return this;
	}

	/** It unfolds something under it: whether that shows. */
	public SettingRow open(boolean open)
	{
		if (this.open == null || this.open != open)
		{
			this.open = open;
			repaint();
		}
		return this;
	}

	/** It opens the browser. */
	public SettingRow leaves()
	{
		leaves = true;
		return this;
	}

	/** Can't be pressed now. It keeps the keyboard's focus: most often it only waits for something to end. */
	public SettingRow off(boolean off)
	{
		if (off != this.off)
		{
			this.off = off;
			setCursor(Cursor.getPredefinedCursor(off ? Cursor.DEFAULT_CURSOR : Cursor.HAND_CURSOR));
			repaint();
		}
		return this;
	}

	public boolean isOff()
	{
		return off;
	}

	public String state()
	{
		return state;
	}

	@Override
	public void press()
	{
		if (!off)
		{
			super.press();
		}
	}

	@Override
	public String accessibleText()
	{
		return title + ": " + state + (off ? ", not available" : open == null ? "" : open ? ", shown" : ", folded")
			+ (leaves ? ", opens your browser" : "");
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, H);
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		g.setColor(isHover() && !off ? Theme.HOVER : Theme.CARD);
		g.fillRect(0, 0, w, h);
		int right = w - CHEVRON - 12;
		List<Seg> name = Collections.singletonList(Seg.of(title, off ? Theme.QUIET : Theme.TEXT));
		Txt.paintSegs(g, name, Theme.regular(), SwingConstants.LEFT, 7, 2, right - 7, 17);
		int x = 7;
		if (glyph != null)
		{
			glyph.paint(g, x, 20, 11, color);
			x += 15;
		}
		Txt.paintSegs(g, Collections.singletonList(Seg.of(state, color)), Theme.small(), SwingConstants.LEFT, x, 18, right - x, 15);
		if (!off && !title.endsWith("…"))
		{
			Glyph mark = leaves ? Glyph.LEAVES : open != null && open ? Glyph.CHEVRON_DOWN : Glyph.CHEVRON_RIGHT;
			mark.paint(g, w - CHEVRON - 7, (h - CHEVRON) / 2, CHEVRON, Theme.LIGHT);
		}
	}
}
