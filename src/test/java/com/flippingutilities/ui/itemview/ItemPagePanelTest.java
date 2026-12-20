package com.flippingutilities.ui.itemview;

import com.flippingutilities.v2.ui.UiFormat;

import com.flippingutilities.itemview.ItemHistorySummary;
import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.uiutilities.GraphLoadState;
import org.junit.Test;

import javax.swing.JLabel;
import java.awt.Component;
import java.awt.Container;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Load-ordering behaviour of the item page; direct executors, no EDT or network. */
public class ItemPagePanelTest {
    private final long now = Instant.now().getEpochSecond();
    private final Clock clock = Clock.fixed(Instant.ofEpochSecond(now), ZoneOffset.UTC);
    private final ItemViewFakes.ScriptedMarket market = new ItemViewFakes.ScriptedMarket();
    private final Map<Integer, CompletableFuture<MarketQuote>> quotes = new HashMap<>();
    private final Map<String, CompletableFuture<TimeseriesResponse>> series = new HashMap<>();
    private final Map<Integer, ItemHistorySummary> history = new HashMap<>();

    private ItemPagePanel page() {
        market.quotes = id -> quotes.computeIfAbsent(id, k -> new CompletableFuture<>());
        market.series = (id, t) -> series.computeIfAbsent(id + ":" + t, k -> new CompletableFuture<>());
        return new ItemPagePanel(market, ItemViewFakes.limits(new HashMap<>()), ItemViewFakes.history(history),
            (id, l) -> { }, Runnable::run, Runnable::run, clock);
    }

    @Test
    public void lateResponsesForAPreviousItemAreDropped() {
        ItemPagePanel page = page();
        page.showItem(ItemViewFakes.WHIP);
        page.showItem(ItemViewFakes.RELIC_SET);
        quotes.get(4151).complete(new MarketQuote(793_824L, 773_583L, now, now, 1L));
        series.get("4151:" + Timestep.FIVE_MINUTES).complete(
            ItemViewFakes.series("/itemview/series-5m-4151.json", now, 600, 300));
        assertFalse(texts(page).contains(UiFormat.price(793_824L)));
        assertEquals(GraphLoadState.LOADING, page.chart().getState());

        quotes.get(28777).complete(new MarketQuote(199_995L, 33_000L, now, now - 7200, 12L));
        // the market grid shows compact prices; the age moved to Market details and the stale note
        assertTrue(texts(page).contains(UiFormat.price(199_995L)));
        assertTrue(texts(page).contains("33,000"));
        assertEquals("Buy price is 2h old: the margin may be off.", ItemPagePanel.staleNote("2h", null));
    }

    @Test
    public void switchingTimestepDropsTheSlowerOldSeries() {
        ItemPagePanel page = page();
        page.showItem(ItemViewFakes.WHIP);
        page.selectTimestep(Timestep.ONE_HOUR);
        series.get("4151:" + Timestep.FIVE_MINUTES).complete(
            ItemViewFakes.series("/itemview/series-5m-4151.json", now, 600, 300));
        assertEquals(GraphLoadState.LOADING, page.chart().getState());
        series.get("4151:" + Timestep.ONE_HOUR).completeExceptionally(new RuntimeException("503"));
        assertEquals(GraphLoadState.FAILED, page.chart().getState());
        assertEquals(2, market.seriesCalls.get());
    }

    @Test
    public void historyBlockCollapsesWhenTheItemWasNeverTraded() {
        ItemPagePanel page = page();
        page.showItem(ItemViewFakes.WHIP);
        assertTrue(texts(page).contains("You have not traded this item."));
        history.put(28777, ItemHistorySummary.builder().flips(3).realizedProfit(-48_500).unknownCostQty(2).build());
        page.showItem(ItemViewFakes.RELIC_SET);
        assertTrue(texts(page).contains("-48,500"));
        assertTrue(texts(page).contains("2 sold"));
    }

    @Test
    public void quoteFailureShowsRetryAndRetryReloads() {
        ItemPagePanel page = page();
        page.showItem(ItemViewFakes.WHIP);
        quotes.remove(4151).completeExceptionally(new RuntimeException("down"));
        assertTrue(texts(page).contains("Prices unavailable · click to retry"));
        page.refreshQuote();
        assertEquals(2, market.quoteCalls.get());
    }

    @Test
    public void volumeBarsAreDrawnUnderThePriceLinesOnlyWhenTheSeriesHasVolume() {
        assertTrue(volumePixels(ItemViewFakes.series("/itemview/series-5m-4151.json", now, 600, 300)) > 50);
        // the default (no consent) wiki v2 timeseries has volumes too
        assertTrue(volumePixels(ItemViewFakes.series("/itemview/wiki-ts-24h-4151.json", now, 300, 300)) > 50);
        TimeseriesResponse noVolume = new TimeseriesResponse(java.util.Arrays.asList(
            new com.flippingutilities.model.TimeseriesPoint(now - 3600, 100L, 90L),
            new com.flippingutilities.model.TimeseriesPoint(now - 600, 110L, 95L)));
        assertEquals(0, volumePixels(noVolume));
    }

    @Test
    public void loadingStateIsStatic() {
        ItemChartComponent chart = new ItemChartComponent(170);
        chart.setSize(213, 170);
        chart.showLoading();
        assertTrue(paint(chart).equals(paint(chart)));
    }

    /** Volume-coloured pixels in the bottom band of the plot. */
    private static int volumePixels(TimeseriesResponse series) {
        ItemChartComponent chart = new ItemChartComponent(170);
        chart.setSize(213, 170);
        chart.showData(series, Timestep.FIVE_MINUTES);
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(213, 170,
            java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = img.createGraphics();
        chart.paint(g);
        g.dispose();
        int count = 0;
        for (int y = 115; y < 150; y++) {
            for (int x = 40; x < 205; x++) {
                java.awt.Color c = new java.awt.Color(img.getRGB(x, y));
                boolean greenBar = c.getGreen() > 60 && c.getGreen() < 140 && c.getRed() < 40;
                boolean redBar = c.getRed() > 60 && c.getRed() < 140 && c.getGreen() < 40;
                if (greenBar || redBar) {
                    count++;
                }
            }
        }
        return count;
    }

    private static String paint(ItemChartComponent chart) {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(213, 170,
            java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = img.createGraphics();
        chart.paint(g);
        g.dispose();
        return java.util.Arrays.toString(img.getRGB(0, 0, 213, 170, null, 0, 213));
    }

    private static List<String> texts(Container root) {
        List<String> out = new ArrayList<>();
        for (Component c : root.getComponents()) {
            if (c instanceof JLabel && c.isVisible()) {
                out.add(((JLabel) c).getText());
            }
            if (c instanceof Container && c.isVisible()) {
                out.addAll(texts((Container) c));
            }
        }
        return out;
    }
}
