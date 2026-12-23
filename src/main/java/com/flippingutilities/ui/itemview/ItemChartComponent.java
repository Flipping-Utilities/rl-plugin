package com.flippingutilities.ui.itemview;

import com.flippingutilities.utilities.ClockTime;
import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.uiutilities.CustomColors;
import com.flippingutilities.ui.uiutilities.GraphLoadState;
import com.flippingutilities.ui.uiutilities.GraphStatusRenderer;
import com.flippingutilities.ui.widgets.ChartConfig;
import com.flippingutilities.ui.widgets.TimeSeriesChart;
import net.runelite.client.ui.FontManager;

import javax.swing.JComponent;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Swing host for the overlay's TimeSeriesChart (a LayoutableRenderableEntity, so it renders to
 * any Graphics2D), with volume bars and an in-chart hover tooltip. Load states are static
 * (shared GraphStatusRenderer): nothing repaints while a request is pending.
 */
public final class ItemChartComponent extends JComponent {
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM", java.util.Locale.ENGLISH);
    private static final Color TOOLTIP_BG = new Color(20, 20, 20, 230);

    private final TimeSeriesChart chart;
    private final GraphStatusRenderer status = new GraphStatusRenderer();
    private GraphLoadState state = GraphLoadState.LOADING;
    private Timestep timestep = Timestep.FIVE_MINUTES;
    private TimeseriesPoint hovered;
    private int hoverX;
    private Runnable onRetry = () -> { };
    public static final Color BREAK_EVEN = CustomColors.CHART_BREAK_EVEN;
    /**
     * The buy price (low) line is dashed, the sell price (high) line solid: the shape tells them apart, not only
     * green vs red. Longer dashes than the break-even line's dots. The legend draws the same pattern.
     */
    public static final float[] BUY_LINE_DASH = {4f, 2f};
    /** Your fills, as TimeSeriesChart draws them (the legend repeats these): one neutral colour, the shape tells the side. */
    public static final Color BUY_DOT = CustomColors.CHART_FILL_MARK;
    public static final Color SELL_DOT = CustomColors.CHART_FILL_MARK;
    private long breakEven;
    private java.util.List<TimeSeriesChart.FillDot> fills = java.util.Collections.emptyList();

