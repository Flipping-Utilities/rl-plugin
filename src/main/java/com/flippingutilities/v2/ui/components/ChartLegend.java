package com.flippingutilities.v2.ui.components;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.SwingConstants;

/**
 * The key under the item chart: what each line and marker is. Row 1 names the market lines (always on screen),
 * row 2 only what is drawn right now (your buys / sells, the break-even line), so the legend never lists a mark
 * you can't find. Same words as the Market grid: the high line is the sell price, the low line the buy price.
 */
public class ChartLegend extends JComponent
{
	public enum Mark
	{
		LINE, DASH,
		/** The dashed buy price line (long dashes; {@link #DASH} is the dotted break-even). */
		DASHED_LINE,
		/** Your buys / sells: the chart's neutral triangles (the shape is the side). */
		TRI_UP, TRI_DOWN
	}

	/** A mark with its gap, and the gap after a label. */
	private static final int MARK = 14;
	private static final int GAP = 9;

	private static final class Entry
	{
		final Mark mark;
		final Color color;
		final String label;

		Entry(Mark mark, Color color, String label)
		{
			this.mark = mark;
			this.color = color;
			this.label = label;
		}
	}

	private final List<List<Entry>> rows = new ArrayList<>();
	private String right = "";

	public ChartLegend()
	{
		setFont(Theme.small());
	}

	/** Replaces the legend: entries added with {@link #row()} / {@link #add}. */
	public ChartLegend clear()
	{
		rows.clear();
		right = "";
		return this;
	}

	public ChartLegend row()
	{
		rows.add(new ArrayList<>());
		return this;
	}

	public ChartLegend add(Mark mark, Color color, String label)
	{
		if (rows.isEmpty())
		{
			row();
		}
		rows.get(rows.size() - 1).add(new Entry(mark, color, label));
		return this;
	}

	/** Where the prices are from: at the end of the last row, or under it when that is full. */
	public ChartLegend right(String text)
	{
		right = text;
		return this;
	}

	/** Done adding: drops empty rows and resizes. */
	public void commit()
	{
		rows.removeIf(List::isEmpty);
		revalidate();
		repaint();
	}

	public String text()
	{
		StringBuilder sb = new StringBuilder();
		for (List<Entry> r : rows)
		{
			for (Entry e : r)
			{
				sb.append(sb.length() == 0 ? "" : " | ").append(e.label);
			}
		}
		return sb.append(" | ").append(right).toString();
	}

	private int lineHeight()
	{
		FontMetrics fm = getFontMetrics(getFont());
		return fm.getAscent() + fm.getDescent() + 1;
	}

	private int width(FontMetrics fm, List<Entry> row)
	{
		int w = 1;
		for (Entry e : row)
		{
			w += MARK + fm.stringWidth(e.label) + GAP;
		}
		return w;
	}

	/** Two rows of marks and a row for the source at most: the height never depends on the width, so nothing moves. */
	private boolean ownRow(FontMetrics fm, int w)
	{
		return !rows.isEmpty() && width(fm, rows.get(rows.size() - 1)) + fm.stringWidth(right) > w;
	}

	@Override
	public Dimension getPreferredSize()
	{
		int w = getWidth() > 0 ? getWidth() : 207;
		return new Dimension(0, (rows.size() + (ownRow(getFontMetrics(getFont()), w) ? 1 : 0)) * lineHeight() + 1);
	}

	@Override
	protected void paintComponent(Graphics g0)
	{
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			FontMetrics fm = g.getFontMetrics(getFont());
			int lh = lineHeight();
			int y = 1;
			for (List<Entry> r : rows)
			{
				int x = 1;
				for (Entry e : r)
				{
					mark(g, e, x, y + lh / 2);
					x += MARK;
					Txt.paintSegs(g, Collections.singletonList(Seg.of(e.label, Theme.LIGHT)), getFont(), SwingConstants.LEFT, x, y, fm.stringWidth(e.label) + 2, lh);
					x += fm.stringWidth(e.label) + GAP;
				}
				y += lh;
			}
			int ry = ownRow(fm, getWidth()) || rows.isEmpty() ? y : y - lh;
			Txt.paintSegs(g, Collections.singletonList(Seg.of(right, Theme.QUIET)), getFont(), SwingConstants.RIGHT, 0, ry, getWidth(), lh);
		}
		finally
		{
			g.dispose();
		}
	}

	private static void mark(Graphics2D g, Entry e, int x, int mid)
	{
		g.setColor(e.color);
		switch (e.mark)
		{
			case LINE:
				g.setStroke(new BasicStroke(2));
				g.drawLine(x, mid, x + 10, mid);
				break;
			case DASHED_LINE:
				g.setStroke(new BasicStroke(2, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10,
					com.flippingutilities.ui.itemview.ItemChartComponent.BUY_LINE_DASH, 0));
				g.drawLine(x, mid, x + 10, mid);
				break;
			case DASH:
				g.setStroke(new BasicStroke(1.3f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10, new float[]{2, 3}, 0));
				g.drawLine(x, mid, x + 10, mid);
				break;
			default:
				java.awt.Polygon tri = com.flippingutilities.ui.widgets.TimeSeriesChart.fillTriangle(x + 5, mid, e.mark == Mark.TRI_UP);
				g.fillPolygon(tri);
				g.setColor(Color.BLACK);
				g.drawPolygon(tri);
		}
		g.setStroke(new BasicStroke(1));
	}
}
