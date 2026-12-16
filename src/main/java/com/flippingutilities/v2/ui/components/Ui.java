package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import javax.swing.BorderFactory;
import javax.swing.JComponent;
import javax.swing.JPanel;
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
}