    public ItemChartComponent(int height) {
        chart = new TimeSeriesChart(ChartConfig.builder()
            .labelFont(FontManager.getRunescapeSmallFont())
            .rightPadding(6)
            .topPadding(8)
            .bottomPadding(18)
            .volumeBars(true)
            .markNoData(true)
            .lowLineDash(BUY_LINE_DASH)
            .build());
        setPreferredSize(new Dimension(0, height));
        setMinimumSize(new Dimension(0, height));
        MouseAdapter mouse = new MouseAdapter() {
            @Override
            public void mouseMoved(MouseEvent e) {
                if (state != GraphLoadState.READY) {
                    setCursor(Cursor.getPredefinedCursor(retryHit(e.getPoint())
                        ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
                    return;
                }
                hover(e.getX(), e.getY());
            }

            @Override
            public void mouseExited(MouseEvent e) {
                hovered = null;
                chart.setHoveredPoint(null);
                repaint();
            }

            @Override
            public void mouseClicked(MouseEvent e) {
                if (retryHit(e.getPoint())) {
                    onRetry.run();
                }
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);
    }

    /** Hover at component coordinates (also the render harness's hook). */
    public void hover(int x, int y) {
        hovered = chart.getHoveredDataPoint(x, y);
        hoverX = x;
        chart.setHoveredPoint(hovered);
        repaint();
    }

    private boolean retryHit(Point p) {
        return state == GraphLoadState.FAILED
            && GraphStatusRenderer.retryBounds(new Rectangle(0, 0, getWidth(), getHeight())).contains(p);
    }

    public void setOnRetry(Runnable onRetry) {
        this.onRetry = onRetry;
    }

    public void showLoading() {
        state = GraphLoadState.LOADING;
        hovered = null;
        chart.setHoveredPoint(null);
        repaint();
    }

    public void showError() {
        state = GraphLoadState.FAILED;
        hovered = null;
        repaint();
    }

    public void showData(TimeseriesResponse response, Timestep timestep) {
        this.timestep = timestep;
        chart.setDataSeries(response, timestep, 0);
        hovered = null;
        chart.setHoveredPoint(null);
        state = chart.hasData() ? GraphLoadState.READY : GraphLoadState.EMPTY;
        repaint();
    }

    /**
     * A dashed line at your break-even price (null or 0 = none), named by the legend. Applies to the current data right away.
     */
    public void setBreakEven(Long price) {
        long p = price == null ? 0 : price;
        if (p != breakEven) {
            breakEven = p;
            chart.setReferenceLines(p <= 0 ? java.util.Collections.emptyList()
                : java.util.Collections.singletonList(new TimeSeriesChart.ReferenceLine(p, "", BREAK_EVEN)));
            repaint();
        }
    }

    /** Your fills as dots: each entry is {epochMs, unitPrice, buy ? 1 : 0}. */
    public void setFills(java.util.List<long[]> fills) {
        java.util.List<TimeSeriesChart.FillDot> dots = new java.util.ArrayList<>();
        if (fills != null) {
            for (long[] f : fills) {
                dots.add(new TimeSeriesChart.FillDot(f[0] / 1000, f[1], f[2] == 1));
            }
        }
        chart.setFillDots(dots);
        this.fills = dots;
        repaint();
    }

    public GraphLoadState getState() {
        return state;
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        try {
            g2.setColor(CustomColors.CHART_PANEL_BG);
            g2.fillRect(0, 0, getWidth(), getHeight());
            Rectangle bounds = new Rectangle(0, 0, getWidth(), getHeight());
            if (state == GraphLoadState.READY) {
                chart.setPreferredLocation(new Point(0, 0));
                chart.setPreferredSize(new Dimension(getWidth(), getHeight()));
                chart.render(g2);
                if (hovered != null) {
                    paintTooltip(g2, hovered);
                }
            } else {
                status.render(g2, bounds, state, true);
            }
        } finally {
            g2.dispose();
        }
    }

    /** Time, buy, sell and volume of the hovered point, on the side away from the cursor. */
    private void paintTooltip(Graphics2D g, TimeseriesPoint p) {
        ZonedDateTime at = Instant.ofEpochSecond(p.getTimestamp()).atZone(ZoneId.systemDefault());
        long buyVol = p.getHighPriceVolume() == null ? 0 : p.getHighPriceVolume();
        long sellVol = p.getLowPriceVolume() == null ? 0 : p.getLowPriceVolume();
        // Same words as the Market grid: the high price is what you sell at, the low one what you buy at.
        String[] lines = {
            (timestep == Timestep.FIVE_MINUTES ? "" : DAY.format(at) + " ") + ClockTime.of(at),
            "Sell " + price(p.getAvgHighPrice()),
            "Buy " + price(p.getAvgLowPrice()),
            "Vol " + qty(buyVol + sellVol) + " (" + qty(buyVol) + " high, " + qty(sellVol) + " low)",
        };
        Color[] colors = {CustomColors.CHART_LABEL, CustomColors.CHART_INSTABUY_TEXT,
            CustomColors.CHART_INSTASELL_TEXT, Color.WHITE};
        g.setFont(FontManager.getRunescapeSmallFont());
        FontMetrics fm = g.getFontMetrics();
        int w = 0;
        for (String l : lines) {
            w = Math.max(w, fm.stringWidth(l));
        }
        int lineH = fm.getAscent() + 1;
        int boxW = w + 8;
        int boxH = lines.length * lineH + 5;
        int x = hoverX > getWidth() / 2 ? hoverX - boxW - 6 : hoverX + 6;
        x = Math.max(1, Math.min(x, getWidth() - boxW - 1));
        int y = 4;
        g.setColor(TOOLTIP_BG);
        g.fillRoundRect(x, y, boxW, boxH, 4, 4);
        g.setColor(CustomColors.CHART_PANEL_BORDER);
        g.drawRoundRect(x, y, boxW, boxH, 4, 4);
        for (int i = 0; i < lines.length; i++) {
            g.setColor(colors[i]);
            g.drawString(lines[i], x + 4, y + 2 + (i + 1) * lineH - 1);
        }
    }

    /** "1.85M" like everywhere else in the sidebar; "no trade" when nothing traded at that price in the bucket. */
    private static String price(Long v) {
        return v == null ? "no trade" : com.flippingutilities.v2.ui.UiFormat.price(v);
    }

    private static String qty(long v) {
        return com.flippingutilities.v2.ui.UiFormat.qty(v);
    }

    /** True once a break-even line is set (the legend lists it only then). */
    public boolean hasBreakEven() {
        return breakEven > 0;
    }

    /** {any buy dots, any sell dots}: the legend lists only the markers on screen. */
    public boolean[] fillKinds() {
        boolean[] k = new boolean[2];
        for (TimeSeriesChart.FillDot d : fills) {
            k[d.isBuy() ? 0 : 1] = true;
        }
        return k;
    }
}
