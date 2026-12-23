package com.flippingutilities.ui.widgets;

import com.flippingutilities.utilities.ClockTime;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.ui.uiutilities.CustomColors;
import com.flippingutilities.ui.uiutilities.Letters;
import com.flippingutilities.ui.uiutilities.UIUtilities;
import com.flippingutilities.ui.widgets.chart.ChartBounds;
import com.flippingutilities.ui.widgets.chart.PriceRange;
import com.flippingutilities.ui.widgets.chart.TimeRange;
import net.runelite.client.ui.overlay.components.LayoutableRenderableEntity;
import lombok.extern.slf4j.Slf4j;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

@Slf4j
public final class TimeSeriesChart implements LayoutableRenderableEntity {

    private static final int PRICE_RANGE_MARGIN_DIVISOR = 10;
    /** Minimum margin as a fraction of price (1/200 = 0.5%), so flat lines on expensive items keep readable ticks. */
    private static final int MIN_PRICE_MARGIN_DIVISOR = 200;
    private static final int OFFER_ARROW_SIZE = 4;

    private static final int LABEL_PADDING = 5;
    private static final int OFFER_LABEL_OFFSET = 3;

    private static final float GRID_DASH_LENGTH = 2.0f;
    private static final float OFFER_LINE_DASH_LENGTH = 5.0f;
    private static final float STROKE_ROUND_MITER = 10.0f;
    private static final float HOVER_LINE_STROKE = 1.5f;

    private static final int DEFAULT_LEFT_PADDING = 38;
    private static final int VOLUME_BAND_GAP = 3;

    private static final String OFFER_LABEL_TEXT = "Your offer";

    // drawn every frame: allocated once
    private static final BasicStroke HOVER_STROKE = new BasicStroke(HOVER_LINE_STROKE, BasicStroke.CAP_BUTT,
            BasicStroke.JOIN_MITER, STROKE_ROUND_MITER, new float[] { 5.0f, 5.0f }, 0.0f);
    private static final BasicStroke ONE_PX = new BasicStroke(1f);
    private static final Color VOLUME_LABEL_PLATE = new Color(0, 0, 0, 170);
    private static final Color NO_DATA_SHADE = new Color(0, 0, 0, 120);
    private static final Color NO_DATA_HATCH = new Color(0x4a, 0x4a, 0x4a);
    private static final Color NO_DATA_LABEL_PLATE = new Color(0x1a, 0x1a, 0x1a);

    private final ChartConfig config;
    /** The current time in ms (tests set it). */
    private final LongSupplier clock;
    private final TickIntervalCalculator tickCalculator;
    private final BasicStroke gridStroke;
    private final BasicStroke gridSolidStroke;
    private final BasicStroke lineStroke;
    private final BasicStroke offerStroke;
    private final BasicStroke referenceStroke;

    private final Point position = new Point();
    private final Dimension dimension = new Dimension();

    // Mutable dimensions that can be updated by setPreferredSize
    private int mutableWidth;
    private int mutableHeight;

    // set on the thread that renders; the in-game chart's mouse listener reads them on the AWT thread
    private volatile TimeseriesResponse timeseries;
    private volatile Timestep timestep;
    private volatile long offerPrice;
    private volatile long maxTimeRangeSeconds; // Custom max time range (overrides timestep default)
    /** The data sorted once per data set, and its visible part (see {@link #visible()}). */
    private volatile Series series;
    private volatile Visible visible;

    // When true the price axis is scaled to the price data only; an offer outside it is shown as an edge marker.
    private volatile boolean fitToData;

    // Hover state for vertical line indicator
    private TimeseriesPoint hoveredPoint;

    // Hover state for horizontal price line indicator
    private Integer hoveredPriceY;

    /** 2.0 chart lines: average cost, break-even (your offer is {@link #offerPrice}). */
    @lombok.Value
    public static class ReferenceLine {
        long price;
        /** Written over the line with its price; empty = only the line. */
        String label;
        java.awt.Color color;
    }

    /** One of your fills: when, at what price, buy or sell. */
    @lombok.Value
    public static class FillDot {
        long timeSeconds;
        long price;
        boolean buy;
    }

    private volatile List<ReferenceLine> referenceLines = java.util.Collections.emptyList();
    private volatile List<FillDot> fillDots = java.util.Collections.emptyList();

    /**
     * A data set sorted by time once (stable, like the per-frame insertion sort it replaces), with what the frames
     * need precomputed. The visible window only drops points from the start as time passes, so the visible data is
     * always a suffix {@code sorted[from..]}.
     */
    static final class Series {
        final List<TimeseriesPoint> source;
        final int sourceSize;
        final List<TimeseriesPoint> sorted;
        final long[] timestamps;
        /** Index of the last point with an insta-buy (high) price, insta-sell (low) price, or either; -1 for none. */
        final int lastHigh;
        final int lastLow;
        final int lastPriced;
        /** Lowest and highest price of each suffix (both sides); null for a suffix without prices. */
        final Long[] suffixMin;
        final Long[] suffixMax;

        Series(List<TimeseriesPoint> source) {
            this.source = source;
            this.sourceSize = source.size();
            List<TimeseriesPoint> s = new ArrayList<>(source);
            s.sort(java.util.Comparator.comparingLong(TimeseriesPoint::getTimestamp));
            this.sorted = java.util.Collections.unmodifiableList(s);
            int n = s.size();
            timestamps = new long[n];
            suffixMin = new Long[n + 1];
            suffixMax = new Long[n + 1];
            int high = -1;
            int low = -1;
            for (int i = 0; i < n; i++) {
                TimeseriesPoint p = s.get(i);
                timestamps[i] = p.getTimestamp();
                if (p.getAvgHighPrice() != null) {
                    high = i;
                }
                if (p.getAvgLowPrice() != null) {
                    low = i;
                }
            }
            for (int i = n - 1; i >= 0; i--) {
                Long min = suffixMin[i + 1];
                Long max = suffixMax[i + 1];
                TimeseriesPoint p = s.get(i);
                for (Long price : new Long[] { p.getAvgHighPrice(), p.getAvgLowPrice() }) {
                    if (price != null) {
                        min = min == null ? price : Math.min(min, price);
                        max = max == null ? price : Math.max(max, price);
                    }
                }
                suffixMin[i] = min;
                suffixMax[i] = max;
            }
            lastHigh = high;
            lastLow = low;
            lastPriced = Math.max(high, low);
        }

