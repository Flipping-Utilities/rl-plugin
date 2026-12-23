package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.awt.KeyboardFocusManager;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import javax.swing.BorderFactory;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.JScrollPane;
import javax.swing.ScrollPaneConstants;
import javax.swing.border.EmptyBorder;

/** Small layout helpers shared by the sidebar screens. */
public final class Ui
{
	private Ui()
	{
	}

	/** West / center / east row. Any part may be null. */
	public static JPanel row(Component west, Component center, Component east, int hgap)
	{
		JPanel p = new JPanel(new BorderLayout(hgap, 0));
		p.setOpaque(false);
		if (west != null)
		{
			p.add(west, BorderLayout.WEST);
		}
		if (center != null)
		{
			p.add(center, BorderLayout.CENTER);
		}
		if (east != null)
		{
			p.add(east, BorderLayout.EAST);
		}
		return p;
	}

	/** Whether the keyboard is somewhere in this. What holds it may be about to go: then it needs a new place. */
	public static boolean hasFocus(Component c)
	{
		Component owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
		return owner != null && SwingUtilities.isDescendingFrom(owner, c);
	}

	/** Equal-width buttons side by side. */
	public static JPanel buttons(JComponent... buttons)
	{
		JPanel p = new JPanel(new GridLayout(1, buttons.length, 4, 0));
		p.setOpaque(false);
		for (JComponent b : buttons)
		{
			p.add(b);
		}
		return p;
	}

	/** "label .......... value" line of a card (rl.css .kv). */
	public static JPanel kv(Txt label, Txt value)
	{
		JPanel p = row(label, null, value, 4);
		p.setBorder(new EmptyBorder(1, 0, 1, 0));
		return p;
	}

	public static Stack card(Color bg, Color edge, int padV, int padH)
	{
		Stack s = new Stack(2, bg);
		s.setBorder(edge == null ? new EmptyBorder(padV, padH, padV, padH) : Theme.box(edge, padV, padH));
		return s;
	}

	/** A vertical scroll pane with the thin RuneLite-style bar; the view tracks the width. */
	public static JScrollPane scroll(JComponent view)
	{
		JScrollPane sp = new JScrollPane(view, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
			ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
		sp.setBorder(BorderFactory.createEmptyBorder());
		sp.setViewportBorder(null);
		sp.getViewport().setBackground(Theme.BG);
		sp.setBackground(Theme.BG);
		sp.getVerticalScrollBar().setPreferredSize(new Dimension(6, 0));
		sp.getVerticalScrollBar().setUnitIncrement(16);
		return sp;
	}

	/** Hand cursor, hover background and a click action on a container row. */
	public static void clickable(JComponent c, Color normal, Runnable action)
	{
		c.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		c.addMouseListener(new MouseAdapter()
		{
			@Override
			public void mouseEntered(MouseEvent e)
			{
				c.setBackground(Theme.HOVER);
			}

			@Override
			public void mouseExited(MouseEvent e)
			{
				if (!c.contains(e.getPoint()))
				{
					c.setBackground(normal);
				}
			}

			@Override
			public void mouseReleased(MouseEvent e)
			{
				if (c.contains(e.getPoint()) && e.getButton() == MouseEvent.BUTTON1)
				{
					action.run();
				}
			}
		});
	}

	public static JComponent spacer(int h)
	{
		JPanel p = new JPanel();
		p.setOpaque(false);
		p.setPreferredSize(new Dimension(0, h));
		return p;
	}

	/**
	 * Gives a checkbox a box you can see on the dark theme: a 1 px #8a8a8a edge when unticked (the look-and-feel's
	 * own box nearly vanishes on #1e1e1e), a green tick when ticked, faint when disabled.
	 */
	public static javax.swing.JCheckBox check(javax.swing.JCheckBox box)
	{
		box.setOpaque(false);
		box.setFont(Theme.small());
		box.setIconTextGap(6);
		box.setIcon(new CheckIcon(false));
		box.setSelectedIcon(new CheckIcon(true));
		box.setDisabledIcon(new CheckIcon(false));
		box.setDisabledSelectedIcon(new CheckIcon(true));
		box.setFocusPainted(false);
		return box;
	}

	private static final class CheckIcon implements javax.swing.Icon
	{
		private static final Color EDGE = new Color(0x8a, 0x8a, 0x8a);
		private final boolean on;

		CheckIcon(boolean on)
		{
			this.on = on;
		}

		@Override
		public void paintIcon(java.awt.Component c, java.awt.Graphics g0, int x, int y)
		{
			java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
			try
			{
				Theme.hints(g);
				boolean enabled = c.isEnabled();
				g.setColor(Theme.DEEP);
				g.fillRect(x, y, 12, 12);
				g.setColor(!enabled ? Theme.FAINT : on || c.isFocusOwner() ? Theme.SELECT : EDGE);
				g.drawRect(x, y, 11, 11);
				if (on)
				{
					Glyph.CHECK.paint(g, x + 2, y + 2, 8, enabled ? Theme.TEXT : Theme.FAINT);
				}
			}
			finally
			{
				g.dispose();
			}
		}

		@Override
		public int getIconWidth()
		{
			return 12;
		}

		@Override
		public int getIconHeight()
		{
			return 12;
		}
	}
}
