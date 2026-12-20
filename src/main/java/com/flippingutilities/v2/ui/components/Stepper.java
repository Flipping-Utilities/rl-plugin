package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.SwingConstants;

/**
 * "① Choose — ② Preview — ③ Still own?": the steps of a flow with the current one highlighted, done ones ticked. The
 * list always shows every step that applies to the current choices, so the count never jumps without a visible reason.
 */
public class Stepper extends JComponent
{
	private static final int DOT = 14;
	private List<String> steps = Collections.emptyList();
	private int current = 1;
	/** 1-based step that doesn't apply to the current choices: drawn greyed, never numbered as next. */
	private int skipped = -1;

	public Stepper()
	{
		setFont(Theme.small());
	}

	/** Steps in order; {@code current} is 1-based. */
	public Stepper set(int current, String... steps)
	{
		this.steps = new ArrayList<>(Arrays.asList(steps));
		this.current = current;
		repaint();
		return this;
	}

	/** Greys out a step that doesn't apply (it stays listed so the count never changes). */
	public Stepper skip(int step)
	{
		skipped = step;
		repaint();
		return this;
	}

	/** "Step 2 of 3 · Choose, Preview, Still own?" (tests, accessibility). */
	public String text()
	{
		return "Step " + current + " of " + steps.size() + " · " + String.join(", ", steps);
	}

	@Override
	public String getToolTipText()
	{
		return text();
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, DOT + 4);
	}

	@Override
	protected void paintComponent(Graphics g0)
	{
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			FontMetrics fm = g.getFontMetrics(getFont());
			int n = steps.size();
			if (n == 0)
			{
				return;
			}
			int[] widths = new int[n];
			int total = 0;
			for (int i = 0; i < n; i++)
			{
				widths[i] = DOT + 4 + fm.stringWidth(steps.get(i));
				total += widths[i];
			}
			int gap = n > 1 ? Math.max(8, Math.min(40, (getWidth() - total) / (n - 1))) : 0;
			int x = 0;
			int y = (getHeight() - DOT) / 2;
			for (int i = 0; i < n; i++)
			{
				int step = i + 1;
				boolean skip = step == skipped;
				boolean done = step < current && !skip;
				boolean on = step == current;
				Color c = skip ? Theme.FAINT : on ? Theme.ORANGE : done ? Theme.GREEN : Theme.DIM;
				g.setColor(on ? Theme.ORANGE : Theme.CARD);
				g.fillOval(x, y, DOT, DOT);
				g.setColor(c);
				g.drawOval(x, y, DOT - 1, DOT - 1);
				if (done)
				{
					Glyph.CHECK.paint(g, x + 3, y + 3, 8, Theme.GREEN);
				}
				else
				{
					Txt.paintSegs(g, Collections.singletonList(Seg.of(String.valueOf(step), on ? Theme.BG : skip ? Theme.MID : Theme.LIGHT)), getFont(),
						SwingConstants.CENTER, x, y, DOT, DOT);
				}
				Txt.paintSegs(g, Collections.singletonList(Seg.of(steps.get(i), on ? Theme.TEXT : skip ? Theme.MID : Theme.LIGHT)), getFont(),
					SwingConstants.LEFT, x + DOT + 4, y, widths[i] - DOT - 4, DOT);
				x += widths[i];
				if (i < n - 1)
				{
					g.setColor(Theme.RULE);
					g.drawLine(x + 3, y + DOT / 2, x + gap - 4, y + DOT / 2);
				}
				x += gap;
			}
		}
		finally
		{
			g.dispose();
		}
	}
}
