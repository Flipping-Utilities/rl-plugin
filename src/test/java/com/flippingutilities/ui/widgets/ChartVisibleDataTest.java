package com.flippingutilities.ui.widgets;

import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.google.gson.Gson;
import org.junit.Test;

import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * The chart sorts its data once per data set and keeps the visible part as a view; these check that what it draws
 * and reports is what the per-frame filter and sort gave.
 */
public class ChartVisibleDataTest
{
	static long now()
	{
		return System.currentTimeMillis() / 1000;
	}

	/** Shuffled points over two days, some without prices, a few sharing a timestamp. */
	static List<TimeseriesPoint> randomData(long seed)
	{
		Random r = new Random(seed);
		long now = now();
		List<TimeseriesPoint> out = new ArrayList<>();
		for (int i = 0; i < 400; i++)
		{
			long ts = now - 2 * 24 * 3600 + (long) r.nextInt(2 * 24 * 3600 - 600);
			if (i % 50 == 1)
			{
				ts = out.get(i - 1).getTimestamp();
			}
			Long high = r.nextInt(4) == 0 ? null : (long) (100_000 + r.nextInt(5_000));
			Long low = r.nextInt(4) == 0 ? null : (long) (98_000 + r.nextInt(5_000));
			out.add(new TimeseriesPoint(ts, high, low));
		}
		Collections.shuffle(out, r);
		return out;
	}

	static TimeseriesResponse response(List<TimeseriesPoint> data)
	{
		TimeseriesResponse res = new Gson().fromJson("{\"data\":[]}", TimeseriesResponse.class);
		res.getData().addAll(data);
		return res;
	}

	@Test
	public void cachedViewMatchesThePerFrameFilterAndSort()
	{
		for (long seed = 1; seed <= 20; seed++)
		{
			List<TimeseriesPoint> data = randomData(seed);
			TimeSeriesChart chart = new TimeSeriesChart(ChartConfig.builder().build());
			chart.setDataSeries(response(data), Timestep.FIVE_MINUTES, 0);

			List<TimeseriesPoint> expected = chart.filterAndSortData(data);
			TimeSeriesChart.Visible view = chart.visible();
			assertEquals(expected, view.points);

			boolean anyPrice = expected.stream().anyMatch(p -> p.getAvgHighPrice() != null || p.getAvgLowPrice() != null);
			assertEquals(anyPrice, chart.hasData());
			assertSame(expected.stream().filter(p -> p.getAvgHighPrice() != null).reduce((a, b) -> b).orElse(null),
				chart.getLatestInstabuyDataPoint());
			assertSame(expected.stream().filter(p -> p.getAvgLowPrice() != null).reduce((a, b) -> b).orElse(null),
				chart.getLatestInstasellDataPoint());

			Long min = null;
			Long max = null;
			for (TimeseriesPoint p : expected)
			{
				for (Long v : new Long[]{p.getAvgHighPrice(), p.getAvgLowPrice()})
				{
					if (v != null)
					{
						min = min == null ? v : Math.min(min, v);
						max = max == null ? v : Math.max(max, v);
					}
				}
			}
			assertEquals(min, view.minPrice());
			assertEquals(max, view.maxPrice());
		}
	}

	@Test
	public void viewIsReusedUntilTheWindowOrDataChanges()
	{
		List<TimeseriesPoint> data = randomData(7);
		TimeseriesResponse res = response(data);
		TimeSeriesChart chart = new TimeSeriesChart(ChartConfig.builder().build());
		chart.setDataSeries(res, Timestep.ONE_HOUR, 0);
		TimeSeriesChart.Visible week = chart.visible();
		assertSame("same frame inputs, same view", week, chart.visible());
		assertEquals(data.size(), week.points.size());

		// a shorter window drops the older points
		chart.setDataSeries(res, Timestep.FIVE_MINUTES, 0, 24 * 3600);
		TimeSeriesChart.Visible day = chart.visible();
		assertNotSame(week, day);
		assertEquals(chart.filterAndSortData(data), day.points);
		assertTrue(day.points.size() < week.points.size());

		// points added to the same response are picked up
		res.getData().add(new TimeseriesPoint(now() - 60, 123L, 120L));
		assertEquals(123L, (long) chart.getLatestInstabuyDataPoint().getAvgHighPrice());
	}

	@Test
	public void noDataAndOnlyOldData()
	{
		TimeSeriesChart chart = new TimeSeriesChart(ChartConfig.builder().build());
		assertFalse(chart.hasData());
		assertNull(chart.getLatestInstabuyDataPoint());
		chart.setDataSeries(response(Collections.singletonList(new TimeseriesPoint(now() - 3 * 24 * 3600, 5L, 4L))),
			Timestep.FIVE_MINUTES, 0);
		assertFalse(chart.hasData());
		assertNull(chart.getLatestInstasellDataPoint());
		assertEquals(0, chart.calculatePriceFromY(10, new java.awt.Rectangle(0, 0, 100, 100)));

		BufferedImage img = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = img.createGraphics();
		try
		{
			assertEquals(new Dimension(), chart.render(g));
		}
		finally
		{
			g.dispose();
		}
	}
}
