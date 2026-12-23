package com.flippingutilities.v2.ui.components;

import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import javax.accessibility.AccessibleContext;
import javax.swing.JComponent;
import javax.swing.SwingUtilities;

/**
 * A row of selectable chips (period chips, holding type chips, chart timesteps) that wraps to a second line when the
 * sidebar is narrow. Arrow keys move the selection; the selected chip has a gold border and a lighter fill.
 */
public class ChipBar<T> extends JComponent
{
	private static final int H = 17;
	private static final int GAP = 3;

	private final List<T> values = new ArrayList<>();
	private final List<String> labels = new ArrayList<>();
	private final List<Rectangle> boxes = new ArrayList<>();
	private T selected;
	private Consumer<T> onSelect = v -> { };
	private int hover = -1;
	private boolean focused;
	private int laidOutWidth = -1;
	private int rows = 1;
	/** Segmented mode: one row across the full width, chips sharing the space; wraps only when even tight chips can't fit. */
	private boolean fill;

	public ChipBar()
	{
		setFont(Theme.small());
		setFocusable(true);
		setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		MouseAdapter mouse = new MouseAdapter()
		{
			@Override
			public void mouseMoved(MouseEvent e)
			{
				int h = hit(e.getX(), e.getY());
				if (h != hover)
				{
					hover = h;
					repaint();
				}
			}

			@Override
			public void mouseExited(MouseEvent e)
			{
				hover = -1;
				repaint();
			}

			@Override
			public void mousePressed(MouseEvent e)
			{
				int h = hit(e.getX(), e.getY());
				if (h >= 0 && isEnabled())
				{
					choose(values.get(h));
				}
			}
		};
		addMouseListener(mouse);
		addMouseMotionListener(mouse);
		addKeyListener(new KeyAdapter()
		{
			@Override
			public void keyPressed(KeyEvent e)
			{
				int i = values.indexOf(selected);
				if (e.getKeyCode() == KeyEvent.VK_RIGHT && i < values.size() - 1)
				{
					choose(values.get(i + 1));
				}
				else if (e.getKeyCode() == KeyEvent.VK_LEFT && i > 0)
				{
					choose(values.get(i - 1));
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

	public ChipBar<T> add(T value, String label)
	{
		values.add(value);
		labels.add(label);
		laidOutWidth = -1;
		revalidate();
		return this;
	}

	public void clear()
	{
		values.clear();
		labels.clear();
		laidOutWidth = -1;
		revalidate();
	}

	/** Change a chip's label (e.g. "Flip 29" when the count changes). Relayout only if the width changes. */
	public void relabel(T value, String label)
	{
		int i = values.indexOf(value);
		if (i >= 0 && !labels.get(i).equals(label))
		{
			labels.set(i, label);
			laidOutWidth = -1;
			revalidate();
			repaint();
		}
	}

	public ChipBar<T> onSelect(Consumer<T> onSelect)
	{
		this.onSelect = onSelect;
		return this;
	}

	/** Select without firing. */
	public void setSelected(T value)
	{
		if (!Objects.equals(selected, value))
		{
			selected = value;
			repaint();
		}
	}

	public T getSelected()
	{
		return selected;
	}

	/** Select and fire (clicks, keys, tests). */
	public void choose(T value)
	{
		setSelected(value);
		onSelect.accept(value);
	}

	/** One full-width row of evenly grown chips (a segmented control) instead of left-packed, wrapping chips. */
	public ChipBar<T> fill(boolean fill)
	{
		this.fill = fill;
		laidOutWidth = -1;
		revalidate();
		repaint();
		return this;
	}

	public List<String> labels()
	{
		return new ArrayList<>(labels);
	}

	private int hit(int x, int y)
	{
		for (int i = 0; i < boxes.size(); i++)
		{
			if (boxes.get(i).contains(x, y))
			{
				return i;
			}
		}
		return -1;
	}

	private int layoutBoxes(int width)
	{
		boxes.clear();
		FontMetrics fm = getFontMetrics(getFont());
		if (fill && !labels.isEmpty())
		{
			int text = 0;
			for (String label : labels)
			{
				text += fm.stringWidth(label);
			}
			int n = labels.size();
			int spare = width - text - GAP * (n - 1);
			if (spare >= n * 5)
			{
				// Share the spare width: every chip gets its text plus an equal part, the remainder goes left to right.
				int each = spare / n;
				int extra = spare - each * n;
				int fx = 0;
				for (int i = 0; i < n; i++)
				{
					int w = fm.stringWidth(labels.get(i)) + each + (i < extra ? 1 : 0);
					boxes.add(new Rectangle(fx, 0, w, H));
					fx += w + GAP;
				}
				return 1;
			}
		}
		int x = 0;
		int y = 0;
		int r = 1;
		for (String label : labels)
		{
			int w = fm.stringWidth(label) + 9;
			if (x > 0 && x + w > width)
			{
				x = 0;
				y += H + GAP;
				r++;
			}
			boxes.add(new Rectangle(x, y, w, H));
			x += w + GAP;
		}
		return r;
	}

	@Override
	public AccessibleContext getAccessibleContext()
	{
		// a bare JComponent has no accessible context of its own
		if (accessibleContext == null)
		{
			accessibleContext = new AccessibleJComponent()
			{
				@Override
				public String getAccessibleName()
				{
					StringBuilder sb = new StringBuilder();
					for (int i = 0; i < labels.size(); i++)
					{
						sb.append(i == 0 ? "" : ", ").append(labels.get(i)).append(values.get(i).equals(selected) ? " (chosen)" : "");
					}
					return sb.toString();
				}
			};
		}
		return accessibleContext;
	}

	@Override
	public Dimension getPreferredSize()
	{
		int width = getWidth() > 0 ? getWidth() : 213;
		if (width != laidOutWidth)
		{
			rows = layoutBoxes(width);
			laidOutWidth = width;
		}
		return new Dimension(0, rows * H + (rows - 1) * GAP);
	}

	@Override
	public Dimension getMaximumSize()
	{
		return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
	}

	@Override
	public void setBounds(int x, int y, int w, int h)
	{
		super.setBounds(x, y, w, h);
		if (w > 0 && w != laidOutWidth)
		{
			int before = rows;
			rows = layoutBoxes(w);
			laidOutWidth = w;
			if (before != rows)
			{
				SwingUtilities.invokeLater(this::revalidate);
			}
		}
	}

	@Override
	protected void paintComponent(Graphics g0)
	{
		if (laidOutWidth != getWidth())
		{
			rows = layoutBoxes(getWidth());
			laidOutWidth = getWidth();
		}
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			// disabled: faint outline and text, nothing selected (the row keeps its place, it just can't be used yet)
			boolean enabled = isEnabled();
			for (int i = 0; i < boxes.size(); i++)
			{
				Rectangle b = boxes.get(i);
				boolean on = enabled && Objects.equals(values.get(i), selected);
				g.setColor(on ? Theme.CHIP_ON_BG : enabled && i == hover ? Theme.HOVER : Theme.BG);
				g.fillRect(b.x, b.y, b.width, b.height);
				g.setColor(on ? (focused ? Theme.SELECT.brighter() : Theme.SELECT) : enabled ? Theme.CHIP_EDGE : Theme.RULE);
				g.drawRect(b.x, b.y, b.width - 1, b.height - 1);
				java.util.List<Seg> segs = java.util.Collections.singletonList(
					Seg.of(labels.get(i), on ? java.awt.Color.WHITE : enabled ? Theme.CHIP_TEXT : Theme.FAINT));
				Txt.paintSegs(g, segs, getFont(), javax.swing.SwingConstants.CENTER, b.x, b.y, b.width, b.height);
			}
		}
		finally
		{
			g.dispose();
		}
	}
}
