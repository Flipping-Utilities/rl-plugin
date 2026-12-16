package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.Insets;
import java.awt.LayoutManager;
import java.awt.Rectangle;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.Scrollable;
import javax.swing.border.Border;

/**
 * A vertical list where every visible child gets the full width and its preferred height, with a fixed gap. Tracks
 * the viewport width inside a scroll pane, so rows never get a horizontal scrollbar.
 */
public class Stack extends JPanel implements Scrollable
{
	private final int gap;

	public Stack(int gap)
	{
		this.gap = gap;
		setLayout(new StackLayout());
		setOpaque(false);
	}

	public Stack(int gap, Color background)
	{
		this(gap);
		setOpaque(true);
		setBackground(background);
	}

	public Stack border(Border border)
	{
		setBorder(border);
		return this;
	}

	public Stack with(JComponent... children)
	{
		for (JComponent c : children)
		{
			add(c);
		}
		return this;
	}

	@Override
	public Dimension getPreferredScrollableViewportSize()
	{
		return getPreferredSize();
	}

	@Override
	public int getScrollableUnitIncrement(Rectangle visibleRect, int orientation, int direction)
	{
		return 16;
	}

	@Override
	public int getScrollableBlockIncrement(Rectangle visibleRect, int orientation, int direction)
	{
		return Math.max(16, visibleRect.height - 30);
	}

	@Override
	public boolean getScrollableTracksViewportWidth()
	{
		return true;
	}

	@Override
	public boolean getScrollableTracksViewportHeight()
	{
		return false;
	}

	private final class StackLayout implements LayoutManager
	{
		@Override
		public void addLayoutComponent(String name, Component comp)
		{
		}

		@Override
		public void removeLayoutComponent(Component comp)
		{
		}

		@Override
		public Dimension preferredLayoutSize(Container parent)
		{
			Insets in = parent.getInsets();
			int h = 0;
			int w = 0;
			boolean first = true;
			for (Component c : parent.getComponents())
			{
				if (!c.isVisible())
				{
					continue;
				}
				Dimension d = c.getPreferredSize();
				h += d.height + (first ? 0 : gap);
				w = Math.max(w, d.width);
				first = false;
			}
			return new Dimension(w + in.left + in.right, h + in.top + in.bottom);
		}

		@Override
		public Dimension minimumLayoutSize(Container parent)
		{
			Dimension p = preferredLayoutSize(parent);
			return new Dimension(0, p.height);
		}

		@Override
		public void layoutContainer(Container parent)
		{
			Insets in = parent.getInsets();
			int width = parent.getWidth() - in.left - in.right;
			int y = in.top;
			for (Component c : parent.getComponents())
			{
				if (!c.isVisible())
				{
					continue;
				}
				int h = c.getPreferredSize().height;
				c.setBounds(in.left, y, width, h);
				y += h + gap;
			}
		}
	}
}
