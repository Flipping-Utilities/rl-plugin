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
import javax.swing.SwingUtilities;

/**
 * Wrapped multi-coloured text (explanations, What's new bullets, "what we saw"). The height follows the width it gets:
 * after the first layout it re-measures and asks for one more layout if the line count changed.
 */
public class WrapText extends JComponent
{
	private static final int FALLBACK_WIDTH = 210;

	private List<Seg> segs = Collections.emptyList();
	/** Extra pixels between lines: about 1.25x line height with the RuneScape small font, so paragraphs breathe. */
	public static final int LINE_GAP = 3;
	/** A no-break space: drawn as a space, never a line break ("profit" + NBSP + "+73.0M" stays on one line). */
	public static final char NBSP = '\u00a0';

	private int lineGap = LINE_GAP;
	private int laidOutWidth = -1;
	private int lines = 1;
	/** Bullet: a dot before the first line, later lines indented. */
	private boolean bullet;

	public WrapText(Font font, Color color)
	{
		setFont(font);
		setForeground(color);
		setOpaque(false);
	}

	public static WrapText small(String text, Color color)
	{
		WrapText t = new WrapText(Theme.small(), color);
		t.rich(text);
		return t;
	}

	/** Pixels between wrapped lines (default {@link #LINE_GAP}). */
	public WrapText lineGap(int gap)
	{
		this.lineGap = gap;
		laidOutWidth = -1;
		revalidate();
		return this;
	}

	public WrapText bullet(boolean bullet)
	{
		this.bullet = bullet;
		return this;
	}

	/** Text with {Name} markers. */
	public WrapText rich(String text)
	{
		return segs(Seg.rich(text, getForeground()));
	}

	public WrapText segs(List<Seg> segs)
	{
		if (!segs.equals(this.segs))
		{
			this.segs = segs;
			laidOutWidth = -1;
			revalidate();
			repaint();
		}
		return this;
	}

	public String plainText()
	{
		StringBuilder sb = new StringBuilder();
		segs.forEach(s -> sb.append(s.getText()));
		return sb.toString();
	}

	private int indent()
	{
		return bullet ? 10 : 0;
	}

	@Override
	public Dimension getPreferredSize()
	{
		int width = getWidth() > 0 ? getWidth() : FALLBACK_WIDTH;
		if (width != laidOutWidth)
		{
			lines = Math.max(1, layout(width).size());
			laidOutWidth = width;
		}
		return new Dimension(0, lines * (ascent() + descent() + lineGap));
	}

	/**
	 * The tallest ascent of the base font and every segment font: a bold or regular-size segment ("1.87B" in a
	 * small-font banner) is taller than the base font, and measuring only the base font cut its top off.
	 */
	private int ascent()
	{
		int a = getFontMetrics(getFont()).getAscent();
		for (Seg s : segs)
		{
			if (s.getFont() != null)
			{
				a = Math.max(a, getFontMetrics(s.getFont()).getAscent());
			}
		}
		return a;
	}

	private int descent()
	{
		int d = getFontMetrics(getFont()).getDescent();
		for (Seg s : segs)
		{
			if (s.getFont() != null)
			{
				d = Math.max(d, getFontMetrics(s.getFont()).getDescent());
			}
		}
		return d;
	}

	@Override
	public Dimension getMaximumSize()
	{
		return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
	}

	@Override
	public void setBounds(int x, int y, int w, int h)
	{
		boolean widthChanged = w != getWidth();
		super.setBounds(x, y, w, h);
		if (widthChanged && w > 0)
		{
			int before = lines;
			lines = Math.max(1, layout(w).size());
			laidOutWidth = w;
			if (lines != before)
			{
				SwingUtilities.invokeLater(this::revalidate);
			}
		}
	}

	/** Words with their segment, broken into lines that fit the width. */
	private List<List<Seg>> layout(int width)
	{
		FontMetrics base = getFontMetrics(getFont());
		int avail = Math.max(20, width - indent());
		List<List<Seg>> out = new ArrayList<>();
		List<Seg> line = new ArrayList<>();
		// widths of the pieces on the line, and whether each is glued to the next (no space between: a word split
		// across two coloured segments, or joined with a no-break space as in "profit" + NBSP + "+73.0M")
		List<Integer> widths = new ArrayList<>();
		List<Boolean> glued = new ArrayList<>();
		int used = 0;
		for (Seg s : segs)
		{
			Font f = s.fontOr(getFont());
			FontMetrics fm = getFontMetrics(f);
			String[] words = s.getText().split("(?<= )");
			for (String word : words)
			{
				boolean glue = !word.endsWith(" ");
				word = word.replace(NBSP, ' ');
				int arrows = word.contains(Seg.ARROW) ? 1 : 0;
				int w = fm.stringWidth(word.replace(Seg.ARROW, "")) + arrows * Seg.ARROW_W;
				if (used + w > avail && used > 0 && !word.trim().isEmpty())
				{
					// pieces glued to this word move down with it (unless that would empty the line)
					int keep = line.size();
					while (keep > 1 && glued.get(keep - 1))
					{
						keep--;
					}
					List<Seg> carry = new ArrayList<>(line.subList(keep, line.size()));
					List<Integer> carryW = new ArrayList<>(widths.subList(keep, widths.size()));
					List<Boolean> carryG = new ArrayList<>(glued.subList(keep, glued.size()));
					out.add(new ArrayList<>(line.subList(0, keep)));
					line = carry;
					widths = carryW;
					glued = carryG;
					used = 0;
					for (int cw : widths)
					{
						used += cw;
					}
					if (line.isEmpty())
					{
						word = word.replaceAll("^\\s+", "");
					}
				}
				line.add(s.withText(word));
				widths.add(w);
				glued.add(glue);
				used += w;
			}
		}
		if (!line.isEmpty())
		{
			out.add(line);
		}
		return out;
	}

	@Override
	protected void paintComponent(Graphics g0)
	{
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			int ascent = ascent();
			int lineH = ascent + descent() + lineGap;
			int y = 0;
			boolean first = true;
			for (List<Seg> line : layout(getWidth()))
			{
				int x = indent();
				if (bullet && first)
				{
					g.setColor(getForeground());
					g.fillOval(2, y + lineH / 2 - 2, 4, 4);
				}
				int baseline = y + ascent;
				for (Seg s : line)
				{
					x = Seg.paint(g, s.getText(), s.fontOr(getFont()), s.getColor(), s.isStrike(), x, baseline);
				}
				y += lineH;
				first = false;
			}
		}
		finally
		{
			g.dispose();
		}
	}
}
