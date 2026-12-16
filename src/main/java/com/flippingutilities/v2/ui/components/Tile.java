package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.Collections;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.SwingConstants;

/** A Profit tab tile (Holding / Unresolved): label + chevron, a big value, a sub line, an accent bar on the left. */
public class Tile extends JComponent
{
	private String label;
	private List<Seg> value = Collections.emptyList();
	private List<Seg> sub = Collections.emptyList();
	private Color accent;
	private boolean hover;
	private Runnable onClick = () -> { };

	public Tile(String label)
	{
		this.label = label;
		setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		setFocusable(true);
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
				if (contains(e.getPoint()))
				{
					onClick.run();
				}
			}
		});
		addKeyListener(new java.awt.event.KeyAdapter()
		{
			@Override
			public void keyPressed(java.awt.event.KeyEvent e)
			{
				if (e.getKeyCode() == java.awt.event.KeyEvent.VK_ENTER || e.getKeyCode() == java.awt.event.KeyEvent.VK_SPACE)
				{
					onClick.run();
				}
			}
		});
	}

	public Tile onClick(Runnable r)
	{
		this.onClick = r;
		return this;
	}

	public void click()
	{
		onClick.run();
	}

	public void set(List<Seg> value, List<Seg> sub, Color accent)
	{
		this.value = value;
		this.sub = sub;
		this.accent = accent;
		repaint();
	}

	public String text()
	{
		StringBuilder sb = new StringBuilder(label).append(' ');
		value.forEach(s -> sb.append(s.getText()));
		sb.append(' ');
		sub.forEach(s -> sb.append(s.getText()));
		return sb.toString();
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, 52);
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
			g.setColor(hover ? Theme.HOVER : Theme.CARD);
			g.fillRect(0, 0, w, h);
			int x = 6;
			if (accent != null)
			{
				g.setColor(accent);
				g.fillRect(0, 0, 3, h);
			}
			if (isFocusOwner())
			{
				g.setColor(Theme.FOCUS);
				g.drawRect(0, 0, w - 1, h - 1);
			}
			Txt.paintSegs(g, Collections.singletonList(Seg.of(label, Theme.MUTED)), Theme.small(), SwingConstants.LEFT, x, 2, w - x - 16, 14);
			Glyph.CHEVRON_RIGHT.paint(g, w - 13, 4, 10, Theme.LIGHT);
			Txt.paintSegs(g, value, Theme.regular(), SwingConstants.LEFT, x, 16, w - x - 4, 18);
			Txt.paintSegs(g, sub, Theme.small(), SwingConstants.LEFT, x, 34, w - x - 4, 15);
		}
		finally
		{
			g.dispose();
		}
	}
}
