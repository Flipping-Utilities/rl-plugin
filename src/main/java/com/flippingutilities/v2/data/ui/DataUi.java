package com.flippingutilities.v2.data.ui;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.FontManager;

/**
 * Colours, fonts and the few components of the Data screen, matching the approved 2.0 mockups (scratch/v2-poc/ux,
 * rl.css). Same values as the W5 sidebar's Theme, so the screen can move onto those components once W5 lands.
 */
final class DataUi
{
	static final Color BG = ColorScheme.DARK_GRAY_COLOR;            // #282828
	static final Color CARD = ColorScheme.DARKER_GRAY_COLOR;        // #1e1e1e
	static final Color EDGE = new Color(0x19, 0x19, 0x19);
	static final Color RULE = new Color(0x3a, 0x3a, 0x3a);
	static final Color HOVER = ColorScheme.DARKER_GRAY_HOVER_COLOR; // #3c3c3c
	static final Color LIGHT = ColorScheme.LIGHT_GRAY_COLOR;        // #a5a5a5
	static final Color TEXT = new Color(0xdc, 0xdc, 0xdc);
	/** Passes WCAG AA (4.5:1) for small text on BG and CARD, like the sidebar's Theme.DIM. */
	static final Color DIM = new Color(0xb0, 0xb0, 0xb0);
	/** Information and links: the sidebar's one blue (Theme.INFO). */
	static final Color BLUE = new Color(0x7f, 0xb2, 0xff);
	static final Color GREEN = ColorScheme.GRAND_EXCHANGE_PRICE;    // #6ee16e
	static final Color YELLOW = ColorScheme.GRAND_EXCHANGE_ALCH;    // #f0cf7b
	static final Color RED = new Color(0xff, 0x63, 0x47);
	static final Color ORANGE = ColorScheme.BRAND_ORANGE;
	static final Color PRIMARY_BG = new Color(0x2b, 0x4a, 0x6e);
	static final Color PRIMARY_EDGE = new Color(0x45, 0x6f, 0xa0);
	static final Color WARN_BG = new Color(0x5a, 0x2a, 0x2a);
	static final Color WARN_EDGE = new Color(0x7a, 0x38, 0x38);
	static final Color GHOST_EDGE = new Color(0x44, 0x44, 0x44);
	static final Color BANNER_BG = new Color(0x3b, 0x34, 0x24);
	static final Color BANNER_EDGE = new Color(0x6b, 0x5a, 0x2c);
	static final Color INFO_BG = new Color(0x1e, 0x27, 0x33);
	static final Color INFO_EDGE = new Color(0x35, 0x54, 0x6a);
	/** Disabled controls only (about 3:1, below the text greys): a disabled button never looks pressable. */
	static final Color DISABLED = new Color(0x6e, 0x6e, 0x6e);
	static final Color TOAST_BG = new Color(0x30, 0x30, 0x30);
	static final int PAD = 6;
	static final int WIDTH = 225;

	private DataUi()
	{
	}

	static Font small()
	{
		return FontManager.getRunescapeSmallFont();
	}

	static Font regular()
	{
		return FontManager.getRunescapeFont();
	}