        /** Index of the first point at or after {@code minTimestamp}. */
        int firstAtOrAfter(long minTimestamp) {
            int lo = 0;
            int hi = timestamps.length;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (timestamps[mid] < minTimestamp) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            return lo;
        }
    }

    /** The visible part of a {@link Series}: recomputed only when a point leaves the window or the data changes. */
    static final class Visible {
        final Series series;
        final int from;
        final List<TimeseriesPoint> points;

        Visible(Series series, int from) {
            this.series = series;
            this.from = from;
            this.points = series.sorted.subList(from, series.sorted.size());
        }

        boolean hasData() {
            return series.lastPriced >= from;
        }

        TimeseriesPoint latestHigh() {
            return series.lastHigh >= from ? series.sorted.get(series.lastHigh) : null;
        }

        TimeseriesPoint latestLow() {
            return series.lastLow >= from ? series.sorted.get(series.lastLow) : null;
        }

        Long minPrice() {
            return series.suffixMin[from];
        }

        Long maxPrice() {
            return series.suffixMax[from];
        }
    }

    /** Everything the chart's picture depends on besides the time, the hover state and the chart's own (final) config. */
    @lombok.Value
    private static class Shown {
        Visible view;
        Timestep timestep;
        long rangeSeconds;
        long offerPrice;
        boolean fitToData;
        List<ReferenceLine> lines;
        List<FillDot> dots;
        /** What is behind the chart, and where the chart is on it. */
        Object panel;
        Rectangle place;
    }

    public TimeSeriesChart(ChartConfig config) {
        this(config, System::currentTimeMillis);
    }

