package com.flippingutilities.v2.ui.components;

import com.flippingutilities.v2.ui.model.ProfitBar;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.geom.Rectangle2D;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.JComponent;
import lombok.Builder;
import lombok.Singular;
import lombok.Value;

/**
 * How much, over which time: "+3.75M made this week", its small print, what isn't in it, and when it was made. One card of
 * one height: a line that comes or goes takes its room from the chart, so the list under it never moves.
 */
public class ProfitAnswer extends JComponent
{
	private static final int HEIGHT = 150;
	private static final int PAD = 6;
	/** Baselines. */
	private static final int FIRST = 18;
	private static final int SECOND = 33;
	/** Where the lines after the small print begin, and how far apart they are. */
	private static final int NOTES = 37;
	private static final int NOTE_H = 15;

	/** What is shown, already in words. */
	@Value
	@Builder
	public static class Model
	{
		/** "+3.75M", or null when nothing was sold. */
		String profit;
		Color color;
		/** "made this week", then shorter ways to say it; the first that fits shows. Without a profit: the whole sentence. */
		@Singular
		List<String> phrases;
		/** "+544K/h", or empty. */
		String rate;
		/** "21 flips · ROI 0.9%"; without a profit a hint, or empty. */
		String counts;
		/** "after 8.59M tax", or empty. */
		String tax;
		/** "2 sales not counted", or empty; then a shorter form. */
		String missing;
		String missingShort;
		/** The sales left out wait for an answer; else there is nothing to be done about them. */
		boolean canReview;
		/** "Older history is hidden", or empty. */
		String hidden;
		/** The period to go back to ("this week"), or empty. */
		String back;
		@Builder.Default
		List<ProfitBar> bars = Collections.emptyList();
	}

	private final ProfitChart chart = new ProfitChart();
	private final NoteLink missing = new NoteLink();
	private final NoteLink back = new NoteLink();
	private final NoteLink hidden = new NoteLink();
	private final NoteLink showAll = new NoteLink();
	private final Runnable onReview;
	private final Runnable onBack;
	private final Runnable onShowAll;
	private Model model;

	public ProfitAnswer(Runnable onReview, Runnable onBack, Runnable onShowAll, Consumer<ProfitBar> onBar)
	{
		this.onReview = onReview;
		this.onBack = onBack;
		this.onShowAll = onShowAll;
		chart.onOpen(onBar);
		for (JComponent c : new JComponent[]{back, missing, hidden, showAll, chart})
		{
			add(c);
		}
	}

	public void set(Model m)
	{
		if (m.equals(model))
		{
			return;
		}
		boolean resized = model == null || height(model) != height(m);
		model = m;
		back.show(m.back.isEmpty() ? null : Glyph.BACK, m.back, Theme.LINK, onBack);
		hidden.show(null, m.hidden, Theme.DETAIL, null);
		showAll.show(null, m.hidden.isEmpty() ? "" : "Show all", Theme.LINK, onShowAll);
		chart.setBars(m.bars);
		chart.setVisible(!m.bars.isEmpty());
		doLayout();
		if (resized)
		{
			revalidate();
		}
		repaint();
	}

	public Model model()
	{
		return model;
	}

	public ProfitChart chart()
	{
		return chart;
	}

	/** The way back from a bar's period (tests). */
	public PressRow back()
	{
		return back;
	}

	/** The sales left out (tests). */
	public PressRow missing()
	{
		return missing;
	}

	private static int notes(Model m)
	{
		return (m.missing.isEmpty() && m.back.isEmpty() ? 0 : 1) + (m.hidden.isEmpty() ? 0 : 1);
	}

