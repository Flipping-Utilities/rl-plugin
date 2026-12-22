package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.util.Collections;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.JComponent;
import javax.swing.SwingConstants;

/**
 * The Trade tab before the first read: where the offers and the watchlist will be, with grey bars for what isn't known
 * yet, so the real rows come in place of something that looks like them.
 */
public class TradeSkeleton extends JComponent
{
	private static final String SAYS = "Reading your offers…";
	private static final Color BAR = new Color(0x33, 0x33, 0x33);
	private static final int HEADER = 18;
	private static final int GAP = 1;
	private static final int ROW = 28;
	private static final int OFFERS = 6;
	private static final int WATCHED = 6;
	/** Widths of the name bars, in percent, so they look like names. */
	private static final int[] NAMES = {46, 34, 40, 52, 30, 43};

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, 2 * HEADER + 4 + (OFFERS + WATCHED) * (ROW + GAP));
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
					return SAYS;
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
			Txt.paintSegs(g, Collections.singletonList(Seg.of(SAYS, Theme.LIGHT)), Theme.regular(), SwingConstants.LEFT, 0, 0, getWidth(), 16);
			int y = HEADER;
			for (int i = 0; i < OFFERS; i++, y += ROW + GAP)
			{
				row(g, y, 11, NAMES[i], 40, 30);
			}
			y += 4;
			Txt.paintSegs(g, Collections.singletonList(Seg.of("Watchlist", Theme.LIGHT)), Theme.regular(), SwingConstants.LEFT, 0, y, getWidth(), 16);
			y += HEADER;
			for (int i = 0; i < WATCHED; i++, y += ROW + GAP)
			{
				row(g, y, 0, NAMES[(i + 3) % NAMES.length], 30, 46);
			}
		}
		finally
		{
			g.dispose();
		}
	}

	private void row(Graphics2D g, int y, int iconX, int name, int top, int bottom)
	{
		int w = getWidth();
		g.setColor(Theme.CARD);
		g.fillRect(0, y, w, ROW);
		g.setColor(BAR);
		g.fillRoundRect(iconX + 5, y + 3, 22, 22, 6, 6);
		int x = iconX + 34;
		g.fillRect(x, y + 5, w * name / 100, 7);
		g.fillRect(x, y + 17, w * name / 130, 6);
		g.fillRect(w - 6 - top, y + 5, top, 7);
		g.fillRect(w - 6 - bottom, y + 17, bottom, 6);
	}
}
