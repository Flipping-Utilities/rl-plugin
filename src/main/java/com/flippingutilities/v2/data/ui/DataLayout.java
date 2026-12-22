package com.flippingutilities.v2.data.ui;

import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.Theme;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;

/**
 * Layout helpers of the Data screen: vertical box stacks at a fixed width, measured once. Colours, fonts and buttons
 * are the sidebar's ({@link Theme}, {@link FlatButton}), so the two never drift apart.
 */
final class DataLayout
{
	static final int PAD = Theme.PAD;
	static final int WIDTH = 225;

	private DataLayout()
	{
	}

	/** A vertical stack that fills the width. */
	static JPanel stack(Color bg)
	{
		JPanel p = new JPanel();
		p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
		p.setBackground(bg);
		p.setOpaque(bg != null);
		return p;
	}

	static JPanel row(Color bg, int gap)
	{
		JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, gap, 0));
		p.setBackground(bg);
		p.setOpaque(bg != null);
		return p;
	}

	static <T extends JComponent> T left(T c)
	{
		c.setAlignmentX(Component.LEFT_ALIGNMENT);
		return c;
	}

	/** Grows only in width. */
	static <T extends JComponent> T fill(T c)
	{
		left(c);
		c.setMaximumSize(new Dimension(Integer.MAX_VALUE, c.getPreferredSize().height));
		return c;
	}

	static JLabel label(String text, Font font, Color color)
	{
		JLabel l = new JLabel(text);
		l.setFont(font);
		l.setForeground(color);
		return left(l);
	}

	/** Text wrapped to {@code width} px (the screen width is fixed, so lines are measured once). */
	static JComponent text(String text, Color color, int width)
	{
		return left(new FixedWrapText(text, Theme.small(), color, width));
	}

	/**
	 * Word-wrapped text at a known width: an exact height in a box layout, no HTML. (The sidebar's WrapText follows
	 * the width its parent gives it; this screen's boxes take their width from their children, so it can't.)
	 */
	static final class FixedWrapText extends JComponent
	{
		private static final int LINE_GAP = 1;
		private final java.util.List<String> lines = new java.util.ArrayList<>();
		private final int width;

		FixedWrapText(String text, Font font, Color color, int width)
		{
			this.width = width;
			setFont(font);
			setForeground(color);
			FontMetrics fm = getFontMetrics(font);
			for (String paragraph : (text == null ? "" : text).split("\n"))
			{
				StringBuilder line = new StringBuilder();
				for (String word : paragraph.split(" "))
				{
					String next = line.length() == 0 ? word : line + " " + word;
					if (line.length() > 0 && fm.stringWidth(next) > width)
					{
						lines.add(line.toString());
						line = new StringBuilder(word);
					}
					else
					{
						line = new StringBuilder(next);
					}
				}
				lines.add(line.toString());
			}
		}

		String text()
		{
			return String.join(" ", lines);
		}

		@Override
		public Dimension getPreferredSize()
		{
			FontMetrics fm = getFontMetrics(getFont());
			return new Dimension(width, lines.size() * (fm.getHeight() + LINE_GAP) + 2 - LINE_GAP);
		}

		@Override
		public Dimension getMaximumSize()
		{
			return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
		}

		@Override
		protected void paintComponent(Graphics g0)
		{
			Graphics2D g = (Graphics2D) g0.create();
			g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_OFF);
			g.setFont(getFont());
			g.setColor(getForeground());
			FontMetrics fm = g.getFontMetrics();
			int y = fm.getAscent();
			for (String l : lines)
			{
				g.drawString(l, 0, y);
				y += fm.getHeight() + LINE_GAP;
			}
			g.dispose();
		}
	}

	/**
	 * A folding section header: "Title  status  ›" on one line, the whole row clickable; the chevron points down when
	 * the section is open. The status is the section's state in one or two words.
	 */
	static JComponent foldHeader(String title, String status, Color statusColor, boolean open, Runnable toggle)
	{
		JPanel p = new JPanel(new BorderLayout(6, 0));
		p.setOpaque(true);
		p.setBackground(Theme.CARD);
		p.setBorder(new EmptyBorder(5, PAD, 5, PAD));
		p.add(label(title, Theme.regular(), Theme.TEXT), BorderLayout.WEST);
		JPanel east = new JPanel(new BorderLayout(5, 0));
		east.setOpaque(false);
		if (status != null)
		{
			JLabel st = label(status, Theme.small(), statusColor);
			st.setHorizontalAlignment(JLabel.RIGHT);
			east.add(st, BorderLayout.CENTER);
		}
		east.add(new JLabel((open ? Glyph.CHEVRON_DOWN : Glyph.CHEVRON_RIGHT).icon(9, Theme.LIGHT)), BorderLayout.EAST);
		p.add(east, BorderLayout.EAST);
		p.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
		p.setToolTipText(open ? "Hide" : "Show");
		p.addMouseListener(new MouseAdapter()
		{
			@Override
			public void mouseEntered(MouseEvent e)
			{
				p.setBackground(Theme.HOVER);
			}

			@Override
			public void mouseExited(MouseEvent e)
			{
				p.setBackground(Theme.CARD);
			}

			@Override
			public void mouseReleased(MouseEvent e)
			{
				toggle.run();
			}
		});
		JPanel wrap = new JPanel(new BorderLayout());
		wrap.setOpaque(false);
		wrap.setBorder(new EmptyBorder(6, 0, open ? 1 : 0, 0));
		wrap.add(p, BorderLayout.CENTER);
		return fill(wrap);
	}

	/** A sub-heading inside a card: near-white, a little space above, so it reads as a title without a colour. */
	static JComponent subhead(String text)
	{
		JLabel l = label(text, Theme.small(), Theme.TEXT);
		l.setBorder(new EmptyBorder(3, 0, 1, 0));
		return l;
	}

	/** A card (rl.css .card): dark block, 5/6 px padding. */
	static JPanel card()
	{
		JPanel p = stack(Theme.CARD);
		p.setBorder(new EmptyBorder(5, PAD, 6, PAD));
		return left(p);
	}

	/** A card with a 1 px coloured edge (banner/info). */
	static JPanel card(Color bg, Color edge)
	{
		JPanel p = stack(bg);
		p.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(edge), new EmptyBorder(4, 5, 5, 5)));
		return left(p);
	}

	static JComponent gap(int h)
	{
		JPanel p = new JPanel();
		p.setOpaque(false);
		p.setPreferredSize(new Dimension(1, h));
		p.setMaximumSize(new Dimension(Integer.MAX_VALUE, h));
		return left(p);
	}

	/**
	 * Key/value line: grey key, value on the right. Labels are grey everywhere (sidebar too); amber is kept for things
	 * that need attention and orange for the selection, so neither loses its meaning.
	 */
	static JComponent kv(String key, String value, Color valueColor)
	{
		JPanel p = new JPanel(new BorderLayout(4, 0));
		p.setOpaque(false);
		p.add(label(key, Theme.small(), Theme.LIGHT), BorderLayout.WEST);
		JLabel v = label(value, Theme.small(), valueColor);
		v.setHorizontalAlignment(JLabel.RIGHT);
		p.add(v, BorderLayout.EAST);
		return fill(p);
	}

	/**
	 * The sidebar's button in this screen's box layout: the small font, 22 px tall, and never wider than its text
	 * (a box layout would stretch it).
	 */
	static FlatButton button(String text, FlatButton.Style style)
	{
		FlatButton b = new BoxButton(text, style);
		b.setFont(Theme.small());
		left(b);
		if (style != FlatButton.Style.LINK)
		{
			FontMetrics fm = b.getFontMetrics(b.getFont());
			b.setPreferredSize(new Dimension(fm.stringWidth(text) + 16, 22));
		}
		return b;
	}

	/** A button a box layout never stretches, even when wrapped in {@link #fill}. */
	private static final class BoxButton extends FlatButton
	{
		BoxButton(String text, Style style)
		{
			super(text, style);
		}

		@Override
		public Dimension getMaximumSize()
		{
			return getPreferredSize();
		}
	}
}
