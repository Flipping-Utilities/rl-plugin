package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import javax.accessibility.AccessibleContext;
import javax.swing.JComponent;
import javax.swing.SwingConstants;

/** The mockups' buttons: primary (green), normal, ghost, warn, or a plain orange link. Keyboard and focus aware. */
public class FlatButton extends JComponent
{
	public enum Style
	{
		PRIMARY,
		NORMAL,
		GHOST,
		/** A compact secondary action inside a card: no fill, a visible grey outline, bright text. */
		OUTLINE,
		WARN,
		LINK
	}

	private String text;
	private Style style;
	private Runnable action = () -> { };
	private boolean hover;
	private boolean focused;
	private int align = SwingConstants.CENTER;

	public FlatButton(String text, Style style)
	{
		this.text = text;
		this.style = style;
		setFont(style == Style.LINK ? Theme.regular() : Theme.small());
		setFocusable(true);
		setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		MouseAdapter mouse = new MouseAdapter()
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
				if (isEnabled() && contains(e.getPoint()) && e.getButton() == MouseEvent.BUTTON1)
				{
					action.run();
				}
			}
		};
		addMouseListener(mouse);
		addKeyListener(new KeyAdapter()
		{
			@Override
			public void keyPressed(KeyEvent e)
			{
				if (isEnabled() && (e.getKeyCode() == KeyEvent.VK_ENTER || e.getKeyCode() == KeyEvent.VK_SPACE))
				{
					action.run();
					e.consume();
				}
			}
		});
		addFocusListener(new FocusAdapter()
		{
			@Override
			public void focusGained(FocusEvent e)
			{
				focused = true;
				repaint();
			}

			@Override
			public void focusLost(FocusEvent e)
			{
				focused = false;
				repaint();
			}
		});
	}

	public static FlatButton primary(String text, Runnable action)
	{
		return new FlatButton(text, Style.PRIMARY).onClick(action);
	}

	public static FlatButton ghost(String text, Runnable action)
	{
		return new FlatButton(text, Style.GHOST).onClick(action);
	}

	public static FlatButton outline(String text, Runnable action)
	{
		return new FlatButton(text, Style.OUTLINE).onClick(action);
	}

	public static FlatButton normal(String text, Runnable action)
	{
		return new FlatButton(text, Style.NORMAL).onClick(action);
	}

	private Color linkColor;

	/** A link in a role colour other than the info blue (an amber "1 missing buy": needs a look). */
	public FlatButton linkColor(Color c)
	{
		this.linkColor = c;
		repaint();
		return this;
	}

	public static FlatButton link(String text, Runnable action)
	{
		return new FlatButton(text, Style.LINK).onClick(action);
	}

	public FlatButton onClick(Runnable action)
	{
		this.action = action == null ? () -> { } : action;
		return this;
	}

	/**
	 * Enabled when {@code reason} is null; otherwise disabled with the reason as its tooltip, so a disabled button
	 * always says why.
	 */
	public FlatButton disabled(String reason)
	{
		setEnabled(reason == null);
		setToolTipText(reason);
		setCursor(Cursor.getPredefinedCursor(reason == null ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
		return this;
	}

	public FlatButton alignLeft()
	{
		align = SwingConstants.LEFT;
		return this;
	}

	public void setText(String text)
	{
		if (!text.equals(this.text))
		{
			this.text = text;
			revalidate();
			repaint();
		}
	}

	public String getText()
	{
		return text;
	}

	public void setStyle(Style style)
	{
		this.style = style;
		repaint();
	}

	/** Runs the click action (tests, keyboard shortcuts). */
	public void doClick()
	{
		action.run();
	}

	@Override
	public Dimension getPreferredSize()
	{
		if (isPreferredSizeSet())
		{
			return super.getPreferredSize();
		}
		FontMetrics fm = getFontMetrics(getFont());
		if (style == Style.LINK)
		{
			return new Dimension(fm.stringWidth(text) + 2, fm.getAscent() + fm.getDescent() + 2);
		}
		return new Dimension(fm.stringWidth(text) + 14, 24);
	}

	@Override
	public Dimension getMinimumSize()
	{
		return new Dimension(20, getPreferredSize().height);
	}

	@Override
	protected void paintComponent(Graphics g0)
	{
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			int w = getWidth();
			int h = getHeight();
			Color fg;
			if (style == Style.LINK)
			{
				fg = linkColor != null ? (hover ? linkColor.brighter() : linkColor) : hover ? Theme.LINK_HOVER : Theme.LINK;
			}
			else
			{
				Color bg;
				Color edge;
				switch (style)
				{
					case PRIMARY:
						bg = Theme.PRIMARY_BG;
						edge = Theme.PRIMARY_EDGE;
						fg = Color.WHITE;
						break;
					case WARN:
						bg = Theme.WARN_BG;
						edge = Theme.WARN_EDGE;
						fg = Color.WHITE;
						break;
					case GHOST:
						bg = null;
						edge = Theme.GHOST_EDGE;
						fg = Theme.LIGHT;
						break;
					case OUTLINE:
						bg = null;
						edge = Theme.CHIP_EDGE;
						fg = Theme.TEXT;
						break;
					default:
						bg = Theme.CARD2;
						edge = Theme.EDGE;
						fg = Theme.TEXT;
						break;
				}
				if (!isEnabled())
				{
					// disabled never looks pressable: no fill, a faint outline and faint text, whatever the style
					bg = null;
					edge = Theme.GHOST_EDGE;
				}
				if (hover && isEnabled())
				{
					bg = bg == null ? Theme.HOVER : bg.brighter();
				}
				if (bg != null)
				{
					g.setColor(bg);
					g.fillRect(0, 0, w, h);
				}
				g.setColor(focused ? Theme.FOCUS : edge);
				g.drawRect(0, 0, w - 1, h - 1);
			}
			if (!isEnabled())
			{
				fg = Theme.FAINT;
			}
			java.util.List<Seg> segs = java.util.Collections.singletonList(Seg.of(text, fg));
			int inset = style == Style.LINK ? 1 : 5;
			Txt.paintSegs(g, segs, getFont(), align, inset, 0, w - inset * 2, h);
			if (style == Style.LINK)
			{
				// the underline is what makes a link a link (it has no colour of its own); gold when focused
				g.setColor(focused ? Theme.FOCUS : isEnabled() ? fg : Theme.FAINT);
				java.awt.FontMetrics fm = g.getFontMetrics(getFont());
				int tw = Math.min(w - 2, fm.stringWidth(text));
				int x0 = align == javax.swing.SwingConstants.RIGHT ? w - 1 - tw : align == javax.swing.SwingConstants.CENTER ? 1 + (w - 2 - tw) / 2 : 1;
				int base = (h - (fm.getAscent() + fm.getDescent())) / 2 + fm.getAscent() + 1;
				g.drawLine(x0, Math.min(h - 1, base), x0 + tw - 1, Math.min(h - 1, base));
			}
		}
		finally
		{
			g.dispose();
		}
	}

	@Override
	public AccessibleContext getAccessibleContext()
	{
		// a bare JComponent has no accessible context of its own (super returns null), so the name was never set
		if (accessibleContext == null)
		{
			accessibleContext = new AccessibleJComponent()
			{
				@Override
				public String getAccessibleName()
				{
					return accessibleName != null ? accessibleName : text;
				}

				@Override
				public javax.accessibility.AccessibleRole getAccessibleRole()
				{
					return javax.accessibility.AccessibleRole.PUSH_BUTTON;
				}
			};
		}
		return accessibleContext;
	}
}
