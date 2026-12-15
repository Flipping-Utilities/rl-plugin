package com.flippingutilities.ui.itemview;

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
        assertFalse(texts(page).contains("793,824 · 0s"));
        assertEquals(GraphLoadState.LOADING, page.chart().getState());

        quotes.get(28777).complete(new MarketQuote(199_995L, 33_000L, now, now - 7200, 12L));
        assertTrue(texts(page).contains("199,995 · 0s"));
        assertTrue(texts(page).contains("33,000 · 2h"));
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
