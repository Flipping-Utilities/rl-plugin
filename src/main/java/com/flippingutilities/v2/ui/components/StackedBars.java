package com.flippingutilities.v2.ui.components;

import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.ProfitBar;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import javax.swing.JComponent;
import javax.swing.SwingConstants;

/**
 * Realized profit per day (or week), stacked flips / recipes / investments, losses below the zero line in red.
 * The latest bar is outlined (today). Hovering a bar shows its day and parts in the tooltip. A legend sits under the
 * x labels; colour is backed by the legend text and the tooltip.
 */
public class StackedBars extends JComponent
{
	/** Profit is green: flips, recipes and investments are three shades of the gain green (losses are red). */
	/**
	 * One gain green, told apart by pattern rather than by three near-identical shades (which colour-blind users, and
	 * most others, can't separate): flips solid, recipes hatched, investments outlined.
	 */
	private static final Color HATCH_BG = new Color(0x2a, 0x55, 0x2a);
	private static final Color OUTLINE_BG = new Color(0x1c, 0x33, 0x1c);

	/** Paints part {@code p} (0 flips, 1 recipes, 2 investments) of a gain bar in its pattern. */
	static void paintPart(Graphics2D g, int p, int x, int y, int w, int h)
	{
		if (w <= 0 || h <= 0)
		{
			return;
		}
		switch (p)
		{
			case 0:
				g.setColor(Theme.GAIN);
				g.fillRect(x, y, w, h);
				break;
			case 1:
			{
				g.setColor(HATCH_BG);
				g.fillRect(x, y, w, h);
				java.awt.Shape clip = g.getClip();
				g.clipRect(x, y, w, h);
				g.setColor(Theme.GAIN);
				for (int d = -h; d < w + h; d += 4)
				{
					g.drawLine(x + d, y + h, x + d + h, y);
				}
				g.setClip(clip);
				break;
			}
			default:
				g.setColor(OUTLINE_BG);
				g.fillRect(x, y, w, h);
				g.setColor(Theme.GAIN);
				g.drawRect(x, y, w - 1, h - 1);
		}
	}

	private static final int CHART_H = 84;
	private static final int LABEL_H = 14;
	private static final int LEGEND_H = 14;

	private List<ProfitBar> bars = Collections.emptyList();
	private int hover = -1;

	public StackedBars()
	{
		setFont(Theme.small());
		MouseAdapter mouse = new MouseAdapter()
		{
			@Override
			public void mouseMoved(MouseEvent e)
			{
				int i = barAt(e.getX());
				if (i != hover)
				{
					hover = i;
					setToolTipText(i < 0 ? null : tooltip(bars.get(i)));
					repaint();
				}
			}

			@Override
			public void mouseExited(MouseEvent e)
			{
				hover = -1;
				repaint();
			}
		};
		addMouseListener(mouse);
		addMouseMotionListener(mouse);
	}

	public void setBars(List<ProfitBar> bars)
	{
		if (!bars.equals(this.bars))
		{
			this.bars = bars;
			repaint();
		}
	}