    TimeSeriesChart(ChartConfig config, LongSupplier clock) {
        this.clock = clock;
        this.config = config;
        this.tickCalculator = new TickIntervalCalculator();
        this.mutableWidth = config.getWidth();
        this.mutableHeight = config.getHeight();
        this.gridStroke = new BasicStroke(config.getGridStroke(), BasicStroke.CAP_BUTT,
                BasicStroke.JOIN_MITER, STROKE_ROUND_MITER,
                new float[] { GRID_DASH_LENGTH, GRID_DASH_LENGTH }, 0.0f);
        this.gridSolidStroke = new BasicStroke(config.getGridStroke());
        this.lineStroke = new BasicStroke(config.getLineStroke(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND);
        this.offerStroke = new BasicStroke(config.getReferenceStroke(), BasicStroke.CAP_BUTT,
                BasicStroke.JOIN_MITER, STROKE_ROUND_MITER,
                new float[] { OFFER_LINE_DASH_LENGTH, OFFER_LINE_DASH_LENGTH }, 0.0f);
        this.referenceStroke = new BasicStroke(config.getReferenceStroke(), BasicStroke.CAP_BUTT,
                BasicStroke.JOIN_MITER, STROKE_ROUND_MITER, new float[] { 2.0f, 3.0f }, 0.0f);
    }

    /**
     * The visible data (null without data). Sorting happens once per data set; per call this is a binary search for
     * the window's start, and a new view only when a point left the window.
     */
    Visible visible() {
        TimeseriesResponse ts = timeseries;
        if (ts == null || timestep == null || ts.getData() == null) {
            return null;
        }
        List<TimeseriesPoint> data = ts.getData();
        Series s = series;
        if (s == null || s.source != data || s.sourceSize != data.size()) {
            s = new Series(data);
            series = s;
        }
        int from = s.firstAtOrAfter(earliestVisibleTimestamp());
        Visible v = visible;
        if (v == null || v.series != s || v.from != from) {
            v = new Visible(s, from);
            visible = v;
        }
        return v;
    }

    @Override
    public Dimension render(Graphics2D g2d) {
        Visible view = visible();
        if (view == null || !view.hasData()) {
            return new Dimension();
        }

        long now = nowSeconds();
        setupRenderingHints(g2d);
        drawPicture(g2d, view, now);
        drawHover(g2d, view, now);

        dimension.setSize(mutableWidth, mutableHeight);
        return dimension;
    }

    /**
     * {@link #render} for a chart drawn every frame: the chart and the panel behind it are kept as one image and only the
     * hover lines are drawn live. The image is drawn again when anything it shows changes, and as time passes: once a
     * minute, or sooner when a pixel stands for less time than that.
     *
     * @param panelBounds where the panel is; it holds the whole chart
     * @param panel       what {@code paintPanel} draws, compared by value
     */
    Dimension renderCached(Graphics2D g2d, ChartLayer layer, Rectangle panelBounds, Object panel, Consumer<Graphics2D> paintPanel) {
        Visible view = visible();
        if (view == null || !view.hasData()) {
            layer.draw(g2d, panelBounds, panel, 0, 1, paintPanel);
            return new Dimension();
        }

        long now = nowSeconds();
        Rectangle box = new Rectangle(position.x, position.y, mutableWidth, mutableHeight);
        // read before drawing: a setting changed meanwhile (mouse clicks, on the AWT thread) differs at the next frame
        Shown shown = new Shown(view, timestep, maxTimeRangeSeconds, offerPrice, fitToData, referenceLines, fillDots, panel,
                new Rectangle(box.x - panelBounds.x, box.y - panelBounds.y, box.width, box.height));
        long maxAge = Math.max(1, Math.min(60, maxTimeRangeSeconds / Math.max(1, mutableWidth)));
        long drawnAt = layer.draw(g2d, panelBounds, shown, now, maxAge, g -> {
            paintPanel.accept(g);
            Shape clip = g.getClip();
            g.clip(box);
            setupRenderingHints(g);
            drawPicture(g, view, now);
            g.setClip(clip);
        });

        Shape clip = g2d.getClip();
        g2d.clip(box);
        Object antialiasing = g2d.getRenderingHint(RenderingHints.KEY_ANTIALIASING);
        Object textAntialiasing = g2d.getRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING);
        setupRenderingHints(g2d);
        // the hover line sits on the picture's points, so it uses the picture's time
        drawHover(g2d, view, drawnAt);
        g2d.setClip(clip);
        g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, antialiasing);
        g2d.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, textAntialiasing);

        dimension.setSize(mutableWidth, mutableHeight);
        return dimension;
    }

    /** Everything but the hover lines. */
    private void drawPicture(Graphics2D g2d, Visible view, long now) {
        List<TimeseriesPoint> filteredData = view.points;
        ChartBounds bounds = calculateChartBounds();
        PriceRange priceRange = adjustPriceRange(calculatePriceRange(view));

        drawGrid(g2d, bounds, priceRange);
        if (config.isVolumeBars()) {
            drawVolumeBars(g2d, volumeBounds(), filteredData, now);
        }
        drawDataSeries(g2d, bounds, priceRange, filteredData, now);
        if (config.isMarkNoData()) {
            drawNoData(g2d, bounds, filteredData, now);
        }
        drawFillDots(g2d, bounds, priceRange, now);
        drawOfferLine(g2d, bounds, priceRange);
        drawReferenceLines(g2d, bounds, priceRange);
        drawTimeLabels(g2d, bounds, now);
    }

    private void drawHover(Graphics2D g2d, Visible view, long now) {
        if (hoveredPoint == null && hoveredPriceY == null) {
            return;
        }
        ChartBounds bounds = calculateChartBounds();
        drawHoverLine(g2d, bounds, now);
        drawHorizontalPriceLine(g2d, bounds, adjustPriceRange(calculatePriceRange(view)));
    }

    private void setupRenderingHints(Graphics2D g2d) {
        g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2d.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
    }

    private long nowSeconds() {
        return clock.getAsLong() / 1000;
    }

    public List<TimeseriesPoint> filterAndSortData(List<TimeseriesPoint> dataPoints) {
        List<TimeseriesPoint> sorted = new ArrayList<>();

        // Only include points within the selected date range
        long minTimestamp = earliestVisibleTimestamp();

        for (TimeseriesPoint point : dataPoints) {
            if (point.getTimestamp() >= minTimestamp) {
                sorted.add(point);
            }
        }

        // Insertion sort by timestamp
        for (int i = 1; i < sorted.size(); i++) {
            TimeseriesPoint key = sorted.get(i);
            int j = i - 1;
            while (j >= 0 && sorted.get(j).getTimestamp() > key.getTimestamp()) {
                sorted.set(j + 1, sorted.get(j));
                j--;
            }
            sorted.set(j + 1, key);
        }

        return sorted;
    }

    private PriceRange calculatePriceRange(Visible view) {
        // Every price counts toward both extrema, so one-sided data (only instabuys or only instasells)
        // is fully in view. With no data at all, fall back to the offer price.
        long offerPrice = this.offerPrice;
        boolean fitToData = this.fitToData;
        Long low = view.minPrice();
        Long high = view.maxPrice();
        long minPrice = low == null ? offerPrice : low;
        long maxPrice = high == null ? offerPrice : high;

        // Expand range to include the offer price, unless fitting to the price data only.
        // An offer price of 0 means no price is set yet and must not drag the axis down to 0.
        if (!fitToData && offerPrice > 0) {
            maxPrice = Math.max(maxPrice, offerPrice);
            minPrice = Math.min(minPrice, offerPrice);
        }
        if (!fitToData) {
            for (ReferenceLine line : referenceLines) {
                maxPrice = Math.max(maxPrice, line.getPrice());
                minPrice = Math.min(minPrice, line.getPrice());
            }
        }

        return new PriceRange(minPrice, maxPrice);
    }

    PriceRange adjustPriceRange(PriceRange original) {
        long range = original.getRange();
        long min = original.min;
        long max = original.max;

        // Pad both sides equally so the lines sit centered in the chart. The minimum margin scales with
        // price so a narrow spread (e.g. 96-103) fills the chart instead of being squashed against a 0 axis.
        long margin = Math.max(range / PRICE_RANGE_MARGIN_DIVISOR, Math.max(1, max / MIN_PRICE_MARGIN_DIVISOR));
        // Padding is visual only; keep the viewport within the representable price range.
        max = max > Long.MAX_VALUE - margin ? Long.MAX_VALUE : max + margin;
        min = Math.max(0, min - margin);

        return new PriceRange(min, max);
    }

    /** Whole plot area: price lines plus the volume band when enabled. */
    private ChartBounds calculatePlotBounds() {
        int x = position.x + DEFAULT_LEFT_PADDING;
        int y = position.y + config.getTopPadding();
        int width = mutableWidth - DEFAULT_LEFT_PADDING - config.getRightPadding();
        int height = mutableHeight - config.getTopPadding() - config.getBottomPadding();

        return new ChartBounds(x, y, width, height);
    }

    /** Area of the price lines (the plot minus the volume band). */
    private ChartBounds calculateChartBounds() {
        ChartBounds plot = calculatePlotBounds();
        if (!config.isVolumeBars()) {
            return plot;
        }
        int band = volumeBandHeight(plot);
        return new ChartBounds(plot.x, plot.y, plot.width, plot.height - band - VOLUME_BAND_GAP);
    }

    private ChartBounds volumeBounds() {
        ChartBounds plot = calculatePlotBounds();
        int band = volumeBandHeight(plot);
        return new ChartBounds(plot.x, plot.getBottomEdge() - band, plot.width, band);
    }

    private int volumeBandHeight(ChartBounds plot) {
        return Math.max(12, (int) Math.round(plot.height * config.getVolumeBandRatio()));
    }

    /**
     * Volume bars: points are summed into buckets of about volumeBarPitch px so 288 five-minute
     * points stay readable in a ~175 px wide sidebar plot. Each bar stacks insta-sell volume
     * (bottom) and insta-buy volume (top), scaled linearly to the busiest bucket, whose value is
     * the band's only axis label.
     */
    private void drawVolumeBars(Graphics2D g2d, ChartBounds band, List<TimeseriesPoint> data, long now) {
        if (data.isEmpty() || band.width <= 0) {
            return;
        }
        TimeRange timeRange = calculateTimeRange(now);
        int buckets = Math.max(1, band.width / Math.max(1, config.getVolumeBarPitch()));
        long[] buy = new long[buckets];
        long[] sell = new long[buckets];
        for (TimeseriesPoint point : data) {
            long offset = point.getTimestamp() - timeRange.start;
            if (offset < 0 || timeRange.range <= 0) {
                continue;
            }
            int i = (int) Math.min(buckets - 1, offset * buckets / timeRange.range);
            buy[i] += point.getHighPriceVolume() == null ? 0 : point.getHighPriceVolume();
            sell[i] += point.getLowPriceVolume() == null ? 0 : point.getLowPriceVolume();
        }
        long max = 0;
        for (int i = 0; i < buckets; i++) {
            max = Math.max(max, buy[i] + sell[i]);
        }
        g2d.setStroke(gridSolidStroke);
        g2d.setColor(config.getGridColor());
        g2d.drawLine(band.x, band.y, band.getRightEdge(), band.y);
        if (max == 0) {
            return;
        }
        int bottom = band.getBottomEdge();
        for (int i = 0; i < buckets; i++) {
            long total = buy[i] + sell[i];
            if (total == 0) {
                continue;
            }
            int x = band.x + i * band.width / buckets;
            int next = band.x + (i + 1) * band.width / buckets;
            int w = Math.max(1, next - x - 1);
            int h = Math.max(1, (int) Math.round((double) total * (band.height - 1) / max));
            int hSell = (int) Math.round((double) h * sell[i] / total);
            g2d.setColor(config.getVolumeSellColor());
            g2d.fillRect(x, bottom - hSell, w, hSell);
            g2d.setColor(config.getVolumeBuyColor());
            g2d.fillRect(x, bottom - h, w, h - hSell);
        }
        g2d.setFont(config.getLabelFont());
        FontMetrics fm = g2d.getFontMetrics();
        // The band has its own unit, so it never shares the price axis: "vol" in the axis column, and the busiest
        // bar's trades per bar time ("max 145 / 25m") inside the band, on a dark plate.
        g2d.setColor(config.getLabelColor());
        g2d.drawString("vol", band.x - fm.stringWidth("vol") - LABEL_PADDING, Letters.centred(fm.getFont(), band.y, band.height));
        String label = "max " + UIUtilities.quantityToRSDecimalStack(max, false) + " / " + duration(timeRange.range / buckets);
        int lw = fm.stringWidth(label);
        int plate = Letters.height(fm.getFont()) + 4;
        g2d.setColor(VOLUME_LABEL_PLATE);
        g2d.fillRect(band.x + 1, band.y + 1, lw + 4, plate);
        g2d.setColor(config.getLabelColor());
        g2d.drawString(label, band.x + 3, Letters.centred(fm.getFont(), band.y + 1, plate));
    }

    /** "25m", "2h", "1d": the time one volume bar covers, rounded. */
    static String duration(long seconds) {
        if (seconds < 3600) {
            return Math.max(1, Math.round(seconds / 60.0)) + "m";
        }
        if (seconds < 86400) {
            return Math.round(seconds / 3600.0) + "h";
        }
        return Math.round(seconds / 86400.0) + "d";
    }

    /**
     * Hatches the parts of the time axis that have no price data (the series starts late or stops early) and says
     * so, instead of leaving them blank as if prices were flat or missing by accident.
     */
    private void drawNoData(Graphics2D g2d, ChartBounds bounds, List<TimeseriesPoint> data, long now) {
        if (data.isEmpty() || timestep == null) {
            return;
        }
        TimeRange timeRange = calculateTimeRange(now);
        if (timeRange.range <= 0) {
            return;
        }
        long step = Math.max(1, timestep.getIntervalSeconds());
        long first = Long.MAX_VALUE;
        long last = Long.MIN_VALUE;
        for (TimeseriesPoint p : data) {
            if (p.getAvgHighPrice() != null || p.getAvgLowPrice() != null) {
                first = Math.min(first, p.getTimestamp());
                last = Math.max(last, p.getTimestamp());
            }
        }
        if (first == Long.MAX_VALUE) {
            return;
        }
        ChartBounds plot = calculatePlotBounds();
        long gapMin = Math.max(3 * step, timeRange.range / 25);
        long end = timeRange.start + timeRange.range;
        if (end - last > gapMin) {
            int x0 = bounds.x + (int) ((double) (last - timeRange.start) / timeRange.range * bounds.width) + 2;
            hatch(g2d, x0, plot.y, bounds.getRightEdge() - x0, plot.height);
        }
        if (first - timeRange.start > gapMin) {
            int x1 = bounds.x + (int) ((double) (first - timeRange.start) / timeRange.range * bounds.width) - 2;
            hatch(g2d, bounds.x, plot.y, x1 - bounds.x, plot.height);
        }
    }

    private void hatch(Graphics2D g2d, int x, int y, int w, int h) {
        if (w < 6 || h <= 0) {
            return;
        }
        java.awt.Shape clip = g2d.getClip();
        g2d.clipRect(x, y, w, h);
        g2d.setColor(NO_DATA_SHADE);
        g2d.fillRect(x, y, w, h);
        g2d.setColor(NO_DATA_HATCH);
        g2d.setStroke(ONE_PX);
        for (int d = -h; d < w; d += 6) {
            g2d.drawLine(x + d, y + h, x + d + h, y);
        }
        g2d.setClip(clip);
        g2d.setFont(config.getLabelFont());
        FontMetrics fm = g2d.getFontMetrics();
        String text = "no data";
        if (fm.stringWidth(text) + 6 <= w) {
            int tx = x + (w - fm.stringWidth(text)) / 2;
            int ty = y + 4; // top of the band: reference-line labels sit lower
            int plate = Letters.height(fm.getFont()) + 4;
            g2d.setColor(NO_DATA_LABEL_PLATE);
            g2d.fillRect(tx - 2, ty, fm.stringWidth(text) + 4, plate);
            g2d.setColor(config.getLabelColor());
            g2d.drawString(text, tx, Letters.centred(fm.getFont(), ty, plate));
        }
    }

    private TimeRange calculateTimeRange(long currentTime) {
        // Always use the full range anchored to current time
        // This ensures the x-axis spans the selected duration (e.g., 24h for 1d)
        // and data points are positioned correctly within that range
        long start = currentTime - maxTimeRangeSeconds;
        long range = maxTimeRangeSeconds;

        return new TimeRange(start, range);
    }

    private void drawGrid(Graphics2D g2d, ChartBounds bounds, PriceRange priceRange) {
        g2d.setColor(config.getGridColor());
        g2d.setStroke(gridStroke);

        g2d.setFont(config.getLabelFont());
        FontMetrics fm = g2d.getFontMetrics();

        drawHorizontalGridLines(g2d, bounds, priceRange, fm);
        drawVerticalGridLines(g2d, bounds);
    }

    private void drawHorizontalGridLines(Graphics2D g2d, ChartBounds bounds,
            PriceRange priceRange, FontMetrics fm) {
        long tickInterval = tickCalculator.calculate(priceRange.getRange());
        // Fewer decimals fit when the first step is too fine for the room at the axis; where nothing fits, it stays as it was.
        for (long step = tickInterval, tries = 0; tries < 3 && step <= priceRange.getRange() / 2; step *= 2, tries++) {
            if (fm.stringWidth(axisLabel(priceRange.max / step * step, step)) <= DEFAULT_LEFT_PADDING - LABEL_PADDING) {
                tickInterval = step;
                break;
            }
        }
        long startPrice = (priceRange.min / tickInterval) * tickInterval;
        int rightEdge = bounds.getRightEdge();
        String previousText = null;

        for (long price = startPrice; price <= priceRange.max;) {
            if (price >= priceRange.min) {
                int lineY = calculateYPosition(price, bounds, priceRange);
                g2d.setColor(config.getGridColor());
                g2d.drawLine(bounds.x, lineY, rightEdge, lineY);

                String priceText = axisLabel(price, tickInterval);
                // Narrow ranges on big prices round to the same label ("200K" x10): draw it once.
                if (priceText.equals(previousText)) {
                    if (priceRange.max - price < tickInterval) {
                        break;
                    }
                    price += tickInterval;
                    continue;
                }
                previousText = priceText;
                g2d.setColor(config.getLabelColor());
                int textWidth = fm.stringWidth(priceText);
                g2d.drawString(priceText, bounds.x - textWidth - LABEL_PADDING,
                        Letters.centred(fm.getFont(), lineY, 1));
            }
            if (priceRange.max - price < tickInterval) {
                break;
            }
            price += tickInterval;
        }
    }

    /** A price of the axis with the decimals its steps need: "1.75M" between "1.70M" and "1.80M", not "1.8M" twice. */
    static String axisLabel(long price, long step) {
        long unit = price >= 1_000_000_000L ? 1_000_000_000L : price >= 1_000_000 ? 1_000_000 : price >= 10_000 ? 1_000 : 1;
        int decimals = 0;
        for (long left = step % unit; left != 0 && decimals < 3; left = left * 10 % unit) {
            decimals++;
        }
        String suffix = unit == 1 ? "" : unit == 1_000 ? "K" : unit == 1_000_000 ? "M" : "B";
        return String.format(java.util.Locale.ENGLISH, unit == 1 ? "%,.0f" : "%." + decimals + "f", (double) price / unit) + suffix;
    }

    private void drawVerticalGridLines(Graphics2D g2d, ChartBounds bounds) {
        int bottomEdge = calculatePlotBounds().getBottomEdge();
        int divisions = timestep.getLabelCount() - 1;

        for (int i = 0; i <= divisions; i++) {
            int lineX = bounds.x + (i * bounds.width / divisions);
            g2d.setColor(config.getGridColor());
            g2d.drawLine(lineX, bounds.y, lineX, bottomEdge);
        }
    }

    private int calculateYPosition(long price, ChartBounds bounds, PriceRange priceRange) {
        int bottomEdge = bounds.getBottomEdge();
        long range = priceRange.getRange();
        // Scale to pixel coordinates without overflowing a long monetary range.
        return bottomEdge - (int) ((double) (price - priceRange.min) * bounds.height / range);
    }

    private void drawDataSeries(Graphics2D g2d, ChartBounds bounds,
            PriceRange priceRange, List<TimeseriesPoint> filteredData, long now) {
        if (filteredData.isEmpty()) {
            return;
        }

        TimeRange timeRange = calculateTimeRange(now);

        int dataSize = filteredData.size();
        int[] highX = new int[dataSize];
        int[] highY = new int[dataSize];
        int[] lowX = new int[dataSize];
        int[] lowY = new int[dataSize];
        int highCount = 0;
        int lowCount = 0;

        for (TimeseriesPoint point : filteredData) {
            long timeOffset = point.getTimestamp() - timeRange.start;
            float timePercent = timeRange.range > 0 ? (float) timeOffset / timeRange.range : 0.5f;
            int xPos = bounds.x + (int) (timePercent * bounds.width);

            if (point.getAvgHighPrice() != null) {
                long highPrice = point.getAvgHighPrice();
                highX[highCount] = xPos;
                highY[highCount] = calculateYPosition(highPrice, bounds, priceRange);
                highCount++;
            }

            if (point.getAvgLowPrice() != null) {
                long lowPrice = point.getAvgLowPrice();
                lowX[lowCount] = xPos;
                lowY[lowCount] = calculateYPosition(lowPrice, bounds, priceRange);
                lowCount++;
            }
        }

        drawFillBetweenLines(g2d, highX, highY, highCount, lowX, lowY, lowCount);

        g2d.setStroke(lineStroke);
        drawLine(g2d, highX, highY, highCount, config.getHighLineColor());
        if (config.getLowLineDash() != null && lowCount > 1) {
            // one polyline, so the dashes run along the line instead of restarting at every point
            g2d.setStroke(new BasicStroke(config.getLineStroke(), BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND,
                    STROKE_ROUND_MITER, config.getLowLineDash(), 0.0f));
            g2d.setColor(config.getLowLineColor());
            g2d.drawPolyline(lowX, lowY, lowCount);
        } else {
            drawLine(g2d, lowX, lowY, lowCount, config.getLowLineColor());
        }
    }

    private void drawFillBetweenLines(Graphics2D g2d, int[] highX, int[] highY, int highCount,
            int[] lowX, int[] lowY, int lowCount) {
        if (highCount <= 1 || lowCount <= 1) {
            return;
        }

        int totalPoints = highCount + lowCount;
        int[] fillX = new int[totalPoints];
        int[] fillY = new int[totalPoints];

        System.arraycopy(highX, 0, fillX, 0, highCount);
        System.arraycopy(highY, 0, fillY, 0, highCount);

        for (int i = 0; i < lowCount; i++) {
            int idx = highCount + i;
            fillX[idx] = lowX[lowCount - 1 - i];
            fillY[idx] = lowY[lowCount - 1 - i];
        }

        g2d.setColor(config.getFillColor());
        g2d.fillPolygon(fillX, fillY, totalPoints);
    }

    private void drawLine(Graphics2D g2d, int[] xPoints, int[] yPoints, int count, java.awt.Color color) {
        if (count <= 1) {
            return;
        }

        g2d.setColor(color);
        for (int i = 0; i < count - 1; i++) {
            g2d.drawLine(xPoints[i], yPoints[i], xPoints[i + 1], yPoints[i + 1]);
        }
    }

    private void drawOfferLine(Graphics2D g2d, ChartBounds bounds, PriceRange priceRange) {
        if (offerPrice <= 0) {
            return;
        }

        g2d.setFont(config.getLabelFont());
        g2d.setColor(config.getReferenceLineColor());

        if (offerPrice > priceRange.max || offerPrice < priceRange.min) {
            drawOffscreenOfferMarker(g2d, bounds, offerPrice > priceRange.max);
            return;
        }

        int offerY = calculateYPosition(offerPrice, bounds, priceRange);

        g2d.setStroke(offerStroke);

        int rightEdge = bounds.getRightEdge();
        g2d.drawLine(bounds.x, offerY, rightEdge, offerY);

        g2d.drawString(OFFER_LABEL_TEXT, bounds.x + LABEL_PADDING,
                offerY - OFFER_LABEL_OFFSET);
    }

    /**
     * Draws an arrow and label at the top or bottom edge when the offer price is outside the visible range.
     */
    private void drawOffscreenOfferMarker(Graphics2D g2d, ChartBounds bounds, boolean above) {
        FontMetrics fm = g2d.getFontMetrics();
        int arrowX = bounds.x + LABEL_PADDING + OFFER_ARROW_SIZE;
        int textX = arrowX + OFFER_ARROW_SIZE + LABEL_PADDING;
        String text = OFFER_LABEL_TEXT + ": " + UIUtilities.quantityToRSDecimalStack(offerPrice, false);

        if (above) {
            int tipY = bounds.y + 1;
            g2d.fillPolygon(new int[] { arrowX - OFFER_ARROW_SIZE, arrowX, arrowX + OFFER_ARROW_SIZE },
                    new int[] { tipY + OFFER_ARROW_SIZE, tipY, tipY + OFFER_ARROW_SIZE }, 3);
            g2d.drawString(text, textX, tipY + fm.getAscent());
        } else {
            int tipY = bounds.getBottomEdge() - 1;
            g2d.fillPolygon(new int[] { arrowX - OFFER_ARROW_SIZE, arrowX, arrowX + OFFER_ARROW_SIZE },
                    new int[] { tipY - OFFER_ARROW_SIZE, tipY, tipY - OFFER_ARROW_SIZE }, 3);
            g2d.drawString(text, textX, tipY - OFFER_LABEL_OFFSET);
        }
    }

    /**
     * Draws a vertical line at the hovered data point position.
     */
    private void drawHoverLine(Graphics2D g2d, ChartBounds bounds, long now) {
        if (hoveredPoint == null) {
            return;
        }

        TimeRange timeRange = calculateTimeRange(now);
        long timeOffset = hoveredPoint.getTimestamp() - timeRange.start;
        float timePercent = timeRange.range > 0 ? (float) timeOffset / timeRange.range : 0.5f;
        int lineX = bounds.x + (int) (timePercent * bounds.width);

        lineX = Math.max(bounds.x, Math.min(lineX, bounds.x + bounds.width));

        int bottomEdge = calculatePlotBounds().getBottomEdge();

        g2d.setStroke(HOVER_STROKE);
        g2d.setColor(CustomColors.CHART_ACCENT);
        g2d.drawLine(lineX, bounds.y, lineX, bottomEdge);
    }

    /**
     * Sets the currently hovered data point for the vertical line indicator.
     */
    public void setHoveredPoint(TimeseriesPoint point) {
        this.hoveredPoint = point;
    }

    private void drawTimeLabels(Graphics2D g2d, ChartBounds bounds, long currentTimeSeconds) {
        g2d.setColor(config.getLabelColor());
        g2d.setFont(config.getLabelFont());
        FontMetrics fm = g2d.getFontMetrics();

        int bottomY = position.y + mutableHeight - LABEL_PADDING;
        if (timestep == Timestep.FIVE_MINUTES) {
            drawRoundHourLabels(g2d, bounds, fm, bottomY, currentTimeSeconds);
            return;
        }
        String[] timeLabels = TimeLabelGenerator.generate(timestep, currentTimeSeconds);
        int divisions = timestep.getLabelCount() - 1;
        // In the 225 px sidebar 8 labels overlap: keep every n-th so labels never touch.
        int widest = 0;
        for (String label : timeLabels) {
            widest = Math.max(widest, fm.stringWidth(label));
        }
        int slot = Math.max(1, bounds.width / Math.max(1, divisions));
        int every = Math.max(1, (int) Math.ceil((widest + 6) / (double) slot));

        // the last label is pulled inside the component instead of being cut at its edge ("Dec 1" for "Dec 19"); a
        // label that would then touch the one before it is dropped
        int rightLimit = bounds.getRightEdge() + config.getRightPadding() - 1;
        int lastRight = Integer.MIN_VALUE;
        for (int i = 0; i < timeLabels.length; i++) {
            if (i % every != 0) {
                continue;
            }
            int labelX = bounds.x + (i * bounds.width / divisions);
            String label = timeLabels[i];
            int labelWidth = fm.stringWidth(label);
            int left = Math.max(position.x, Math.min(labelX - labelWidth / 2, rightLimit - labelWidth));
            if (left < lastRight + 4) {
                continue;
            }
            g2d.drawString(label, left, bottomY);
            lastRight = left + labelWidth;
        }
    }

    /**
     * Hour labels on round hours (00:00, 04:00, 08:00...) rather than at even fractions of the range (03:24, 06:49),
     * placed where that time falls; the step is the smallest of 1/2/3/4/6/12 h whose labels don't touch.
     */
    private void drawRoundHourLabels(Graphics2D g2d, ChartBounds bounds, FontMetrics fm, int bottomY, long now) {
        long range = maxTimeRangeSeconds > 0 ? maxTimeRangeSeconds : timestep.getMaxTimeRangeSeconds();
        long start = now - range;
        java.time.ZoneId zone = java.time.ZoneId.systemDefault();
        int labelW = fm.stringWidth(ClockTime.onAxis(java.time.LocalTime.of(22, 0))) + 8;
        long step = 3600;
        for (long h : new long[]{1, 2, 3, 4, 6, 12}) {
            step = h * 3600;
            if (bounds.width * (double) step / range >= labelW) {
                break;
            }
        }
        java.time.ZonedDateTime t = java.time.Instant.ofEpochSecond(start).atZone(zone).truncatedTo(java.time.temporal.ChronoUnit.HOURS);
        int stepHours = (int) (step / 3600);
        while (t.toEpochSecond() <= now) {
            long ts = t.toEpochSecond();
            if (ts >= start && t.getHour() % stepHours == 0) {
                int x = bounds.x + (int) Math.round(bounds.width * (ts - start) / (double) range);
                String label = ClockTime.onAxis(t.toLocalTime());
                int w = fm.stringWidth(label);
                if (x - w / 2 >= bounds.x - 2 && x + w / 2 <= bounds.x + bounds.width + 2) {
                    g2d.drawString(label, x - w / 2, bottomY);
                }
            }
            t = t.plusHours(1);
        }
    }

    public void setDataSeries(TimeseriesResponse timeseries, Timestep timestep, long offerPrice,
            long maxTimeRangeSeconds) {
        this.timeseries = timeseries;
        this.timestep = timestep;
        this.offerPrice = offerPrice;
        this.maxTimeRangeSeconds = maxTimeRangeSeconds;
    }

    public void setDataSeries(TimeseriesResponse timeseries, Timestep timestep, long offerPrice) {
        setDataSeries(timeseries, timestep, offerPrice, timestep.getMaxTimeRangeSeconds());
    }

    public boolean hasData() {
        Visible view = visible();
        return view != null && view.hasData();
    }

    private long earliestVisibleTimestamp() {
        return nowSeconds() - maxTimeRangeSeconds;
    }

    @Override
    public void setPreferredLocation(Point position) {
        this.position.setLocation(position);
    }

    @Override
    public void setPreferredSize(Dimension dimension) {
        if (dimension != null) {
            this.mutableWidth = dimension.width;
            this.mutableHeight = dimension.height;
            this.dimension.setSize(dimension);
        }
    }

    public Rectangle getBounds() {
        return new Rectangle(position, dimension);
    }

    /**
     * Gets the data point closest to the given mouse position.
     * 
     * @return The closest data point, or null if mouse is outside the chart area
     */
    public TimeseriesPoint getHoveredDataPoint(int mouseX, int mouseY) {
        Visible view = visible();
        if (view == null || !view.hasData()) {
            return null;
        }

        List<TimeseriesPoint> dataPoints = view.points;

        // Check if mouse is within chart area (use full dimension)
        if (mouseX < position.x || mouseX > position.x + dimension.width ||
                mouseY < position.y || mouseY > position.y + dimension.height) {
            return null;
        }

        ChartBounds bounds = calculateChartBounds();
        TimeRange timeRange = calculateTimeRange(nowSeconds());

        // Find closest data point to mouse X position
        TimeseriesPoint closest = null;
        long minTimeDiff = Long.MAX_VALUE;

        // Convert mouse X to timestamp (relative to plot area)
        float timePercent = (float) (mouseX - bounds.x) / bounds.width;
        // Clamp to valid range
        timePercent = Math.max(0, Math.min(1, timePercent));
        long mouseTimestamp = timeRange.start + (long) (timePercent * timeRange.range);

        for (TimeseriesPoint point : dataPoints) {
            long timeDiff = Math.abs(point.getTimestamp() - mouseTimestamp);
            if (timeDiff < minTimeDiff) {
                minTimeDiff = timeDiff;
                closest = point;
            }
        }

        return closest;
    }

    public TimeseriesResponse getTimeseries() {
        return timeseries;
    }

    public Timestep getTimestep() {
        return timestep;
    }

    public void setFitToData(boolean fitToData) {
        this.fitToData = fitToData;
    }

    public boolean isFitToData() {
        return fitToData;
    }

    public void setOfferPrice(long offerPrice) {
        this.offerPrice = offerPrice;
    }

    public TimeseriesPoint getLatestInstabuyDataPoint() {
        Visible view = visible();
        return view == null || !view.hasData() ? null : view.latestHigh();
    }

    public TimeseriesPoint getLatestInstasellDataPoint() {
        Visible view = visible();
        return view == null || !view.hasData() ? null : view.latestLow();
    }

    /**
     * Calculates the price value from a Y position on the chart.
     * This is the inverse of calculateYPosition.
     */
    public long calculatePriceFromY(int mouseY, ChartBounds bounds, PriceRange priceRange) {
        int bottomEdge = bounds.getBottomEdge();
        if (mouseY <= bounds.y) {
            return priceRange.max;
        }
        if (mouseY >= bottomEdge) {
            return priceRange.min;
        }
        long range = priceRange.getRange();
        // Inverse of: y = bottomEdge - (price - min) * height / range
        // price = min + (bottomEdge - y) * range / height
        // Pixel positions are approximate; retain the interpolated monetary value as a long.
        long price = priceRange.min + (long) ((double) (bottomEdge - mouseY) * range / bounds.height);
        return Math.max(0, price);
    }

    /**
     * Calculates the price value from a Y position on the chart using the current
     * chart bounds.
     * Convenience overload for click handling.
     */
    public long calculatePriceFromY(int mouseY, Rectangle chartBounds) {
        Visible view = visible();
        if (view == null || !view.hasData()) {
            return 0;
        }

        ChartBounds bounds = calculateChartBounds();
        PriceRange priceRange = adjustPriceRange(calculatePriceRange(view));

        return calculatePriceFromY(mouseY, bounds, priceRange);
    }

    /**
     * Sets the Y position for the horizontal price hover line.
     * 
     * @param mouseY The Y coordinate of the mouse, or null to hide the line
     */
    public void setHoveredPriceY(Integer mouseY) {
        this.hoveredPriceY = mouseY;
    }

    /**
     * Gets the current hovered price Y position.
     */
    public Integer getHoveredPriceY() {
        return hoveredPriceY;
    }

    /**
     * Draws a horizontal line at the hovered price position.
     */
    private void drawHorizontalPriceLine(Graphics2D g2d, ChartBounds bounds, PriceRange priceRange) {
        if (hoveredPriceY == null) {
            return;
        }

        // Clamp Y to chart bounds
        int lineY = Math.max(bounds.y, Math.min(hoveredPriceY, bounds.getBottomEdge()));

        // Draw horizontal dashed line
        g2d.setStroke(HOVER_STROKE);
        g2d.setColor(CustomColors.CHART_ACCENT);
        g2d.drawLine(bounds.x, lineY, bounds.getRightEdge(), lineY);

        // Calculate and display the price at this Y position
        long price = calculatePriceFromY(lineY, bounds, priceRange);
        String priceText = UIUtilities.quantityToRSDecimalStack(price, false);

        g2d.setFont(config.getLabelFont());
        FontMetrics fm = g2d.getFontMetrics();
        int textWidth = fm.stringWidth(priceText);

        // Draw price label at right edge of chart
        g2d.setColor(CustomColors.CHART_ACCENT);
        g2d.drawString(priceText, bounds.getRightEdge() - textWidth - LABEL_PADDING, lineY - 2);
    }

    /** 2.0: average cost / break-even lines (drawn like the offer line, in their own colour, label on the right). */
    public void setReferenceLines(List<ReferenceLine> lines) {
        this.referenceLines = lines == null ? java.util.Collections.emptyList() : lines;
    }

    /** 2.0: your fills of this item, drawn as dots (green buys, orange sells). */
    public void setFillDots(List<FillDot> dots) {
        this.fillDots = dots == null ? java.util.Collections.emptyList() : dots;
    }

    private void drawReferenceLines(Graphics2D g2d, ChartBounds bounds, PriceRange priceRange) {
        if (referenceLines.isEmpty()) {
            return;
        }
        g2d.setFont(config.getLabelFont());
        FontMetrics fm = g2d.getFontMetrics();
        for (ReferenceLine line : referenceLines) {
            if (line.getPrice() > priceRange.max || line.getPrice() < priceRange.min) {
                continue;
            }
            int y = calculateYPosition(line.getPrice(), bounds, priceRange);
            g2d.setColor(line.getColor());
            g2d.setStroke(referenceStroke);
            g2d.drawLine(bounds.x, y, bounds.getRightEdge(), y);
            if (line.getLabel().isEmpty()) {
                continue;
            }
            String label = line.getLabel() + " " + UIUtilities.quantityToRSDecimalStack(line.getPrice(), false);
            g2d.drawString(label, bounds.getRightEdge() - fm.stringWidth(label) - LABEL_PADDING, y - OFFER_LABEL_OFFSET);
        }
    }

    private void drawFillDots(Graphics2D g2d, ChartBounds bounds, PriceRange priceRange, long now) {
        if (fillDots.isEmpty()) {
            return;
        }
        TimeRange timeRange = calculateTimeRange(now);
        for (FillDot dot : fillDots) {
            long offset = dot.getTimeSeconds() - timeRange.start;
            if (offset < 0 || offset > timeRange.range || dot.getPrice() > priceRange.max || dot.getPrice() < priceRange.min) {
                continue;
            }
            int x = bounds.x + (int) ((double) offset / timeRange.range * bounds.width);
            int y = calculateYPosition(dot.getPrice(), bounds, priceRange);
            // inset by the marker radius + 2 px so a dot at the plot's edge (your offer, just now) stays whole
            x = Math.max(bounds.x + 6, Math.min(x, bounds.x + bounds.width - 6));
            y = Math.max(bounds.y + 6, Math.min(y, bounds.y + bounds.height - 6));
            // a triangle, up for a buy and down for a sale, in one neutral colour with a dark outline: the shape says
            // the side, so it never borrows the gain/loss green and red or the selection orange
            java.awt.Polygon tri = fillTriangle(x, y, dot.isBuy());
            g2d.setColor(com.flippingutilities.ui.uiutilities.CustomColors.CHART_FILL_MARK);
            g2d.fillPolygon(tri);
            g2d.setColor(java.awt.Color.BLACK);
            g2d.setStroke(ONE_PX);
            g2d.drawPolygon(tri);
        }
    }

    /** A 9 x 8 px fill marker centred on (x, y): pointing up for a buy, down for a sale. */
    public static java.awt.Polygon fillTriangle(int x, int y, boolean up) {
        return up
            ? new java.awt.Polygon(new int[]{x - 4, x + 4, x}, new int[]{y + 3, y + 3, y - 4}, 3)
            : new java.awt.Polygon(new int[]{x - 4, x + 4, x}, new int[]{y - 3, y - 3, y + 4}, 3);
    }

    /**
     * The exact price of the line (your offer or a reference line) within {@code tolerancePx} of a click, so clicking
     * a line uses its price instead of the pixel's approximate one; null when no line is that close.
     */
    public Long snapToLine(int mouseY, Rectangle chartBounds, int tolerancePx) {
        Visible view = visible();
        if (view == null || !view.hasData()) {
            return null;
        }
        ChartBounds bounds = calculateChartBounds();
        PriceRange priceRange = adjustPriceRange(calculatePriceRange(view));
        Long best = null;
        int bestDistance = tolerancePx + 1;
        List<Long> prices = new java.util.ArrayList<>();
        if (offerPrice > 0) {
            prices.add(offerPrice);
        }
        referenceLines.forEach(l -> prices.add(l.getPrice()));
        for (long price : prices) {
            if (price > priceRange.max || price < priceRange.min) {
                continue;
            }
            int d = Math.abs(calculateYPosition(price, bounds, priceRange) - mouseY);
            if (d < bestDistance) {
                bestDistance = d;
                best = price;
            }
        }
        return best;
    }
}
