package com.flippingutilities.v2.ingame;

import com.flippingutilities.ui.widgets.TimeSeriesChart;
import com.flippingutilities.v2.live.Fill;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.Position;
import lombok.Value;

import java.awt.Color;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * What the offer screen's price chart adds from the live snapshot: your average cost and break-even as lines (your
 * offer line is the chart's own), and your recent fills as dots. {@link #source} builds them once per position, so
 * the chart's render just reads them.
 */
@Value
public class ChartLines
{
	public static final Color AVG_COST = new Color(0xB0, 0xA8, 0x98);
	public static final Color BREAK_EVEN = com.flippingutilities.ui.uiutilities.CustomColors.CHART_BREAK_EVEN;
	public static final ChartLines NONE = new ChartLines(Collections.emptyList(), Collections.emptyList());

	List<TimeSeriesChart.ReferenceLine> lines;
	List<TimeSeriesChart.FillDot> dots;

	/** The lines of the item asked for, built again only when its position changed. For one thread. */
	public static IntFunction<ChartLines> source(Supplier<LiveSnapshot> snapshots)
	{
		return new IntFunction<ChartLines>()
		{
			private Position position;
			private ChartLines lines = NONE;

			@Override
			public ChartLines apply(int itemId)
			{
				Position p = snapshots.get().position(itemId);
				if (p != position)
				{
					lines = of(p);
					position = p;
				}
				return lines;
			}
		};
	}

	public static ChartLines of(LiveSnapshot snap, int itemId)
	{
		return of(snap.position(itemId));
	}

	private static ChartLines of(Position p)
	{
		if (p == null)
		{
			return NONE;
		}
		List<TimeSeriesChart.ReferenceLine> lines = new ArrayList<>(2);
		if (p.holds())
		{
			if (p.avgCost() != null)
			{
				lines.add(new TimeSeriesChart.ReferenceLine(p.avgCost(), "Avg cost", AVG_COST));
			}
			if (p.getBreakEven() != null)
			{
				lines.add(new TimeSeriesChart.ReferenceLine(p.getBreakEven(), "Break-even", BREAK_EVEN));
			}
		}
		List<TimeSeriesChart.FillDot> dots = new ArrayList<>(p.getRecentFills().size());
		for (Fill f : p.getRecentFills())
		{
			dots.add(new TimeSeriesChart.FillDot(f.getAtMs() / 1000, f.getUnitPrice(), f.isBuy()));
		}
		return new ChartLines(lines, dots);
	}
}
