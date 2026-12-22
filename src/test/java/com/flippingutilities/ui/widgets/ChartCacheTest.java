package com.flippingutilities.ui.widgets;

import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.uiutilities.CustomColors;
import com.flippingutilities.ui.uiutilities.GraphLoadState;
import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.MouseEvent;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;
import javax.swing.JPanel;
import net.runelite.client.ui.FontManager;
import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The chart drawn from its kept image ({@link TimeSeriesChart#renderCached}) looks like the chart drawn directly
 * ({@link TimeSeriesChart#render}), and never shows something out of date.
 */
public class ChartCacheTest
{
	/** 2026-12-22 15:00:07 UTC. */
	private static final long NOW = 1_797_951_607_000L;
	private static final int W = 760;
	private static final int H = 330;
	private static final AffineTransform ONE = new AffineTransform();

	private long clock = NOW;
	private final ChartLayer layer = new ChartLayer();

	private static ChartConfig overlayConfig()
	{
		return ChartConfig.builder().labelFont(FontManager.getRunescapeSmallFont()).build();
	}

	private static ChartConfig sidebarConfig()
	{
		return ChartConfig.builder().labelFont(FontManager.getRunescapeSmallFont()).rightPadding(6).topPadding(8).bottomPadding(18)
			.volumeBars(true).markNoData(true).lowLineDash(new float[]{4f, 2f}).build();
	}

	/** A price series over the whole window with gaps, starting a bit late so the "no data" band shows. */
	private static List<TimeseriesPoint> series(Timestep step, long base, long seed)
	{
		Random r = new Random(seed);
		long range = step.getMaxTimeRangeSeconds();
		List<TimeseriesPoint> out = new ArrayList<>();
		long high = base;
		for (int i = 40; i <= 288; i++)
		{
			high += (long) (base * 0.002 * (r.nextDouble() - 0.5));
			Long h = r.nextInt(9) == 0 ? null : (Long) high;
			Long l = r.nextInt(9) == 0 ? null : (Long) (high - base / 60);
			out.add(new TimeseriesPoint(NOW / 1000 - range + range * i / 290, h, l, (long) r.nextInt(500), (long) r.nextInt(500)));
		}
		return out;
	}

	private TimeSeriesChart chart(ChartConfig config, Timestep step, long base, Rectangle box)
	{
		TimeSeriesChart c = new TimeSeriesChart(config, () -> clock);
		c.setDataSeries(new TimeseriesResponse(series(step, base, base)), step, base + base / 200);
		c.setPreferredLocation(new Point(box.x, box.y));
		c.setPreferredSize(new Dimension(box.width, box.height));
		return c;
	}

	private static void annotate(TimeSeriesChart c, long base)
	{
		c.setReferenceLines(Arrays.asList(new TimeSeriesChart.ReferenceLine(base - base / 150, "Avg cost", new Color(0xB0, 0xA8, 0x98)),
			new TimeSeriesChart.ReferenceLine(base + base / 120, "Break-even", CustomColors.CHART_BREAK_EVEN)));
		c.setFillDots(Arrays.asList(new TimeSeriesChart.FillDot(NOW / 1000 - 9_000, base, true),
			new TimeSeriesChart.FillDot(NOW / 1000 - 30, base + base / 300, false)));
	}

	/** An empty picture, as with the GPU plugin: whatever is drawn stays exactly as it was drawn. */
	private static BufferedImage empty()
	{
		return new BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB_PRE);
	}

	/** A busy "game" with the chart's half see-through panel over it. */
	private static BufferedImage game(int type)
	{
		BufferedImage img = new BufferedImage(W, H, type);
		Random r = new Random(5);
		for (int y = 0; y < H; y++)
		{
			for (int x = 0; x < W; x++)
			{
				img.setRGB(x, y, 0xff000000 | r.nextInt(0x1000000));
			}
		}
		Graphics2D g = img.createGraphics();
		g.setColor(CustomColors.CHART_PANEL_BG);
		g.fillRect(0, 0, W, H);
		g.dispose();
		return img;
	}

	private static BufferedImage paint(BufferedImage target, AffineTransform t, Rectangle box, Consumer<Graphics2D> render)
	{
		Graphics2D g = target.createGraphics();
		try
		{
			g.setTransform(t);
			g.setClip(box);
			render.accept(g);
		}
		finally
		{
			g.dispose();
		}
		return target;
	}

	private static int[] pixels(BufferedImage img)
	{
		return img.getRGB(0, 0, img.getWidth(), img.getHeight(), null, 0, img.getWidth());
	}

	private static int maxDifference(BufferedImage a, BufferedImage b)
	{
		int[] pa = pixels(a);
		int[] pb = pixels(b);
		int max = 0;
		for (int i = 0; i < pa.length; i++)
		{
			for (int shift = 0; shift < 32; shift += 8)
			{
				max = Math.max(max, Math.abs((pa[i] >> shift & 0xff) - (pb[i] >> shift & 0xff)));
			}
		}
		return max;
	}

	/** The kept image, without a panel behind the chart: the clip of {@link #paint} is the panel. */
	private Consumer<Graphics2D> cached(TimeSeriesChart c)
	{
		return g -> c.renderCached(g, layer, new Rectangle(0, 0, 640, 220), "no panel", panel -> { });
	}

	private void assertSame(String what, TimeSeriesChart c, AffineTransform t, Rectangle box)
	{
		int[] direct = pixels(paint(empty(), t, box, c::render));
		assertTrue(what + ": nothing drawn", Arrays.stream(direct).anyMatch(p -> p != 0));
		// twice: just drawn, and copied from the kept image
		for (int i = 0; i < 2; i++)
		{
			assertArrayEquals(what, direct, pixels(paint(empty(), t, box, cached(c))));
		}
	}

	private void everyState(ChartConfig config)
	{
		AffineTransform[] scales = {ONE, AffineTransform.getTranslateInstance(9, 4), AffineTransform.getScaleInstance(1.25, 1.25),
			AffineTransform.getScaleInstance(1.5, 1.5), new AffineTransform(1.1, 0, 0, 1.3, 2.4, 0.7)};
		Rectangle[] boxes = {new Rectangle(14, 30, 505, 176), new Rectangle(5, 27, 489, 112), new Rectangle(3, 3, 225, 140),
			new Rectangle(101, 7, 320, 80)};
		int shade = 0;
		for (Timestep step : Timestep.values())
		{
			for (Rectangle box : boxes)
			{
				for (AffineTransform t : scales)
				{
					long base = step == Timestep.ONE_HOUR ? 105 : step == Timestep.SIX_HOURS ? 3_141_000_000L : 1_515_000;
					String what = step + " " + box + " " + t;
					TimeSeriesChart c = chart(config, step, base, box);
					assertSame(what, c, t, box);
					annotate(c, base);
					assertSame(what + " lines and dots", c, t, box);
					c.setOfferPrice(base * 2);
					assertSame(what + " far offer", c, t, box);
					c.setFitToData(true);
					assertSame(what + " fit", c, t, box);
					c.setOfferPrice(base / 2);
					c.setHoveredPriceY(box.y + 40);
					assertSame(what + " price line", c, t, box);
					c.setHoveredPoint(c.getHoveredDataPoint(box.x + 120, box.y + 40));
					assertSame(what + " crosshair", c, t, box);

					// over the game, half-transparent pixels are rounded once more or once less
					int type = box.width == 505 ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB_PRE;
					shade = Math.max(shade, maxDifference(paint(game(type), t, box, c::render), paint(game(type), t, box, cached(c))));
				}
			}
		}
		assertTrue("largest shade difference over the game: " + shade, shade <= 2);
	}

	@Test
	public void sameAsDrawnDirectlyInEveryStateAndSize()
	{
		everyState(overlayConfig());
	}

	@Test
	public void sameWithVolumeBarsAndDashes()
	{
		everyState(sidebarConfig());
	}

	/** Over the game, the labels are the same pixels, shade included. */
	@Test
	public void labelsOverTheGameAreTheSamePixels()
	{
		Rectangle box = new Rectangle(14, 30, 505, 176);
		TimeSeriesChart c = chart(overlayConfig(), Timestep.FIVE_MINUTES, 1_515_000, box);
		annotate(c, 1_515_000);
		int[] direct = pixels(paint(game(BufferedImage.TYPE_INT_RGB), ONE, box, c::render));
		int[] cached = pixels(paint(game(BufferedImage.TYPE_INT_RGB), ONE, box, cached(c)));
		int labels = 0;
		for (int i = 0; i < direct.length; i++)
		{
			boolean label = direct[i] == CustomColors.CHART_LABEL.getRGB();
			assertEquals(label, cached[i] == CustomColors.CHART_LABEL.getRGB());
			labels += label ? 1 : 0;
		}
		assertTrue("label pixels: " + labels, labels > 300);
	}

	@Test
	public void everyChangeShowsAtOnce()
	{
		Rectangle box = new Rectangle(14, 30, 505, 176);
		TimeSeriesChart c = chart(overlayConfig(), Timestep.FIVE_MINUTES, 1_515_000, box);
		TimeseriesResponse data = new TimeseriesResponse(series(Timestep.FIVE_MINUTES, 1_515_000, 3));
		TimeSeriesChart.ReferenceLine line = new TimeSeriesChart.ReferenceLine(1_510_000, "Avg cost", Color.PINK);
		Map<String, Runnable> changes = new LinkedHashMap<>();
		changes.put("data", () -> c.setDataSeries(data, Timestep.FIVE_MINUTES, 1_515_000));
		changes.put("a point added to the same data", () -> data.getData().add(new TimeseriesPoint(NOW / 1000 - 5, 1_580_000L, 1_570_000L)));
		changes.put("offer price", () -> c.setOfferPrice(1_530_000));
		changes.put("lines", () -> c.setReferenceLines(Collections.singletonList(line)));
		changes.put("line colour", () -> c.setReferenceLines(Collections.singletonList(
			new TimeSeriesChart.ReferenceLine(line.getPrice(), line.getLabel(), Color.RED))));
		changes.put("fills", () -> c.setFillDots(Collections.singletonList(new TimeSeriesChart.FillDot(NOW / 1000 - 9_000, 1_515_000, true))));
		changes.put("far offer", () -> c.setOfferPrice(2_000_000));
		changes.put("fit", () -> c.setFitToData(true));
		changes.put("duration", () -> c.setDataSeries(data, Timestep.ONE_HOUR, 1_515_000));
		changes.put("size", () -> {
			box.height = 150;
			c.setPreferredSize(box.getSize());
		});
		changes.put("time", () -> clock += 36_000_000);

		int[] last = pixels(paint(empty(), ONE, box, cached(c)));
		for (Map.Entry<String, Runnable> change : changes.entrySet())
		{
			change.getValue().run();
			int[] cached = pixels(paint(empty(), ONE, box, cached(c)));
			assertArrayEquals(change.getKey(), pixels(paint(empty(), ONE, box, c::render)), cached);
			assertFalse(change.getKey() + " changed nothing", Arrays.equals(last, cached));
			last = cached;
		}

		// the target's scale, place and hints
		for (AffineTransform t : new AffineTransform[]{AffineTransform.getScaleInstance(1.5, 1.5),
			AffineTransform.getTranslateInstance(0.5, 0.25), AffineTransform.getTranslateInstance(30, 12), ONE})
		{
			assertSame("target " + t, c, t, box);
		}
		Consumer<Graphics2D> pure = g -> g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
		assertArrayEquals(pixels(paint(empty(), ONE, box, pure.andThen(c::render))),
			pixels(paint(empty(), ONE, box, pure.andThen(cached(c)))));

		// data gone: nothing is drawn, not the old picture
		c.setDataSeries(null, Timestep.ONE_HOUR, 0);
		assertTrue(Arrays.stream(pixels(paint(empty(), ONE, box, cached(c)))).allMatch(p -> p == 0));
	}

	@Test
	public void theTimeAxisIsAtMostAMinuteOld()
	{
		Rectangle box = new Rectangle(14, 30, 505, 176);
		TimeSeriesChart c = new TimeSeriesChart(overlayConfig(), () -> clock);
		// nothing leaves the window meanwhile, so only the clock can ask for a new picture
		c.setDataSeries(new TimeseriesResponse(series(Timestep.FIVE_MINUTES, 1_515_000, 1).subList(50, 200)), Timestep.FIVE_MINUTES, 0);
		c.setPreferredLocation(box.getLocation());
		c.setPreferredSize(box.getSize());
		int[] first = pixels(paint(empty(), ONE, box, cached(c)));
		clock = NOW + 59_000;
		assertArrayEquals("kept for a minute", first, pixels(paint(empty(), ONE, box, cached(c))));
		for (long at : new long[]{NOW + 60_000, NOW + 200_000, NOW - 3_600_000})
		{
			clock = at;
			assertArrayEquals(pixels(paint(empty(), ONE, box, c::render)), pixels(paint(empty(), ONE, box, cached(c))));
		}
	}

	@Test
	public void rotatedOrFadedTargetsAreDrawnDirectly()
	{
		Rectangle box = new Rectangle(60, 60, 400, 150);
		TimeSeriesChart c = chart(overlayConfig(), Timestep.FIVE_MINUTES, 1_515_000, box);
		assertSame("rotated", c, AffineTransform.getRotateInstance(0.1), box);
		Consumer<Graphics2D> faded = g -> g.setComposite(AlphaComposite.SrcOver.derive(0.5f));
		assertArrayEquals(pixels(paint(empty(), ONE, box, faded.andThen(c::render))),
			pixels(paint(empty(), ONE, box, faded.andThen(cached(c)))));
	}

	@Test
	public void theTargetKeepsItsTransformAndClip()
	{
		Rectangle box = new Rectangle(14, 30, 505, 176);
		Rectangle clip = new Rectangle(0, 0, 100, 60);
		TimeSeriesChart c = chart(overlayConfig(), Timestep.FIVE_MINUTES, 1_515_000, box);
		AffineTransform t = AffineTransform.getTranslateInstance(3, 2);
		BufferedImage img = paint(empty(), t, clip, g -> {
			cached(c).accept(g);
			assertEquals(t, g.getTransform());
			assertEquals(clip, g.getClip());
		});
		for (int y = 0; y < H; y++)
		{
			for (int x = 0; x < W; x++)
			{
				boolean inside = x >= 14 + 3 && x < 100 + 3 && y >= 30 + 2 && y < 60 + 2;
				assertTrue("outside the clip: " + x + ", " + y, inside || img.getRGB(x, y) == 0);
			}
		}
	}

	private static int[] frame(ChartStateFixtures.OverlayFixture f)
	{
		return pixels(paint(empty(), ONE, new Rectangle(0, 0, W, H), f.overlay::render));
	}

	/** An overlay with no price history (so no clock) and its duration chosen before its first frame. */
	private static int[] freshFrame(OfferGraphChartOverlay.GraphDuration duration, Rectangle chat)
	{
		ChartStateFixtures.OverlayFixture f = new ChartStateFixtures.OverlayFixture();
		f.chatBounds = chat;
		f.overlay.setSelectedDuration(duration);
		f.complete(GraphLoadState.EMPTY);
		return frame(f);
	}

	private static MouseEvent press(int x, int y)
	{
		return new MouseEvent(new JPanel(), MouseEvent.MOUSE_PRESSED, 0, 0, x, y, 1, false);
	}

	@Test
	public void theOverlaysButtonsFollowClicksAndTheChatbox()
	{
		Rectangle here = new Rectangle(0, 0, 500, 200);
		ChartStateFixtures.OverlayFixture f = new ChartStateFixtures.OverlayFixture();
		f.chatBounds = here;
		f.complete(GraphLoadState.EMPTY);
		int[] day = frame(f);
		assertArrayEquals(freshFrame(OfferGraphChartOverlay.GraphDuration.ONE_DAY, here), day);

		f.overlay.mousePressed(press(50, 15));
		f.complete(GraphLoadState.EMPTY);
		int[] week = frame(f);
		assertFalse(Arrays.equals(day, week));
		assertArrayEquals(freshFrame(OfferGraphChartOverlay.GraphDuration.ONE_WEEK, here), week);

		f.overlay.mousePressed(press(160, 15));
		int[] fit = frame(f);
		assertFalse("the Fit button shows it is on", Arrays.equals(week, fit));

		// the chatbox moved: the same picture elsewhere, and the buttons are where they are drawn
		f.chatBounds = new Rectangle(120, 60, 500, 200);
		int[] moved = frame(f);
		for (int y = 0; y < 200; y++)
		{
			assertArrayEquals(Arrays.copyOfRange(fit, y * W, y * W + 500), Arrays.copyOfRange(moved, (y + 60) * W + 120, (y + 60) * W + 620));
		}
		f.overlay.mousePressed(press(120 + 20, 60 + 15)); // the day's prices are still known: no request
		f.overlay.mousePressed(press(120 + 160, 60 + 15));
		f.chatBounds = here;
		assertArrayEquals("back to one day without Fit", day, frame(f));
	}
}
