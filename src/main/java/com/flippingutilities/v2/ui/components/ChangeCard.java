package com.flippingutilities.v2.ui.components;

import com.flippingutilities.v2.ui.model.ChangePreview;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.JComponent;
import javax.swing.SwingConstants;
import javax.swing.Timer;

/**
 * Exactly what the picked answer changes: the profit, then what else ("Kept 1 -> 0"). Without a change it says what is
 * missing, in the same place and as tall as two lines at least, so the button under it seldom moves.
 */
public final class ChangeCard extends JComponent
{
	private static final int LINE = 15;
	private static final int PAD = 6;
	private static final int LEAST = 2;
	/** A change is mostly known sooner than this: until then the last one stays, so nothing blinks. */
	private static final int MOMENT_MS = 150;

	private List<ChangePreview.Line> lines = Collections.emptyList();
	private String words = "";
	/** The answer the change on screen is of. */
	private String of;
	private final Timer slow = new Timer(MOMENT_MS, e -> say("Working it out…"));

	public ChangeCard()
	{
		slow.setRepeats(false);
	}

	/** @param of the answer it is the change of, with what was typed for it */
	public void show(ChangePreview p, String of)
	{
		slow.stop();
		this.of = of;
		set(p.getLines(), "");
	}

	public void say(String words)
	{
		slow.stop();
		of = null;
		set(Collections.emptyList(), words);
	}

	/**
	 * The change of this answer is being read. False when another one's is on screen: that one can't be applied for this
	 * answer, and it goes when the reading takes long.
	 */
	public boolean awaits(String of)
	{
		if (of.equals(this.of))
		{
			return true;
		}
		slow.start();
		return false;
	}

	private void set(List<ChangePreview.Line> lines, String words)
	{
		if (!lines.equals(this.lines) || !words.equals(this.words))
		{
			this.lines = lines;
			this.words = words;
			revalidate();
			repaint();
		}
	}

	/** Whether a change is on screen, not words. */
	public boolean isChange()
	{
		return !lines.isEmpty();
	}

	public String text()
	{
		return lines.isEmpty() ? words : lines.stream().map(l -> l.getLabel() + " " + value(l)).collect(Collectors.joining(", "));
	}

	private static String value(ChangePreview.Line l)
	{
		return (l.getBefore() == null ? "" : l.getBefore() + " " + Seg.ARROW + " ") + l.getAfter();
	}

	/** Green and red for money only: a level or a count that goes down is no loss. */
	private static Color color(ChangePreview.Line l)
	{
		return !l.getLabel().startsWith("Profit") || l.getDirection() == 0 ? Theme.TEXT : l.getDirection() > 0 ? Theme.GAIN : Theme.LOSS;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, Math.max(LEAST, lines.size()) * LINE + PAD);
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
			int y = (getHeight() - Math.max(1, lines.size()) * LINE) / 2;
			if (lines.isEmpty())
			{
				Txt.paintSegs(g, Collections.singletonList(Seg.of(words, Theme.DETAIL)), Theme.small(), SwingConstants.LEFT, PAD, y, w - 2 * PAD, LINE);
			}
			for (ChangePreview.Line l : lines)
			{
				List<Seg> value = Collections.singletonList(Seg.of(value(l), color(l)));
				int valueW = Txt.width(g, value, Theme.small());
				Txt.paintSegs(g, value, Theme.small(), SwingConstants.LEFT, w - PAD - valueW, y, valueW, LINE);
				Txt.paintSegs(g, Collections.singletonList(Seg.of(l.getLabel(), Theme.DETAIL)), Theme.small(), SwingConstants.LEFT, PAD, y,
					w - 2 * PAD - valueW - 6, LINE);
				y += LINE;
			}
		}
		finally
		{
			g.dispose();
		}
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
					return text().replace(Seg.ARROW, "to");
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
}
