package com.flippingutilities.v2.ui.components;

import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.FocusEvent;
import java.awt.event.FocusListener;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.JComponent;

/**
 * The top-level tabs (Trade · Profit), as wide as their labels so the search fits beside them: an orange underline under
 * the open one, and an amber count on a tab that has something to review. Left/Right arrows switch when focused.
 */
public class TabStrip extends JComponent
{
	private static final int HEIGHT = 24;
	private static final int PAD = 7;

	private static final class Tab
	{
		final String key;
		final String label;
		/** Keeps room for a count, so the search field doesn't move when one appears. */
		final boolean counts;
		int count;

		Tab(String key, String label, boolean counts)
		{
			this.key = key;
			this.label = label;
			this.counts = counts;
		}
	}

	private final List<Tab> tabs = new ArrayList<>();
	private String selected;
	/** On a page above the tabs (search, an item): no tab is open, pressing one goes back to it. */
	private boolean away;
	private boolean hover;
	private Consumer<String> onSelect = k -> { };

	public TabStrip()
	{
		setFont(Theme.regular());
		setFocusable(true);
		setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		addMouseListener(new MouseAdapter()
		{
			@Override
			public void mousePressed(MouseEvent e)
			{
				int right = 0;
				for (Tab t : tabs)
				{
					right += width(t);
					if (e.getX() < right)
					{
						choose(t.key);
						return;
					}
				}
			}
		});
		addKeyListener(new KeyAdapter()
		{
			@Override
			public void keyPressed(KeyEvent e)
			{
				int i = index(selected);
				if (e.getKeyCode() == KeyEvent.VK_LEFT && e.getModifiersEx() == 0 && i > 0)
				{
					choose(tabs.get(i - 1).key);
				}
				else if (e.getKeyCode() == KeyEvent.VK_RIGHT && i < tabs.size() - 1)
				{
					choose(tabs.get(i + 1).key);
				}
				else if (away && (e.getKeyCode() == KeyEvent.VK_ENTER || e.getKeyCode() == KeyEvent.VK_SPACE))
				{
					choose(selected);
				}
			}
		});
		addFocusListener(new FocusListener()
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
	}

	public TabStrip add(String key, String label, boolean counts)
	{
		tabs.add(new Tab(key, label, counts));
		if (selected == null)
		{
			selected = key;
		}
		return this;
	}

	public TabStrip onSelect(Consumer<String> onSelect)
	{
		this.onSelect = onSelect;
		return this;
	}

	/** Select without firing. */
	public void setSelected(String key)
	{
		selected = key;
		repaint();
	}

	/** Drops the underline while a page that isn't a tab shows. */
	public void setAway(boolean away)
	{
		if (away != this.away)
		{
			this.away = away;
			repaint();
		}
	}

	/** Select and fire (also when re-selecting the current tab: that returns to its top level). */
	public void choose(String key)
	{
		selected = key;
		repaint();
		onSelect.accept(key);
	}

	public String getSelected()
	{
		return selected;
	}

	/** An amber count after the tab's label ("Profit 5"): things that need you (attention, not an error). */
	public void setBadge(String key, int count, String tip)
	{
		Tab t = tabs.get(index(key));
		if (t.count != count)
		{
			t.count = count;
			// a two-digit count needs more than the reserved room
			revalidate();
			repaint();
		}
		setToolTipText(count > 0 ? tip : null);
	}

	private int index(String key)
	{
		for (int i = 0; i < tabs.size(); i++)
		{
			if (tabs.get(i).key.equals(key))
			{
				return i;
			}
		}
		return -1;
	}

	private int width(Tab t)
	{
		int badge = t.counts ? Math.max(badgeWidth(1), badgeWidth(t.count)) + 4 : 0;
		return getFontMetrics(getFont()).stringWidth(t.label) + 2 * PAD + badge;
	}

	private int badgeWidth(int count)
	{
		return count <= 0 ? 0 : Math.max(14, getFontMetrics(Theme.small()).stringWidth(count(count)) + 8);
	}

	private static String count(int n)
	{
		return n > 99 ? "99+" : String.valueOf(n);
	}

	@Override
	public Dimension getPreferredSize()
	{
		int w = 0;
		for (Tab t : tabs)
		{
			w += width(t);
		}
		return new Dimension(w, HEIGHT);
	}

	@Override
	public Dimension getMaximumSize()
	{
		return getPreferredSize();
	}

	@Override
	public AccessibleContext getAccessibleContext()
	{
		if (accessibleContext == null)
		{
			accessibleContext = new AccessibleJComponent()
			{
				@Override
				public String getAccessibleName()
				{
					StringBuilder sb = new StringBuilder();
					for (Tab t : tabs)
					{
						sb.append(sb.length() == 0 ? "" : ", ").append(t.label).append(t.count > 0 ? " " + t.count + " to review" : "")
							.append(!away && t.key.equals(selected) ? " (open)" : "");
					}
					return sb.toString();
				}

				@Override
				public AccessibleRole getAccessibleRole()
				{
					return AccessibleRole.PAGE_TAB_LIST;
				}
			};
		}
		return accessibleContext;
	}

	@Override
	protected void paintComponent(Graphics g0)
	{
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			FontMetrics fm = g.getFontMetrics(getFont());
			int y = (HEIGHT - 3 + fm.getAscent() - fm.getDescent()) / 2;
			int x = 0;
			for (Tab t : tabs)
			{
				boolean on = !away && t.key.equals(selected);
				int labelW = fm.stringWidth(t.label);
				g.setFont(getFont());
				g.setColor(on ? Theme.TEXT : Theme.MUTED);
				g.drawString(t.label, x + PAD, y);
				if (on)
				{
					g.setColor(Theme.SELECT);
					g.fillRect(x + PAD - 3, HEIGHT - 3, labelW + 6, 2);
				}
				if (t.count > 0)
				{
					paintBadge(g, t.count, x + PAD + labelW + 4, y);
				}
				x += width(t);
			}
			if (isFocusOwner())
			{
				g.setColor(Theme.FOCUS);
				g.drawRect(0, 0, getWidth() - 1, HEIGHT - 1);
			}
		}
		finally
		{
			g.dispose();
		}
	}

	private void paintBadge(Graphics2D g, int count, int x, int baseline)
	{
		FontMetrics sm = g.getFontMetrics(Theme.small());
		int w = badgeWidth(count);
		int h = sm.getAscent() + 3;
		int y = baseline - h + 1;
		g.setColor(Theme.WARN);
		g.fillRoundRect(x, y, w, h, h, h);
		g.setColor(Theme.DEEP);
		g.setFont(Theme.small());
		g.drawString(count(count), x + (w - sm.stringWidth(count(count)) + 1) / 2, y + sm.getAscent() + 1);
	}
}
