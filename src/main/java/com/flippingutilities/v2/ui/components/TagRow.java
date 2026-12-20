package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.Collections;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.SwingConstants;

/**
 * The 2-line History row (~34 px): a coloured stripe, a kind tag whose text carries the meaning ("flip", "missing
 * buy"), the quantity, the amount on the right, and a detail line. Also used for "Bought in" lines and the Changes
 * preview rows.
 */
public class TagRow extends JComponent
{
	private String tag;
	private Color color = Theme.LIGHT;
	private List<Seg> line1 = Collections.emptyList();
	private List<Seg> amount = Collections.emptyList();
	private List<Seg> line2 = Collections.emptyList();
	private boolean selected;
	private boolean hover;
	private Runnable onClick;
	private Color background = Theme.CARD;

	public TagRow()
	{
		setFont(Theme.small());
		addMouseListener(new MouseAdapter()
		{
			@Override
			public void mouseEntered(MouseEvent e)
			{
				hover = onClick != null;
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
				if (onClick != null && contains(e.getPoint()))
				{
					if (e.isPopupTrigger() || e.getButton() != MouseEvent.BUTTON1)
					{
						return;
					}
					onClick.run();
				}
			}
		});
	}

	public TagRow onClick(Runnable r)
	{
		this.onClick = r;
		setCursor(r == null ? Cursor.getDefaultCursor() : Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		return this;
	}

	public void set(String tag, Color color, List<Seg> line1, List<Seg> amount, List<Seg> line2)
	{
		this.tag = tag;
		this.color = color;
		this.line1 = line1;
		this.amount = amount;
		this.line2 = line2;
		revalidate();
		repaint();
	}

	public void setSelected(boolean selected)
	{
		this.selected = selected;
		repaint();
	}

	public void setRowBackground(Color bg)
	{
		this.background = bg;
		repaint();
	}

	public String text()
	{
		StringBuilder sb = new StringBuilder(tag == null ? "" : tag).append(' ');
		line1.forEach(s -> sb.append(s.getText()));
		sb.append(" | ");
		amount.forEach(s -> sb.append(s.getText()));
		sb.append(" | ");
		line2.forEach(s -> sb.append(s.getText()));
		return sb.toString();
	}

	@Override
	public Dimension getPreferredSize()
	{
		FontMetrics fm = getFontMetrics(getFont());
		int lh = fm.getAscent() + fm.getDescent();
		return new Dimension(0, 6 + lh + 1 + (line2.isEmpty() ? 0 : lh));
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
			g.setColor(selected ? new Color(0x26, 0x26, 0x26) : hover ? Theme.HOVER : background);
			g.fillRect(0, 0, w, h);
			g.setColor(color);
			g.fillRect(0, 0, 3, h);
			FontMetrics fm = g.getFontMetrics(getFont());
			int lh = fm.getAscent() + fm.getDescent();
			int x = 8;
			int y = 3;
			if (tag != null)
			{
				int tw = fm.stringWidth(tag) + 6;
				g.setColor(color);
				g.drawRect(x, y + 1, tw - 1, lh - 1);
				Txt.paintSegs(g, Collections.singletonList(Seg.of(tag, color)), getFont(), SwingConstants.CENTER, x, y + 1, tw, lh);
				x += tw + 4;
			}
			int amtW = Txt.width(g, amount, Theme.regular());
			Txt.paintSegs(g, line1, getFont(), SwingConstants.LEFT, x, y + 1, Math.max(0, w - x - amtW - 10), lh);
			Txt.paintSegs(g, amount, Theme.regular(), SwingConstants.RIGHT, w - amtW - 6, y, amtW, lh + 1);
			if (!line2.isEmpty())
			{
				Txt.paintSegs(g, line2, getFont(), SwingConstants.LEFT, 8, y + lh + 1, w - 14, lh);
			}
			if (selected)
			{
				g.setColor(Theme.SELECT);
				g.drawRect(0, 0, w - 1, h - 1);
			}
		}
		finally
		{
			g.dispose();
		}
	}
}
