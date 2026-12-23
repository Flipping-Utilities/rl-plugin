package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.JComponent;

/** The list of questions before the first read: grey bars where its rows come. */
public final class ReviewSkeleton extends JComponent
{
	private static final Color GREY = new Color(0x33, 0x33, 0x33);
	private static final int HEAD = 42;
	/** Widths of the name bars, in percent, so they look like names. */
	private static final int[] NAMES = {32, 40, 28, 44, 36, 30, 38, 34, 42};
	private static final String SAYS = "Reading your sales…";

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, HEAD + NAMES.length * (ReviewRow.HEIGHT + 1));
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
			int w = getWidth();
			Seg.of(SAYS, Theme.DETAIL).paint(g, Theme.small(), 0, 13);
			g.setColor(GREY);
			g.fillRect(0, HEAD - 14, 70, 7);
			for (int i = 0, y = HEAD; i < NAMES.length; i++, y += ReviewRow.HEIGHT + 1)
			{
				g.setColor(Theme.CARD);
				g.fillRect(0, y, w, ReviewRow.HEIGHT);
				g.setColor(GREY);
				g.fillRoundRect(6, y + 6, 22, 22, 6, 6);
				g.fillRect(36, y + 6, w * NAMES[i] / 100, 7);
				g.fillRect(36, y + 21, w * 38 / 100, 6);
				g.fillRect(w - 45, y + 6, 40, 7);
			}
		}
		finally
		{
			g.dispose();
		}
	}
}
