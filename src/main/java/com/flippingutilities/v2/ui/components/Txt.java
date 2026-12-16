package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.SwingConstants;

/**
 * One line of multi-coloured text, painted directly (no HTML, no nested labels): cheap to update every price tick.
 * Numbers can reserve a fixed width ({@link #reserve}) so a column never shifts when its value changes, and text that
 * doesn't fit is cut with an ellipsis instead of pushing neighbours. The preferred size only changes when the
 * reserved width is exceeded, so refreshes don't relayout.
 */
public class Txt extends JComponent
{
	private List<Seg> segs = Collections.emptyList();
	private int align = SwingConstants.LEFT;
	private String reserve;
	private Dimension cached;

	public Txt()
	{
		this(Theme.small(), Theme.TEXT);
	}

	public Txt(Font font, Color color)
	{
		setFont(font);
		setForeground(color);
		setOpaque(false);
	}

	public static Txt small(String text, Color color)
	{
		return new Txt(Theme.small(), color).text(text);
	}

	public static Txt regular(String text, Color color)
	{
		return new Txt(Theme.regular(), color).text(text);
	}

	public Txt align(int align)
	{
		this.align = align;
		repaint();
		return this;
	}

	public Txt right()
	{
		return align(SwingConstants.RIGHT);
	}

	/** Reserve the width of this sample (e.g. "+999.9M") so changing values never shift the layout. */
	public Txt reserve(String sample)
	{
		this.reserve = sample;
		cached = null;
		revalidate();
		return this;
	}

	public Txt text(String text)
	{
		return segs(text == null ? Collections.emptyList() : Collections.singletonList(Seg.of(text, getForeground())));
	}

	public Txt text(String text, Color color)
	{
		return segs(Collections.singletonList(Seg.of(text == null ? "" : text, color)));
	}

	public Txt segs(Seg... segs)
	{
		List<Seg> list = new ArrayList<>(segs.length);
		Collections.addAll(list, segs);
		return segs(list);
	}

	public Txt segs(List<Seg> segs)
	{
		if (segs.equals(this.segs))
		{
			return this;
		}
		this.segs = segs;
		Dimension before = cached;
		cached = null;
		if (before == null || !before.equals(getPreferredSize()))
		{
			revalidate();
		}
		repaint();
		return this;
	}

	public String plainText()
	{
		StringBuilder sb = new StringBuilder();
		for (Seg s : segs)
		{
			sb.append(s.getText());
		}
		return sb.toString();
	}

	@Override
	public void setFont(Font font)
	{
		super.setFont(font);
		cached = null;
	}

	@Override
	public Dimension getPreferredSize()
	{
		if (isPreferredSizeSet())
		{
			return super.getPreferredSize();
		}
		if (cached == null)
		{
			FontMetrics fm = getFontMetrics(getFont());
			int w = textWidth(fm);
			if (reserve != null)
			{
				w = Math.max(w, fm.stringWidth(reserve));
			}
			int h = fm.getAscent() + fm.getDescent();
			for (Seg s : segs)
			{
				if (s.getFont() != null)
				{
					FontMetrics sf = getFontMetrics(s.getFont());
					h = Math.max(h, sf.getAscent() + sf.getDescent());
				}
			}
			cached = new Dimension(w, h);
		}
		return new Dimension(cached);
	}

	@Override
	public Dimension getMinimumSize()
	{
		Dimension d = getPreferredSize();
		return new Dimension(reserve == null ? 0 : d.width, d.height);
	}

	private int textWidth(FontMetrics fm)
	{
		int w = 0;
		for (Seg s : segs)
		{
			Font f = s.fontOr(getFont());
			FontMetrics m = getFontMetrics(f);
			String t = s.getText();
			int arrows = 0;
			for (int i = t.indexOf(Seg.ARROW); i >= 0; i = t.indexOf(Seg.ARROW, i + 2))
			{
				arrows++;
			}
			w += m.stringWidth(t.replace(Seg.ARROW, "")) + arrows * Seg.ARROW_W;
		}
		return w;
	}

	@Override
	protected void paintComponent(Graphics g0)
	{
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			paintSegs(g, segs, getFont(), align, 0, 0, getWidth(), getHeight());
		}
		finally
		{
			g.dispose();
		}
	}

	/** Paints segments in a box, vertically centred, cut with an ellipsis when too wide. Used by painted rows too. */
	public static void paintSegs(Graphics2D g, List<Seg> segs, Font font, int align, int x, int y, int width, int height)
	{
		FontMetrics fm = g.getFontMetrics(font);
		int total = 0;
		for (Seg s : segs)
		{
			total += Seg.width(g, s.getText(), s.fontOr(font));
		}
		List<Seg> draw = segs;
		if (total > width)
		{
			draw = fit(g, segs, font, width);
			total = Math.min(total, width);
		}
		int baseline = y + (height - (fm.getAscent() + fm.getDescent())) / 2 + fm.getAscent();
		int cx = align == SwingConstants.RIGHT ? x + width - total : align == SwingConstants.CENTER ? x + (width - total) / 2 : x;
		for (Seg s : draw)
		{
			cx = Seg.paint(g, s.getText(), s.fontOr(font), s.getColor(), s.isStrike(), cx, baseline);
		}
	}

	/** Width of segments as painted. */
	public static int width(Graphics2D g, List<Seg> segs, Font font)
	{
		int total = 0;
		for (Seg s : segs)
		{
			total += Seg.width(g, s.getText(), s.fontOr(font));
		}
		return total;
	}

	private static List<Seg> fit(Graphics2D g, List<Seg> segs, Font font, int width)
	{
		String ell = "…";
		List<Seg> out = new ArrayList<>();
		int used = 0;
		for (Seg s : segs)
		{
			Font f = s.fontOr(font);
			int w = Seg.width(g, s.getText(), f);
			int ellW = g.getFontMetrics(f).stringWidth(ell);
			if (used + w <= width - ellW || (used + w <= width && s == segs.get(segs.size() - 1)))
			{
				out.add(s);
				used += w;
				continue;
			}
			String t = s.getText();
			int n = t.length();
			while (n > 0 && used + Seg.width(g, t.substring(0, n), f) + ellW > width)
			{
				n--;
			}
			String cut = t.substring(0, n);
			if (cut.endsWith("-"))
			{
				cut = cut.substring(0, cut.length() - 1); // never leave half an arrow
			}
			out.add(s.withText(cut.replaceAll("\\s+$", "") + ell));
			break;
		}
		return out;
	}
}
