package com.flippingutilities.v2.ui;

import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.itemview.ItemChartComponent;
import com.flippingutilities.ui.uiutilities.CustomColors;
import com.flippingutilities.ui.uiutilities.GraphLoadState;
import com.flippingutilities.v2.ui.components.ChartLegend;
import com.flippingutilities.v2.ui.components.ChipBar;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The item's prices over a day, week, month or year, with your trades and your break-even price drawn in. */
final class ItemChart extends Stack
{
	/** Trades of one side closer together than this part of the range are one mark: a triangle is that wide. */
	private static final int SLOTS = 24;
	private static final int HEIGHT = 146;

	private final SidebarController ctl;
	private final ChipBar<Timestep> ranges = new ChipBar<>();
	private final ItemChartComponent chart;
	private final ChartLegend legend = new ChartLegend();
	private Timestep range = Timestep.ONE_HOUR;
	private int itemId;
	private List<ItemPageSnapshot.ChartFill> trades = Collections.emptyList();

	ItemChart(SidebarController ctl)
	{
		super(3);
		this.ctl = ctl;
		chart = new ItemChartComponent(HEIGHT);
		for (Timestep t : Timestep.values())
		{
			ranges.add(t, t == Timestep.FIVE_MINUTES ? "1d" : t == Timestep.ONE_HOUR ? "1w" : t == Timestep.SIX_HOURS ? "1m" : "1y");
		}
		ranges.fill(true);
		ranges.setSelected(range);
		ranges.onSelect(this::select);
		ranges.setToolTipText("Chart range");
		chart.setOnRetry(this::load);
		add(ranges);
		add(chart);
		add(legend);
		legend.setVisible(false);
	}

	void show(int itemId)
	{
		if (itemId != this.itemId)
		{
			// what was drawn is the other item's
			this.itemId = itemId;
			trades = Collections.emptyList();
			chart.setFills(null);
			chart.setBreakEven(null);
		}
		load();
	}

	void set(Long breakEven, List<ItemPageSnapshot.ChartFill> trades)
	{
		this.trades = trades;
		chart.setBreakEven(breakEven);
		marks();
	}

	void select(Timestep t)
	{
		range = t;
		ranges.setSelected(t);
		load();
	}

	private void load()
	{
		if (ctl.sources().getMarket() == null || itemId <= 0)
		{
			return;
		}
		Timestep t = range;
		int id = itemId;
		chart.showLoading();
		legend.setVisible(false);
		ctl.loadAsync("itemChart", id + "/" + t, () -> ctl.sources().getMarket().series(id, t), r -> shown(r, t), e -> shown(null, t));
	}

	private void shown(TimeseriesResponse r, Timestep t)
	{
		if (r == null)
		{
			chart.showError();
		}
		else
		{
			chart.showData(r, t);
		}
		marks();
	}

	/** Your trades in the range, those of one side close together as one mark at their average price: {ms, price, buy ? 1 : 0}. */
	static List<long[]> marks(List<ItemPageSnapshot.ChartFill> trades, long now, long rangeMs)
	{
		long slot = Math.max(1, rangeMs / SLOTS);
		// quantity, time x quantity, price x quantity
		Map<String, double[]> by = new LinkedHashMap<>();
		for (ItemPageSnapshot.ChartFill f : trades)
		{
			if (f.getAtMs() < now - rangeMs || f.getAtMs() > now)
			{
				continue;
			}
			double[] sum = by.computeIfAbsent((f.isBuy() ? "b" : "s") + (now - f.getAtMs()) / slot, k -> new double[3]);
			sum[0] += f.getQty();
			sum[1] += (double) f.getAtMs() * f.getQty();
			sum[2] += (double) f.getUnitPrice() * f.getQty();
		}
		List<long[]> out = new ArrayList<>();
		by.forEach((k, sum) -> out.add(new long[]{Math.round(sum[1] / sum[0]), Math.round(sum[2] / sum[0]), k.startsWith("b") ? 1 : 0}));
		return out;
	}

	private void marks()
	{
		chart.setFills(marks(trades, ctl.sources().now(), 1000L * range.getMaxTimeRangeSeconds()));
		boolean ready = chart.getState() == GraphLoadState.READY;
		legend.setVisible(ready);
		if (!ready)
		{
			return;
		}
		boolean[] kinds = chart.fillKinds();
		legend.clear().row().add(ChartLegend.Mark.DASHED_LINE, CustomColors.CHART_INSTASELL, "buy")
			.add(ChartLegend.Mark.LINE, CustomColors.CHART_INSTABUY, "sell");
		if (chart.hasBreakEven())
		{
			legend.add(ChartLegend.Mark.DASH, ItemChartComponent.BREAK_EVEN, "break-even");
		}
		legend.row();
		if (kinds[0])
		{
			legend.add(ChartLegend.Mark.TRI_UP, ItemChartComponent.BUY_DOT, "you bought");
		}
		if (kinds[1])
		{
			legend.add(ChartLegend.Mark.TRI_DOWN, ItemChartComponent.SELL_DOT, "you sold");
		}
		legend.right(ctl.sources().getMarket().attribution().replace("prices: ", "")).commit();
	}

	ItemChartComponent chart()
	{
		return chart;
	}

	ChartLegend legend()
	{
		return legend;
	}
}