	/** Without a sale there is no chart, and no list to keep in its place. */
	private static int height(Model m)
	{
		return !m.bars.isEmpty() || m.profit != null ? HEIGHT
			: (m.counts.isEmpty() ? FIRST : SECOND) + 9 + notes(m) * NOTE_H;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, model == null ? HEIGHT : height(model));
	}

	@Override
	public void doLayout()
	{
		if (model == null)
		{
			return;
		}
		int w = getWidth();
		int y = model.counts.isEmpty() ? NOTES - (SECOND - FIRST) : NOTES;
		if (!model.missing.isEmpty() || !model.back.isEmpty())
		{
			int backW = model.back.isEmpty() ? 0 : back.getPreferredSize().width;
			back.setBounds(w - PAD - backW, y - 4, backW, NoteLink.H);
			int room = w - 2 * PAD - backW - 6;
			FontMetrics fm = getFontMetrics(Theme.small());
			String text = fm.stringWidth(model.missing) + 16 > room ? model.missingShort : model.missing;
			missing.show(model.canReview ? Glyph.ALERT : null, text, model.canReview ? Theme.WARN : Theme.DETAIL, model.canReview ? onReview : null);
			missing.setBounds(PAD - 2, y - 4, Math.min(room, missing.getPreferredSize().width), NoteLink.H);
			y += NOTE_H;
		}
		else
		{
			missing.show(null, "", Theme.DETAIL, null);
		}
		if (!model.hidden.isEmpty())
		{
			int allW = showAll.getPreferredSize().width;
			showAll.setBounds(w - PAD - allW, y - 4, allW, NoteLink.H);
			hidden.setBounds(PAD - 2, y - 4, w - 2 * PAD - allW, NoteLink.H);
			y += NOTE_H;
		}
		chart.setBounds(PAD, y + 4, Math.max(1, w - 2 * PAD), Math.max(1, getHeight() - y - 6));
	}

	/** What the card says, on one line. */
	public String text()
	{
		if (model == null)
		{
			return "";
		}
		StringBuilder sb = new StringBuilder(model.profit == null ? "" : model.profit + " ").append(model.phrases.get(0));
		for (String s : new String[]{model.rate, model.counts, model.tax, model.missing, model.hidden})
		{
			sb.append(s.isEmpty() ? "" : ", " + s);
		}
		return sb.toString();
	}

	@Override
	public AccessibleContext getAccessibleContext()
	{
		// a bare JComponent has no accessible context of its own
		if (accessibleContext == null)
		{
			accessibleContext = new AccessibleJComponent()
			{
				@Override
				public String getAccessibleName()
				{
					return text();
				}

				@Override
				public AccessibleRole getAccessibleRole()
				{
					return AccessibleRole.PANEL;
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
			g.fillRect(0, 0, w, getHeight());
			if (model == null)
			{
				return;
			}
			int end = w - PAD - paintEnd(g, model.rate, model.color, w - PAD, FIRST);
			int x = PAD;
			if (model.profit != null)
			{
				x = paintProfit(g, x) + 7;
			}
			paintPhrase(g, x, end - x);
			Seg.of(model.counts, Theme.DETAIL).paint(g, Theme.small(), PAD, SECOND);
			paintEnd(g, model.tax, Theme.DETAIL, w - PAD, SECOND);
		}
		finally
		{
			g.dispose();
		}
	}

	/**
	 * The bold font leaves holes after some digits ("+1.6 9M" reads as two numbers), so its glyphs are set one by one, a
	 * pixel or two apart. Returns where the number ends.
	 */
	private int paintProfit(Graphics2D g, int x)
	{
		g.setColor(model.color);
		g.setFont(Theme.bold());
		for (int i = 0; i < model.profit.length(); i++)
		{
			String c = model.profit.substring(i, i + 1);
			Rectangle2D ink = Theme.bold().createGlyphVector(g.getFontRenderContext(), c).getVisualBounds();
			g.drawString(c, x - (int) Math.round(ink.getX()), FIRST);
			x += (int) Math.round(ink.getWidth()) + 1;
		}
		return x;
	}

	/** The longest way to say it that fits, in the bigger font if one does. */
	private void paintPhrase(Graphics2D g, int x, int room)
	{
		for (Font f : new Font[]{Theme.regular(), Theme.small()})
		{
			for (String p : model.phrases)
			{
				if (g.getFontMetrics(f).stringWidth(p) <= room)
				{
					Seg.of(p, Theme.TEXT).paint(g, f, x, FIRST);
					return;
				}
			}
		}
	}

	/** Small words that end at {@code right}; returns their width with the gap before them. */
	private static int paintEnd(Graphics2D g, String text, Color color, int right, int baseline)
	{
		if (text.isEmpty())
		{
			return 0;
		}
		int w = g.getFontMetrics(Theme.small()).stringWidth(text);
		Seg.of(text, color).paint(g, Theme.small(), right - w, baseline);
		return w + 6;
	}
}
