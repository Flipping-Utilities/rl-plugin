package com.flippingutilities.v2.ui.components;

import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.util.ArrayList;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.SwingConstants;

/** "Slots  6/8 active ———" : a title, a dim note, an optional right text, and a rule filling the rest. */
public class SectionHeader extends JComponent
{
	private String title;
	private String note;
	private String right;
	private Glyph noteGlyph;

	public SectionHeader(String title)
	{
		this.title = title;
		setFont(Theme.regular());
	}

	public SectionHeader set(String title, String note)
	{
		this.title = title;
		this.note = note;
		repaint();
		return this;
	}

	public SectionHeader note(String note)
	{
		this.note = note;
		repaint();
		return this;
	}

	/** A glyph after the note ("recent + ★"). */
	public SectionHeader noteGlyph(Glyph glyph)
	{
		this.noteGlyph = glyph;
		return this;
	}

	public SectionHeader right(String right)
	{
		this.right = right;
		repaint();
		return this;
	}

	public String text()
	{
		return title + (note == null ? "" : " " + note) + (right == null ? "" : " " + right);
	}

	@Override
	public Dimension getPreferredSize()
	{
		FontMetrics fm = getFontMetrics(getFont());
		return new Dimension(0, fm.getAscent() + fm.getDescent() + 4);
	}

	@Override
	protected void paintComponent(Graphics g0)
	{
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			int h = getHeight();
			List<Seg> segs = new ArrayList<>();
			segs.add(Seg.of(title, Theme.LIGHT));
			if (note != null)
			{
				segs.add(Seg.of("  " + note, Theme.DIM, Theme.small()));
			}
			int x = Txt.width(g, segs, getFont());
			Txt.paintSegs(g, segs, getFont(), SwingConstants.LEFT, 0, 2, x + 1, h - 2);
			if (noteGlyph != null)
			{
				noteGlyph.paint(g, x + 3, (h - 9) / 2 + 1, 10, Theme.STAR);
				x += 14;
			}
			int end = getWidth();
			if (right != null)
			{
				List<Seg> r = new ArrayList<>();
				r.add(Seg.of(right, Theme.DIM, Theme.small()));
				int rw = Txt.width(g, r, Theme.small());
				Txt.paintSegs(g, r, Theme.small(), SwingConstants.RIGHT, end - rw, 2, rw, h - 2);
				end -= rw + 6;
			}
			if (end > x + 6)
			{
				g.setColor(Theme.RULE);
				g.drawLine(x + 6, h / 2 + 1, end, h / 2 + 1);
			}
		}
		finally
		{
			g.dispose();
		}
	}
}
