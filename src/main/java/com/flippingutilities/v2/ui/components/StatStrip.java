package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.util.Collections;
import javax.swing.JComponent;
import javax.swing.SwingConstants;

/** The session strip: equal columns of a small label over a big value (Session · gp/h · Today). */
public class StatStrip extends JComponent
{
	private final String[] labels;
	private final String[] values;
	private final Color[] colors;
	private final String[] tips;

	public StatStrip(String... labels)
	{
		this.labels = labels;
		this.values = new String[labels.length];
		this.colors = new Color[labels.length];
		this.tips = new String[labels.length];
		for (int i = 0; i < labels.length; i++)
		{
			values[i] = "—";
			colors[i] = Theme.TEXT;
		}
	}

	public void set(int i, String value, Color color, String tip)
	{
		values[i] = value;
		colors[i] = color;
		tips[i] = tip;
		repaint();
	}

	public String value(int i)
	{
		return values[i];
	}

	@Override
	public String getToolTipText(java.awt.event.MouseEvent e)
	{
		int i = Math.min(labels.length - 1, Math.max(0, e.getX() * labels.length / Math.max(1, getWidth())));
		return tips[i];
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, 38);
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
			g.fillRect(0, 0, w, getHeight());
			int col = (w - 12) / labels.length;
			for (int i = 0; i < labels.length; i++)
			{
				int x = 6 + i * col;
				Txt.paintSegs(g, Collections.singletonList(Seg.of(labels[i], Theme.MUTED)), Theme.small(), SwingConstants.LEFT, x, 3, col - 4, 14);
				Txt.paintSegs(g, Collections.singletonList(Seg.of(values[i], colors[i])), Theme.regular(), SwingConstants.LEFT, x, 17, col - 4, 18);
			}
		}
		finally
		{
			g.dispose();
		}
	}

	@Override
	public void addNotify()
	{
		super.addNotify();
		setToolTipText(""); // enables per-column tooltips
	}
}
