package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.JComponent;

/**
 * The Profit tab without figures: grey bars where the answer's card has its chart. With rows it is the tab before the first
 * read, and the real card and rows come in the same places; without, it heads the tab of someone who sold nothing yet.
 */
public class ProfitSkeleton extends JComponent
{
	private static final Color GREY = new Color(0x33, 0x33, 0x33);
	private static final int CARD = 150;
	private static final int HEADING = 28;
	private static final int ROW = 27;
	private static final int[] BARS = {30, 55, 20, 70, 45, 85, 60};
	/** Widths of the name bars, in percent, so they look like names. */
	private static final int[] NAMES = {46, 34, 40, 52, 30, 43, 37, 48};

	private final String says;
	private final int rows;
	private final int card;

	public ProfitSkeleton(String says, int rows)
	{
		this(says, rows, rows == 0 ? CARD - 30 : CARD);
	}

	private ProfitSkeleton(String says, int rows, int card)
	{
		this.says = says;
		this.rows = rows;
		this.card = card;
	}

	/** For a page of figures and rows, without a chart. */
	public static ProfitSkeleton plain(String says, int rows)
	{
		return new ProfitSkeleton(says, rows, 42);
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, card + (rows == 0 ? 0 : HEADING + rows * (ROW + 1)));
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
					return says;
				}

				@Override
				public AccessibleRole getAccessibleRole()
				{
					return AccessibleRole.LABEL;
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
			int w = getWidth();
			g.setColor(Theme.CARD);
			g.fillRect(0, 0, w, card);
			Seg.of(says, Theme.TEXT).paint(g, Theme.regular(), 6, 18);
			if (card > 100)
			{
				paintChart(g, w);
			}
			for (int i = 0, y = card + HEADING; i < rows; i++, y += ROW + 1)
			{
				g.setColor(Theme.CARD);
				g.fillRect(0, y, w, ROW);
				g.setColor(GREY);
				g.fillRoundRect(5, y + 3, 22, 22, 6, 6);
				g.fillRect(35, y + 5, w * NAMES[i % NAMES.length] / 100, 7);
				g.fillRect(35, y + 17, 34, 6);
				g.fillRect(w - 45, y + 5, 40, 7);
				g.fillRect(w - 29, y + 17, 24, 6);
			}
		}
		finally
		{
			g.dispose();
		}
	}

	private void paintChart(Graphics2D g, int w)
	{
		int zero = card - 14;
		int most = zero - 34;
		g.setColor(GREY);
		for (int i = 0; i < BARS.length; i++)
		{
			int x = 6 + i * (w - 12) / BARS.length;
			int h = most * BARS[i] / 100;
			g.fillRect(x + 2, zero - h, (w - 12) / BARS.length - 4, h);
		}
		g.setColor(Theme.MID);
		g.fillRect(6, zero, w - 12, 1);
	}
}
