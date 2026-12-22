package com.flippingutilities.ui.widgets;

import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import net.runelite.client.ui.FontManager;

/**
 * Prints what the in-game price chart and its overlay cost per frame (CPU time and memory allocated), with the
 * mouse still and moving. Not a test: run {@code main} on the test runtime classpath.
 */
public final class ChartFrameProbe
{
	private static final com.sun.management.ThreadMXBean THREADS =
		(com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
	private static final int FRAMES = 1000;

	private ChartFrameProbe()
	{
	}

	private static void frames(String what, Runnable frame)
	{
		for (int i = 0; i < FRAMES; i++)
		{
			frame.run();
		}
		double[] us = new double[9];
		long id = Thread.currentThread().getId();
		long allocated = THREADS.getThreadAllocatedBytes(id);
		for (int k = 0; k < us.length; k++)
		{
			long cpu = THREADS.getCurrentThreadCpuTime();
			for (int i = 0; i < FRAMES; i++)
			{
				frame.run();
			}
			us[k] = (THREADS.getCurrentThreadCpuTime() - cpu) / 1e3 / FRAMES;
		}
		double kb = (THREADS.getThreadAllocatedBytes(id) - allocated) / 1024.0 / FRAMES / us.length;
		Arrays.sort(us);
		System.out.printf("%-34s %6.1f us CPU [%.1f to %.1f], %5.1f KB per frame%n", what, us[us.length / 2], us[0], us[us.length - 1], kb);
	}

	/** A full day of five-minute prices, as the site sends them. */
	static List<TimeseriesPoint> day()
	{
		long now = System.currentTimeMillis() / 1000;
		Random r = new Random(7);
		long high = 15_150_000;
		List<TimeseriesPoint> points = new ArrayList<>();
		for (int i = 0; i < 288; i++)
		{
			high += r.nextInt(30_001) - 14_700;
			points.add(new TimeseriesPoint(now - (288 - i) * 299L, high, high - 60_000 - r.nextInt(20_000)));
		}
		return points;
	}

	public static void main(String[] args) throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		BufferedImage canvas = new BufferedImage(765, 503, BufferedImage.TYPE_INT_ARGB_PRE);
		Graphics2D g = canvas.createGraphics();
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

		TimeSeriesChart chart = new TimeSeriesChart(ChartConfig.builder().labelFont(FontManager.getRunescapeSmallFont()).build());
		chart.setDataSeries(new TimeseriesResponse(day()), Timestep.FIVE_MINUTES, 15_200_000L);
		chart.setPreferredLocation(new Point(14, 30));
		chart.setPreferredSize(new Dimension(489, 112));
		int[] x = {0};
		Runnable move = () -> {
			x[0] = (x[0] + 1) % 400;
			chart.setHoveredPriceY(50 + x[0] % 60);
			chart.setHoveredPoint(chart.getHoveredDataPoint(60 + x[0], 50 + x[0] % 60));
		};
		frames("chart, drawn directly", () -> chart.render(g));
		frames("chart, drawn directly, mouse moves", () -> {
			move.run();
			chart.render(g);
		});

		ChartStateFixtures.OverlayFixture fixture = new ChartStateFixtures.OverlayFixture();
		fixture.chatBounds = new java.awt.Rectangle(0, 338, 519, 142);
		StringBuilder json = new StringBuilder("{\"data\":[");
		for (TimeseriesPoint p : day())
		{
			json.append(json.length() > 9 ? "," : "").append("{\"timestamp\":").append(p.getTimestamp()).append(",\"avgHighPrice\":")
				.append(p.getAvgHighPrice()).append(",\"avgLowPrice\":").append(p.getAvgLowPrice()).append('}');
		}
		fixture.http.calls.get(0).respond(200, json.append("]}").toString());
		frames("whole overlay, no mouse", () -> fixture.overlay.render(g));
		fixture.mouse = new net.runelite.api.Point(200, 410);
		frames("whole overlay, mouse still", () -> fixture.overlay.render(g));
		frames("whole overlay, mouse moves", () -> {
			x[0] = (x[0] + 1) % 400;
			fixture.mouse = new net.runelite.api.Point(60 + x[0], 390 + x[0] % 60);
			fixture.overlay.render(g);
		});
	}
}
