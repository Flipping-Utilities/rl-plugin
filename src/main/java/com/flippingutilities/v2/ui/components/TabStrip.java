package com.flippingutilities.v2.ui.components;

import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import javax.swing.JComponent;

/**
 * The top-level tabs (Trade · Profit): equal-width labels, the selected one bold-ish with an orange underline, and a
 * small red dot (plus a tooltip) on a tab that has something new. Left/Right arrows switch when focused.
 */
public class TabStrip extends JComponent
{
	private final List<String> keys = new ArrayList<>();
	private final List<String> labels = new ArrayList<>();
	private final Set<String> badges = new HashSet<>();
	/** Count shown in the badge ("Profit 5"), by tab key. */
	private final java.util.Map<String, Integer> badgeCounts = new java.util.HashMap<>();
	private String selected;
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
				if (keys.isEmpty())
				{
					return;
				}
				int i = Math.min(keys.size() - 1, e.getX() * keys.size() / Math.max(1, getWidth()));
				choose(keys.get(i));
			}
		});
		addKeyListener(new KeyAdapter()
		{
			@Override
			public void keyPressed(KeyEvent e)
			{
				int i = keys.indexOf(selected);
				if (e.getKeyCode() == KeyEvent.VK_LEFT && i > 0)
				{
					choose(keys.get(i - 1));
				}
				else if (e.getKeyCode() == KeyEvent.VK_RIGHT && i < keys.size() - 1)
				{
					choose(keys.get(i + 1));
				}
			}
		});
	}

	public TabStrip add(String key, String label)
	{
		keys.add(key);
		labels.add(label);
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
		Integer old = badgeCounts.put(key, count);
		if (old == null || old != count)
		{
			repaint();
		}
		setBadge(key, count > 0, tip);
	}

	public void setBadge(String key, boolean on, String tip)
	{
		if (on ? badges.add(key) : badges.remove(key))
		{
			repaint();
		}
		setToolTipText(on ? tip : null);
	}

	public boolean hasBadge(String key)
	{
		return badges.contains(key);
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(100, 24);
	}

	@Override
	public Dimension getMaximumSize()
	{
		return new Dimension(Integer.MAX_VALUE, 24);
	}

	@Override
	protected void paintComponent(Graphics g0)
	{
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			g.setColor(Theme.BG);
			g.fillRect(0, 0, getWidth(), getHeight());
			g.setColor(Theme.RULE);
			g.fillRect(0, getHeight() - 1, getWidth(), 1);
			int n = keys.size();
			g.setFont(getFont());
			FontMetrics fm = g.getFontMetrics();
			for (int i = 0; i < n; i++)
			{
				int x0 = i * getWidth() / n;
				int x1 = (i + 1) * getWidth() / n;
				boolean on = keys.get(i).equals(selected);
				String label = labels.get(i);
				int w = fm.stringWidth(label);
				boolean badge = badges.contains(keys.get(i));
				String count = badge ? String.valueOf(badgeCounts.getOrDefault(keys.get(i), 0)) : null;
				int countW = count == null ? 0 : g.getFontMetrics(Theme.small()).stringWidth(count) + 8;
				int x = x0 + (x1 - x0 - w - (countW > 0 ? countW + 4 : 0)) / 2;
				int y = (getHeight() - 3 + fm.getAscent() - fm.getDescent()) / 2;
				g.setColor(on ? Theme.TEXT : Theme.MUTED);
				g.drawString(label, x, y);
				if (on)
				{
					g.setColor(Theme.SELECT);
					g.fillRect(x - 6, getHeight() - 3, w + 12, 2);
				}
				if (badge)
				{
					FontMetrics sm = g.getFontMetrics(Theme.small());
					int bx = x + w + 4;
					int bh = sm.getAscent() + 3;
					int by = y - fm.getAscent() + (fm.getAscent() - bh) / 2 + 1;
					g.setColor(Theme.WARN);
					g.fillRoundRect(bx, by, countW, bh, bh, bh);
					g.setColor(Theme.DEEP);
					g.setFont(Theme.small());
					g.drawString(count, bx + 4, by + sm.getAscent() + 1);
					g.setFont(getFont());
				}
			}
			if (isFocusOwner())
			{
				g.setColor(Theme.FOCUS);
				g.drawRect(0, 0, getWidth() - 1, getHeight() - 2);
			}
		}
		finally
		{
			g.dispose();
		}
	}
}
