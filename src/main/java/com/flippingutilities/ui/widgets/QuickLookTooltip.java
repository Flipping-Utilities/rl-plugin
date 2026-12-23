package com.flippingutilities.ui.widgets;

import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.uiutilities.GraphLoadState;
import com.flippingutilities.ui.uiutilities.GraphStatusRenderer;
import com.flippingutilities.utilities.WikiItemMargins;
import com.flippingutilities.v2.ingame.SlotTooltip;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.ui.OfferText;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.SlotState;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Shape;
import java.util.ArrayList;
import java.util.List;


import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.overlay.components.LayoutableRenderableEntity;

/**
 * The price graph of a GE slot's item, under how its offer is doing: what the magnifier on the slot shows. This component
 * is self-contained and responsible only for rendering.
 */
public class QuickLookTooltip implements LayoutableRenderableEntity {

    private static final int PADDING = 5;
    private static final int LINE_HEIGHT = 16;
    private static final Color BACKGROUND_COLOR = new Color(0x10, 0x10, 0x10, 245);

    private final List<TextRow> textRows = new ArrayList<>();
    private final Point position = new Point();
    private final Dimension dimension = new Dimension();

    private final TimeSeriesChart chart;
    private GraphLoadState graphLoadState = GraphLoadState.LOADING;
    private final GraphStatusRenderer graphStatusRenderer = new GraphStatusRenderer();

    public QuickLookTooltip() {
        ChartConfig chartConfig = ChartConfig.builder()
                .labelFont(FontManager.getRunescapeSmallFont())
                .build();
        this.chart = new TimeSeriesChart(chartConfig);
    }

    /**
     * The offer in the sidebar's words, the wiki's two prices and how old they are.
     *
     * @param offer null while the live snapshot doesn't know it
     * @param wiki  null for an item the wiki has no price of
     */
    public void update(SlotRow offer, WikiItemMargins wiki, long now) {
        textRows.clear();
        if (offer != null && !offer.isEmpty()) {
            OfferText t = OfferText.of(offer, now);
            boolean look = offer.getState() == SlotState.OUTBID || offer.getState() == SlotState.IDLE;
            textRows.add(new TextRow(t.getState(), null, look ? Theme.WARN : Color.WHITE, true));
            textRows.add(new TextRow(t.getOffer(), null, Theme.TEXT, false));
            if (t.getBasis() != null) {
                textRows.add(new TextRow(t.getBasis(), null, Theme.TEXT, false));
            }
        }
        price("Wiki buy", wiki == null || !wiki.hasLow() ? null : wiki.getLow(), wiki == null ? null : wiki.getLowTime(), now);
        price("Wiki sell", wiki == null || !wiki.hasHigh() ? null : wiki.getHigh(), wiki == null ? null : wiki.getHighTime(), now);
    }

    private void price(String name, Long price, Long at, long now) {
        boolean known = price != null;
        long age = !known || at == null || at == 0 ? -1 : now - at * 1000;
        textRows.add(new TextRow(name, (known ? UiFormat.exact(price) + " gp" : "no price") + (age < 0 ? "" : ", " + UiFormat.ago(age)),
            age >= MarketPrices.OLD_MS ? Theme.WARN : Theme.TEXT, false));
    }

    public void setFitToData(boolean fitToData) {
        chart.setFitToData(fitToData);
    }

    public void setGraphData(TimeseriesResponse timeseries, Timestep timestep, long offerPrice) {
        chart.setDataSeries(timeseries, timestep, offerPrice);
        graphLoadState = chart.hasData() ? GraphLoadState.READY : GraphLoadState.EMPTY;
    }

    public void beginGraphLoad() {
        graphLoadState = GraphLoadState.LOADING;
    }

    public void showGraphFailure() {
        graphLoadState = GraphLoadState.FAILED;
    }

    public boolean canRetryGraph() {
        return graphLoadState == GraphLoadState.FAILED;
    }

    @Override
    public Dimension render(Graphics2D graphics) {
        if (textRows.isEmpty()) {
            return new Dimension();
        }

        final Font before = graphics.getFont();
        final Font regular = FontManager.getRunescapeFont();
        final Font bold = FontManager.getRunescapeBoldFont();
        // Use fixed chart dimensions instead of chart.getBounds() to ensure consistent sizing
        final int fixedChartWidth = 320;
        final int fixedChartHeight = 200;
        final int panelWidth = fixedChartWidth;
        List<TextRow> lines = new ArrayList<>();
        for (TextRow row : textRows) {
            if (row.right != null) {
                lines.add(row);
                continue;
            }
            for (String part : SlotTooltip.wrap(graphics.getFontMetrics(row.title ? bold : regular), row.left, panelWidth - 2 * PADDING)) {
                lines.add(new TextRow(part, null, row.color, row.title));
            }
        }
        final int panelHeight = PADDING * 3 + lines.size() * LINE_HEIGHT + fixedChartHeight;

        graphics.setColor(BACKGROUND_COLOR);
        graphics.fillRect(position.x, position.y, panelWidth, panelHeight);

        int y = position.y + PADDING + LINE_HEIGHT - 3;
        for (TextRow row : lines) {
            graphics.setFont(row.title ? bold : regular);
            graphics.setColor(row.right == null ? row.color : Theme.TEXT);
            graphics.drawString(row.left, position.x + PADDING, y);
            if (row.right != null) {
                graphics.setColor(row.color);
                graphics.drawString(row.right, position.x + panelWidth - PADDING - graphics.getFontMetrics().stringWidth(row.right), y);
            }
            y += LINE_HEIGHT;
        }
        graphics.setFont(before);

        int chartX = position.x;
        int chartY = position.y + panelHeight - fixedChartHeight;

        chart.setPreferredLocation(new Point(chartX, chartY));
        if (graphLoadState == GraphLoadState.READY && !chart.hasData()) {
            graphLoadState = GraphLoadState.EMPTY;
        }
        if (graphLoadState == GraphLoadState.READY) {
            chart.setPreferredLocation(new Point(chartX, chartY));
            Shape originalClip = graphics.getClip();
            graphics.setClip(chartX, chartY, fixedChartWidth, fixedChartHeight);
            chart.render(graphics);
            graphics.setClip(originalClip);
        } else {
            Rectangle chartBounds = new Rectangle(chartX, chartY, fixedChartWidth, fixedChartHeight);
            graphStatusRenderer.render(graphics, chartBounds, graphLoadState, false);
        }

        dimension.setSize(panelWidth, panelHeight);
        return dimension;
    }

    @Override
    public void setPreferredLocation(Point position) {
        this.position.setLocation(position);
    }

    @Override
    public void setPreferredSize(Dimension dimension) {
        // Not used, size is calculated dynamically
    }

    @Override
    public Rectangle getBounds() {
        return new Rectangle(position, dimension);
    }

    /** One line; with a right half, that has the colour. */
    private static final class TextRow {
        private final String left;
        private final String right;
        private final Color color;
        private final boolean title;

        private TextRow(String left, String right, Color color, boolean title) {
            this.left = left;
            this.right = right;
            this.color = color;
            this.title = title;
        }
    }
}