	static Font bold()
	{
		return FontManager.getRunescapeBoldFont();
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

	/** Text wrapped to {@code width} px (the sidebar width is fixed, so lines are measured once). */
	static JComponent text(String text, Color color, int width)
	{
		return left(new WrapText(text, small(), color, width));
	}

	/** Word-wrapped text with a known width: exact height in any layout, no HTML. */
	static final class WrapText extends JComponent
	{
		/** About 1.25x line height with the RuneScape small font, as in the sidebar. */
		private static final int LINE_GAP = 1;
		private final java.util.List<String> lines = new java.util.ArrayList<>();
		private final int width;

		WrapText(String text, Font font, Color color, int width)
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

	static String escape(String s)
	{
		return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
	}

	/** Section title with the rule after it (rl.css .sect). */
	static JComponent section(String title)
	{
		JPanel p = new JPanel(new BorderLayout(6, 0));
		p.setOpaque(false);
		JLabel l = label(title, regular(), LIGHT);
		p.add(l, BorderLayout.WEST);
		JComponent rule = new JComponent()
		{
			@Override
			protected void paintComponent(Graphics g)
			{
				g.setColor(RULE);
				int y = getHeight() / 2 + 1;
				g.drawLine(0, y, getWidth(), y);
			}
		};
		p.add(rule, BorderLayout.CENTER);
		p.setBorder(new EmptyBorder(8, 0, 3, 0));
		return fill(p);
	}

	/**
	 * A folding section header: "Title  status  ›" on one line, the whole row clickable; the chevron points down when
	 * the section is open. The status is the section's state in one or two words.
	 */
	static JComponent foldHeader(String title, String status, Color statusColor, boolean open, Runnable toggle)
	{
		JPanel p = new JPanel(new BorderLayout(6, 0));
		p.setOpaque(true);
		p.setBackground(CARD);
		p.setBorder(new EmptyBorder(5, PAD, 5, PAD));
		p.add(label(title, regular(), TEXT), BorderLayout.WEST);
		JPanel east = new JPanel(new BorderLayout(5, 0));
		east.setOpaque(false);
		if (status != null)
		{
			JLabel st = label(status, small(), statusColor);
			st.setHorizontalAlignment(JLabel.RIGHT);
			east.add(st, BorderLayout.CENTER);
		}
		east.add(new JLabel((open ? com.flippingutilities.v2.ui.components.Glyph.CHEVRON_DOWN
			: com.flippingutilities.v2.ui.components.Glyph.CHEVRON_RIGHT).icon(9, LIGHT)), BorderLayout.EAST);
		p.add(east, BorderLayout.EAST);
		p.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
		p.setToolTipText(open ? "Hide" : "Show");
		p.addMouseListener(new java.awt.event.MouseAdapter()
		{
			@Override
			public void mouseEntered(java.awt.event.MouseEvent e)
			{
				p.setBackground(HOVER);
			}

			@Override
			public void mouseExited(java.awt.event.MouseEvent e)
			{
				p.setBackground(CARD);
			}

			@Override
			public void mouseReleased(java.awt.event.MouseEvent e)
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
		JLabel l = label(text, small(), TEXT);
		l.setBorder(new EmptyBorder(3, 0, 1, 0));
		return l;
	}

	/** A card (rl.css .card): dark block, 5/6 px padding. */
	static JPanel card()
	{
		JPanel p = stack(CARD);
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
		p.add(label(key, small(), LIGHT), BorderLayout.WEST);
		JLabel v = label(value, small(), valueColor);
		v.setHorizontalAlignment(JLabel.RIGHT);
		p.add(v, BorderLayout.EAST);
		return fill(p);
	}

	enum Style
	{
		PRIMARY, NORMAL, WARN, LINK
	}

	/** The mockups' flat buttons. Disabled ones show {@code disabledReason} as their tooltip. */
	static final class Button extends JComponent
	{
		private final String text;
		private final Style style;
		private Runnable action = () -> { };
		private boolean hover;

		Button(String text, Style style)
		{
			this.text = text;
			this.style = style;
			setFont(small());
			setAlignmentX(Component.LEFT_ALIGNMENT);
			setFocusable(true);
			setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
			addMouseListener(new MouseAdapter()
			{
				@Override
				public void mouseEntered(MouseEvent e)
				{
					hover = true;
					repaint();
				}

				@Override
				public void mouseExited(MouseEvent e)
				{
					hover = false;
					repaint();
				}

				@Override
				public void mouseReleased(MouseEvent e)
				{
					if (isEnabled() && contains(e.getPoint()))
					{
						action.run();
					}
				}
			});
			addKeyListener(new KeyAdapter()
			{
				@Override
				public void keyPressed(KeyEvent e)
				{
					if (isEnabled() && (e.getKeyCode() == KeyEvent.VK_ENTER || e.getKeyCode() == KeyEvent.VK_SPACE))
					{
						action.run();
					}
				}
			});
		}

		Button onClick(Runnable r)
		{
			this.action = r;
			return this;
		}

		Button disabled(String reason)
		{
			setEnabled(reason == null);
			setToolTipText(reason);
			setCursor(Cursor.getPredefinedCursor(reason == null ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
			return this;
		}

		@Override
		public Dimension getPreferredSize()
		{
			FontMetrics fm = getFontMetrics(getFont());
			int w = fm.stringWidth(text) + (style == Style.LINK ? 0 : 16);
			return new Dimension(w, style == Style.LINK ? fm.getHeight() : 22);
		}

		@Override
		public Dimension getMaximumSize()
		{
			return getPreferredSize();
		}

		@Override
		protected void paintComponent(Graphics g0)
		{
			Graphics2D g = (Graphics2D) g0.create();
			g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_OFF);
			boolean on = isEnabled();
			Color fg;
			if (style == Style.LINK)
			{
				// links are light, underlined text (one link style everywhere); orange stays for the selection
				fg = !on ? DISABLED : hover ? new Color(0xb0, 0xd0, 0xff) : BLUE;
			}
			else
			{
				Color bg;
				Color edge;
				switch (style)
				{
					case PRIMARY:
						bg = PRIMARY_BG;
						edge = PRIMARY_EDGE;
						fg = Color.WHITE;
						break;
					case WARN:
						bg = WARN_BG;
						edge = WARN_EDGE;
						fg = new Color(0xff, 0xd0, 0xc8);
						break;
					default:
						bg = CARD;
						edge = GHOST_EDGE;
						fg = TEXT;
				}
				if (!on)
				{
					bg = CARD;
					edge = RULE; // disabled looks disabled, even for a destructive button: no fill, faint text
					fg = DISABLED;
				}
				else if (hover)
				{
					bg = bg.brighter();
				}
				g.setColor(bg);
				g.fillRect(0, 0, getWidth(), getHeight());
				g.setColor(isFocusOwner() ? ORANGE : edge);
				g.setStroke(new BasicStroke(1));
				g.drawRect(0, 0, getWidth() - 1, getHeight() - 1);
			}
			g.setFont(getFont());
			g.setColor(fg);
			FontMetrics fm = g.getFontMetrics();
			int x = style == Style.LINK ? 0 : (getWidth() - fm.stringWidth(text)) / 2;
			int y = (getHeight() - fm.getHeight()) / 2 + fm.getAscent();
			g.drawString(text, x, y);
			if (style == Style.LINK && on)
			{
				g.drawLine(x, y + 1, x + fm.stringWidth(text) - 1, y + 1);
			}
			g.dispose();
		}
	}

	static Button button(String text, Style style)
	{
		return new Button(text, style);
	}
}
