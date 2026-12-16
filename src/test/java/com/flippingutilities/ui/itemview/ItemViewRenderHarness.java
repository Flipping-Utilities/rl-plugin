package com.flippingutilities.ui.itemview;

import com.flippingutilities.itemview.GeLimitState;
import com.flippingutilities.itemview.ItemHistorySummary;
import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.model.Timestep;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.laf.RuneLiteLAF;

import javax.imageio.ImageIO;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;

/**
 * Renders the item lookup states headlessly with fakes (real papi fixture data, no network,
 * no client). Usage: ItemViewRenderHarness [outputDir]. Writes state-width.png and sheet-width.png.
 */
public final class ItemViewRenderHarness {
    static final int[] WIDTHS = {225, 300};

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        File out = new File(args.length == 0 ? "build/ui-preview/item-view" : args[0]);
        out.mkdirs();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            SwingUtilities.invokeAndWait(RuneLiteLAF::setup);
            for (int width : WIDTHS) {
                Map<String, BufferedImage> shots = new LinkedHashMap<>();
                for (Map.Entry<String, Consumer<Fixture>> state : states().entrySet()) {
                    BufferedImage[] img = new BufferedImage[1];
                    SwingUtilities.invokeAndWait(() -> img[0] = render(state.getValue(), width, scheduler));
                    shots.put(state.getKey(), img[0]);
                    ImageIO.write(img[0], "png", new File(out, state.getKey() + "-" + width + ".png"));
                }
                ImageIO.write(sheet(shots, width), "png", new File(out, "sheet-" + width + ".png"));
            }
        } finally {
            scheduler.shutdownNow();
        }
        SwingUtilities.invokeAndWait(() -> timePaint(scheduler));
        System.out.println("wrote " + out.getAbsolutePath());
        System.exit(0);
    }

    /** Everything one state needs; states mutate it before the panel is built. */
    static final class Fixture {
        final long now = Instant.now().getEpochSecond();
        final Clock clock = Clock.fixed(Instant.ofEpochSecond(now), ZoneOffset.UTC);
        final ItemViewFakes.ScriptedMarket market = new ItemViewFakes.ScriptedMarket();
        final Map<Integer, GeLimitState> limits = new HashMap<>();
        final Map<Integer, ItemHistorySummary> history = new HashMap<>();
        Consumer<ItemLookupPanel> action = p -> { };
        Timestep timestep = Timestep.FIVE_MINUTES;
        boolean hover;

        MarketQuote whipQuote() {
            return new MarketQuote(793_824L, 773_583L, now - 96, now - 123, 4_126L);
        }
    }

    static Map<String, Consumer<Fixture>> states() {
        Map<String, Consumer<Fixture>> s = new LinkedHashMap<>();
        s.put("search-results", f -> f.action = p -> p.showResults("abyssal",
            ItemViewFakes.catalog().search("abyssal", ItemLookupPanel.MAX_RESULTS)));
        s.put("search-empty", f -> f.action = p -> p.showResults("zzzz", Collections.emptyList()));
        s.put("loading", f -> f.action = p -> p.openItem(ItemViewFakes.WHIP));
        s.put("loaded", f -> {
            loadedWhip(f);
            f.limits.put(4151, new GeLimitState(70, 45, Instant.ofEpochSecond(f.now + 2 * 3600 + 13 * 60)));
            f.history.put(4151, ItemHistorySummary.builder()
                .realizedProfit(12_431_220).flips(184).openLotQty(12).openLotCost(12 * 774_100L)
                .lastTradeAt(Instant.ofEpochSecond(f.now - 3 * 3600)).build());
        });
        s.put("loaded-hover", f -> {
            states().get("loaded").accept(f);
            f.hover = true;
        });
        s.put("loaded-1w", f -> {
            states().get("loaded").accept(f);
            f.market.attribution = "prices: osrs.cloud"; // consented, logged-in user: papi
            f.timestep = Timestep.ONE_HOUR;
        });
        s.put("no-history", f -> loadedWhip(f));
        s.put("error", f -> {
            f.market.quotes = id -> failed();
            f.market.series = (id, t) -> failed();
            f.action = p -> p.openItem(ItemViewFakes.WHIP);
        });
        s.put("long-name", f -> {
            f.market.attribution = "prices: osrs.cloud";
            f.market.quotes = id -> CompletableFuture.completedFuture(
                new MarketQuote(199_995L, 33_000L, f.now - 1_169, f.now - 307_363, 12L));
            f.market.series = (id, t) -> CompletableFuture.completedFuture(
                ItemViewFakes.series("/itemview/series-5m-28777.json", f.now, 1_169, 300));
            f.history.put(28777, ItemHistorySummary.builder()
                .realizedProfit(-48_500).flips(3).unknownCostQty(2).merchQty(3).merchCost(540_000)
                .lastTradeAt(Instant.ofEpochSecond(f.now - 9 * 86400)).build());
            f.action = p -> p.openItem(ItemViewFakes.RELIC_SET);
        });
        return s;
    }

    /** Default (free) path: wiki v2 timeseries fixture; the 1w state uses the papi fixture. */
    private static void loadedWhip(Fixture f) {
        f.market.quotes = id -> CompletableFuture.completedFuture(f.whipQuote());
        f.market.series = (id, t) -> CompletableFuture.completedFuture(t == Timestep.ONE_HOUR
            ? ItemViewFakes.series("/itemview/series-1h-4151.json", f.now, 3 * 3600, 3600)
            : ItemViewFakes.series("/itemview/wiki-ts-24h-4151.json", f.now, 300, 300));
        f.action = p -> p.openItem(ItemViewFakes.WHIP);
    }

    private static <T> CompletableFuture<T> failed() {
        CompletableFuture<T> f = new CompletableFuture<>();
        f.completeExceptionally(new java.io.IOException("papi HTTP 503"));
        return f;
    }

    static BufferedImage render(Consumer<Fixture> state, int width, ScheduledExecutorService scheduler) {
        Fixture f = new Fixture();
        state.accept(f);
        ItemPagePanel page = new ItemPagePanel(f.market, ItemViewFakes.limits(f.limits),
            ItemViewFakes.history(f.history), ItemViewFakes.icons(), Runnable::run, Runnable::run, f.clock);
        ItemLookupPanel panel = new ItemLookupPanel(ItemViewFakes.catalog(), page, ItemViewFakes.icons(),
            id -> id == 4151 ? f.whipQuote() : null, scheduler, Runnable::run);
        panel.setBorder(new javax.swing.border.EmptyBorder(6, 6, 6, 6));
        f.action.accept(panel);
        if (f.timestep != Timestep.FIVE_MINUTES) {
            page.selectTimestep(f.timestep);
        }
        if (f.hover) {
            layoutAt(panel, width);
            // the chart learns its geometry while painting; paint once before hovering
            BufferedImage warm = new BufferedImage(width, 2000, BufferedImage.TYPE_INT_ARGB);
            Graphics2D wg = warm.createGraphics();
            panel.printAll(wg);
            wg.dispose();
            ItemChartComponent chart = page.chart();
            chart.hover((int) (chart.getWidth() * 0.62), chart.getHeight() / 2);
        }
        int height = layoutAt(panel, width);
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        panel.printAll(g);
        g.dispose();
        return img;
    }

    /** EDT cost of building + painting the loaded page (chart included), and of repainting it. */
    private static void timePaint(ScheduledExecutorService scheduler) {
        for (int i = 0; i < 20; i++) {
            render(states().get("loaded"), 225, scheduler); // warm up
        }
        int n = 100;
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            render(states().get("loaded"), 225, scheduler);
        }
        long build = (System.nanoTime() - t0) / n;
        Fixture f = new Fixture();
        states().get("loaded-1w").accept(f);
        BufferedImage img = new BufferedImage(225, 160, BufferedImage.TYPE_INT_ARGB);
        ItemChartComponent chart = new ItemChartComponent(170);
        chart.setSize(213, 170);
        chart.showData(f.market.series(4151, Timestep.ONE_HOUR).join(), Timestep.ONE_HOUR);
        Graphics2D g = img.createGraphics();
        for (int i = 0; i < 50; i++) {
            chart.paint(g);
        }
        t0 = System.nanoTime();
        for (int i = 0; i < 500; i++) {
            chart.paint(g);
        }
        long paint = (System.nanoTime() - t0) / 500;
        g.dispose();
        System.out.printf("perf: build+layout+paint loaded page %.2f ms; chart repaint (169 pts) %.3f ms%n",
            build / 1e6, paint / 1e6);
    }

    /** Lays the panel out at the sidebar width; returns its preferred height (min 260). */
    static int layoutAt(JPanel panel, int width) {
        panel.setSize(width, 2000);
        layout(panel);
        layout(panel); // wrapped text areas need a width before they report their height
        int height = Math.max(260, panel.getPreferredSize().height);
        panel.setSize(width, height);
        layout(panel);
        return height;
    }

    private static void layout(Container root) {
        root.invalidate();
        root.doLayout();
        for (Component child : root.getComponents()) {
            if (child instanceof Container) {
                layout((Container) child);
            }
        }
    }

    private static BufferedImage sheet(Map<String, BufferedImage> shots, int width) {
        int gap = 14;
        int title = 18;
        int maxH = shots.values().stream().mapToInt(BufferedImage::getHeight).max().orElse(0);
        int cols = shots.size();
        BufferedImage img = new BufferedImage(gap + cols * (width + gap), title + maxH + 2 * gap,
            BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(16, 16, 16));
        g.fillRect(0, 0, img.getWidth(), img.getHeight());
        g.setFont(FontManager.getRunescapeBoldFont());
        int x = gap;
        List<String> names = new ArrayList<>(shots.keySet());
        for (String name : names) {
            g.setColor(ColorScheme.GRAND_EXCHANGE_PRICE);
            g.drawString(name + " @ " + width + "px", x, gap + 10);
            g.drawImage(shots.get(name), x, gap + title, null);
            x += width + gap;
        }
        g.dispose();
        return img;
    }
}