	public List<ProfitBar> getBars()
	{
		return bars;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, CHART_H + LABEL_H + LEGEND_H);
	}

	private int barAt(int x)
	{
		if (bars.isEmpty())
		{
			return -1;
		}
		double slot = (getWidth() - 8) / (double) bars.size();
		int i = (int) ((x - 4) / slot);
		return i >= 0 && i < bars.size() ? i : -1;
	}

	static String tooltip(ProfitBar b)
	{
		return when(b) + ": " + UiFormat.signedGp(b.total()) + " (flips " + UiFormat.signedGp(b.getFlips())
			+ ", recipes " + UiFormat.signedGp(b.getRecipes()) + ", investments " + UiFormat.signedGp(b.getInvestments()) + ")";
	}

	/** "Fri 11 Dec", "Fri 11 Dec, 14:00 to 15:00", "December 2026", "2026". */
	public static String when(ProfitBar b)
	{
		LocalDate day = b.getStart().toLocalDate();
		switch (b.getUnit())
		{
			case MINUTES:
			case HOURS:
				return UiFormat.day(day) + ", " + b.getStart().toLocalTime() + " to " + b.end().toLocalTime();
			case DAYS:
				return UiFormat.day(day);
			case MONTHS:
				return day.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + day.getYear();
			default:
				return String.valueOf(day.getYear());
		}
	}

	/** Under a bar: the hour, the weekday (up to 8 days) or the day, the month, the year. */
	private String axisLabel(ProfitBar b)
	{
		LocalDate day = b.getStart().toLocalDate();
		switch (b.getUnit())
		{
			case MINUTES:
			case HOURS:
				return b.getStart().toLocalTime().toString();
			case DAYS:
				return bars.size() <= 8 ? day.getDayOfWeek().getDisplayName(TextStyle.SHORT, Locale.ENGLISH) : String.valueOf(day.getDayOfMonth());
			case MONTHS:
				return day.getMonth().getDisplayName(TextStyle.SHORT, Locale.ENGLISH);
			default:
				return String.valueOf(day.getYear());
		}
	}

	/** The step running now, else the last one. */
	private int current()
	{
		int i = bars.size() - 1;
		while (i > 0 && bars.get(i).isFuture())
		{
			i--;
		}
		return i;
	}

	@Override
	protected void paintComponent(Graphics g0)
	{
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			int w = getWidth();
			g.setColor(Theme.CHART_BG);
			g.fillRect(0, 0, w, CHART_H);
			g.setColor(Theme.CHART_EDGE);
			g.drawRect(0, 0, w - 1, CHART_H - 1);
			if (bars.isEmpty())
			{
				Txt.paintSegs(g, Collections.singletonList(Seg.of("No sales in this period", Theme.DIM)), getFont(),
					SwingConstants.CENTER, 0, 0, w, CHART_H);
				paintLegend(g, w);
				return;
			}
			long max = 1;
			long min = 0;
			for (ProfitBar b : bars)
			{
				long pos = Math.max(0, b.getFlips()) + Math.max(0, b.getRecipes()) + Math.max(0, b.getInvestments());
				long neg = Math.min(0, b.getFlips()) + Math.min(0, b.getRecipes()) + Math.min(0, b.getInvestments());
				max = Math.max(max, pos);
				min = Math.min(min, neg);
			}
			// a label row above the bars (and below them when there are losses) holds the scale, so it never covers a bar
			int top = 14;
			int bottom = CHART_H - (min < 0 ? 13 : 3);
			double span = (double) (max - min);
			int zero = top + (int) Math.round((bottom - top) * (max / span));
			double slot = (w - 8) / (double) bars.size();
			int barW = Math.max(2, (int) Math.floor(slot) - (bars.size() > 20 ? 1 : 3));
			for (int i = 0; i < bars.size(); i++)
			{
				ProfitBar b = bars.get(i);
				int x = 4 + (int) Math.round(i * slot) + (int) ((slot - barW) / 2);
				int up = zero;
				int down = zero;
				long[] parts = {b.getFlips(), b.getRecipes(), b.getInvestments()};
				for (int p = 0; p < 3; p++)
				{
					int ph = (int) Math.round((bottom - top) * (Math.abs(parts[p]) / span));
					if (parts[p] > 0)
					{
						paintPart(g, p, x, up - ph, barW, ph);
						up -= ph;
					}
					else if (parts[p] < 0)
					{
						g.setColor(Theme.LOSS);
						g.fillRect(x, down, barW, Math.max(1, ph));
						down += Math.max(1, ph);
					}
				}
				if (i == current() || i == hover)
				{
					// today and the hovered bar get a frame; it is grey-white, not the selection orange (nothing is selected)
					g.setColor(i == hover ? Color.WHITE : Theme.LIGHT);
					g.drawRect(x - 1, Math.min(up, zero) - 1, barW + 1, Math.max(down, zero) - Math.min(up, zero) + 1);
				}
			}
			// Scale: a zero line, and the tallest bar's value on a faint line at the top (the lowest one at the bottom
			// when there are losses), so bar heights read as amounts, not just shapes.
			g.setColor(Theme.MID);
			g.drawLine(2, zero, w - 3, zero);
			java.awt.Stroke stroke = g.getStroke();
			g.setStroke(new java.awt.BasicStroke(1, java.awt.BasicStroke.CAP_BUTT, java.awt.BasicStroke.JOIN_MITER, 10, new float[]{2, 3}, 0));
			g.setColor(Theme.RULE);
			g.drawLine(2, top, w - 3, top);
			g.setStroke(stroke);
			scaleLabel(g, "max " + UiFormat.signedGp(max), 2, w);
			if (min < 0)
			{
				scaleLabel(g, "min " + UiFormat.signedGp(min), bottom + 1, w);
			}
			paintLabels(g, slot);
			paintLegend(g, w);
		}
		finally
		{
			g.dispose();
		}
	}

	/** A scale value in the label row, at the left edge. */
	private void scaleLabel(Graphics2D g, String text, int y, int w)
	{
		FontMetrics fm = g.getFontMetrics(getFont());
		Txt.paintSegs(g, Collections.singletonList(Seg.of(text, Theme.LIGHT)), getFont(), SwingConstants.LEFT, 4, y, w - 8, fm.getAscent() + 1);
	}

	private void paintLabels(Graphics2D g, double slot)
	{
		FontMetrics fm = g.getFontMetrics(getFont());
		int every = Math.max(1, (int) Math.ceil(fm.stringWidth(axisLabel(bars.get(0))) * 1.4 / slot));
		for (int i = 0; i < bars.size(); i++)
		{
			if (i % every != 0)
			{
				continue;
			}
			String label = axisLabel(bars.get(i));
			int x = 4 + (int) Math.round(i * slot);
			Txt.paintSegs(g, Collections.singletonList(Seg.of(label, Theme.DIM)), getFont(),
				SwingConstants.CENTER, x - 6, CHART_H, (int) slot + 12, LABEL_H);
		}
	}

	private void paintLegend(Graphics2D g, int w)
	{
		int y = CHART_H + LABEL_H;
		int x = 2;
		String[] names = {"flips", "recipes", "investments"};
		FontMetrics fm = g.getFontMetrics(getFont());
		for (int i = 0; i < 3; i++)
		{
			paintPart(g, i, x, y + 3, 9, 9);
			x += 12;
			Txt.paintSegs(g, Collections.singletonList(Seg.of(names[i], Theme.DIM)), getFont(), SwingConstants.LEFT, x, y, 80, LEGEND_H);
			x += fm.stringWidth(names[i]) + 9;
		}
	}
}
