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
import java.util.ArrayList;
import java.util.List;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.JComponent;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;
import javax.swing.SwingConstants;

/**
 * Looks like the mockups' combo box ("Sort: profit", "By item", "All (14)"), opens a popup menu. Lighter than a
 * JComboBox and never fires on programmatic text changes.
 */
public class MenuButton extends JComponent
{
	private String text;
	private final List<String> labels = new ArrayList<>();
	private final List<Runnable> actions = new ArrayList<>();
	private boolean hover;
	private boolean compact;
	private Color edge = Theme.EDGE;
	/** Drawn before the text, or null. */
	private Glyph glyph;
	private Color glyphColor;
	/** Quiet words after the text, left out when they don't fit; null = none. */
	private String note;

	public MenuButton(String text)
	{
		this.text = text;
		setFont(Theme.small());
		setFocusable(true);
		setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		addMouseListener(new MouseAdapter()
		{
			@Override
			public void mousePressed(MouseEvent e)
			{
				open();
			}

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
		});
		addFocusListener(new FocusAdapter()
		{
			@Override
			public void focusGained(FocusEvent e)
			{
				repaint();
			}

			@Override
			public void focusLost(FocusEvent e)
			{
				repaint();
			}
		});
		addKeyListener(new KeyAdapter()
		{
			@Override
			public void keyPressed(KeyEvent e)
			{
				if (e.getKeyCode() == KeyEvent.VK_SPACE || e.getKeyCode() == KeyEvent.VK_ENTER || e.getKeyCode() == KeyEvent.VK_DOWN)
				{
					open();
				}
			}
		});
	}

	/** A borderless variant ("30d ▾" next to "Your profit"). */
	public MenuButton compact()
	{
		compact = true;
		return this;
	}

	/** On a card the usual edge can't be seen. */
	public MenuButton onCard()
	{
		edge = Theme.CHIP_EDGE;
		return this;
	}

	/** A state in front of the text (the logged-in ring), and in words after it when there is room. */
	public void setState(Glyph glyph, Color color, String note)
	{
		this.glyph = glyph;
		this.glyphColor = color;
		this.note = note;
		repaint();
	}

	public MenuButton option(String label, Runnable action)
	{
		labels.add(label);
		actions.add(action);
		return this;
	}

	public void clearOptions()
	{
		labels.clear();
		actions.clear();
	}

	public void setText(String text)
	{
		if (!text.equals(this.text))
		{
			this.text = text;
			repaint();
		}
	}

	public String getText()
	{
		return text;
	}

	public List<String> options()
	{
		return new ArrayList<>(labels);
	}

	/** Runs an option by its label (tests). */
	public void pick(String label)
	{
		int i = labels.indexOf(label);
		if (i >= 0)
		{
			actions.get(i).run();
		}
	}

	private void open()
	{
		JPopupMenu menu = new JPopupMenu();
		for (int i = 0; i < labels.size(); i++)
		{
			JMenuItem item = new JMenuItem(labels.get(i));
			item.setFont(Theme.small());
			Runnable a = actions.get(i);
			item.addActionListener(e -> a.run());
			menu.add(item);
		}
		menu.show(this, 0, getHeight());
	}

	@Override
	public AccessibleContext getAccessibleContext()
	{
		// a bare JComponent has no accessible context of its own, and screen readers can't see painted text
		if (accessibleContext == null)
		{
			accessibleContext = new AccessibleJComponent()
			{
				@Override
				public String getAccessibleName()
				{
					return text + (note == null ? "" : ", " + note);
				}

				@Override
				public AccessibleRole getAccessibleRole()
				{
					return AccessibleRole.POPUP_MENU;
				}
			};
		}
		return accessibleContext;
	}

	@Override
	public Dimension getPreferredSize()
	{
		if (isPreferredSizeSet())
		{
			return super.getPreferredSize();
		}
		FontMetrics fm = getFontMetrics(getFont());
		return new Dimension(fm.stringWidth(text) + 24, compact ? 20 : 24);
	}

	@Override
	public Dimension getMinimumSize()
	{
		return new Dimension(40, getPreferredSize().height);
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
			g.setColor(hover ? Theme.HOVER : Theme.CARD2);
			g.fillRect(0, 0, w, h);
			g.setColor(isFocusOwner() ? Theme.FOCUS : edge);
			g.drawRect(0, 0, w - 1, h - 1);
			int x = 6;
			if (glyph != null)
			{
				glyph.paint(g, x, (h - 12) / 2, 12, glyphColor);
				x += 16;
			}
			List<Seg> line = new ArrayList<>();
			line.add(Seg.of(text, Theme.TEXT));
			if (note != null)
			{
				line.add(Seg.of(" " + note, Theme.MUTED));
				if (Txt.width(g, line, getFont()) > w - 18 - x)
				{
					line.remove(1);
				}
			}
			Txt.paintSegs(g, line, getFont(), SwingConstants.LEFT, x, 0, w - 14 - x, h);
			Glyph.CHEVRON_DOWN.paint(g, w - 15, (h - 10) / 2, 10, Theme.LIGHT);
		}
		finally
		{
			g.dispose();
		}
	}
}
