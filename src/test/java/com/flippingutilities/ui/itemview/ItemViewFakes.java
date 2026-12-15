package com.flippingutilities.ui.itemview;

import com.flippingutilities.itemview.GeLimitSource;
import com.flippingutilities.itemview.GeLimitState;
import com.flippingutilities.itemview.ItemCatalog;
import com.flippingutilities.itemview.ItemHistorySource;
import com.flippingutilities.itemview.ItemHistorySummary;
import com.flippingutilities.itemview.ItemRef;
import com.flippingutilities.itemview.MarketDataSource;
import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.google.gson.Gson;

import javax.imageio.ImageIO;
import javax.swing.ImageIcon;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Offline fakes for the item view: no RuneLite client, no network. */
final class ItemViewFakes {
    static final ItemRef WHIP = new ItemRef(4151, "Abyssal whip", true, 70);
    static final ItemRef RELIC_SET = new ItemRef(28777, "Trailblazer reloaded relic hunter (t1) armour set", true, 5);

    private ItemViewFakes() {
    }

    /** Small in-memory catalog with the same ranking as RuneLiteItemCatalog. */
    static ItemCatalog catalog() {
        List<ItemRef> items = Arrays.asList(
            WHIP,
            new ItemRef(13265, "Abyssal dagger", true, 8),
            new ItemRef(13263, "Abyssal bludgeon", true, 8),
            new ItemRef(12004, "Kraken tentacle", true, 70),
            new ItemRef(26484, "Abyssal tentacle (or)", true, 8),
            new ItemRef(561, "Nature rune", false, 18000),
            RELIC_SET);
        return new ItemCatalog() {
            @Override
            public List<ItemRef> search(String query, int max) {
                String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
                if (q.length() < 2) {
                    return new ArrayList<>();
                }
                return items.stream()
                    .filter(i -> i.getName().toLowerCase(Locale.ROOT).contains(q))
                    .sorted((a, b) -> Integer.compare(a.getName().length(), b.getName().length()))
                    .limit(max)
                    .collect(Collectors.toList());
            }

            @Override
            public ItemRef get(int itemId) {
                return items.stream().filter(i -> i.getId() == itemId).findFirst().orElse(null);
            }
        };
    }

    /** Market whose answers are scripted per call; counts requests. */
    static final class ScriptedMarket implements MarketDataSource {
        final AtomicInteger quoteCalls = new AtomicInteger();
        final AtomicInteger seriesCalls = new AtomicInteger();
        Function<Integer, CompletableFuture<MarketQuote>> quotes = id -> new CompletableFuture<>();
        BiFunction<Integer, Timestep, CompletableFuture<TimeseriesResponse>> series = (id, t) -> new CompletableFuture<>();

        @Override
        public CompletableFuture<MarketQuote> quote(int itemId) {
            quoteCalls.incrementAndGet();
            return quotes.apply(itemId);
        }

        @Override
        public CompletableFuture<TimeseriesResponse> series(int itemId, Timestep timestep) {
            seriesCalls.incrementAndGet();
            return series.apply(itemId, timestep);
        }

        String attribution = "prices: OSRS Wiki";

        @Override
        public String attribution() {
            return attribution;
        }
    }

    static GeLimitSource limits(Map<Integer, GeLimitState> states) {
        return (id, catalogLimit) -> states.getOrDefault(id, GeLimitState.untracked(catalogLimit));
    }

    static ItemHistorySource history(Map<Integer, ItemHistorySummary> byItem) {
        return id -> byItem.getOrDefault(id, ItemHistorySummary.none());
    }

    static ItemIcons icons() {
        Map<Integer, ImageIcon> cache = new HashMap<>();
        return (id, label) -> label.setIcon(cache.computeIfAbsent(id, ItemViewFakes::loadIcon));
    }

    private static ImageIcon loadIcon(int id) {
        try (InputStream in = ItemViewFakes.class.getResourceAsStream("/itemview/icon-" + id + ".png")) {
            if (in != null) {
                return new ImageIcon(ImageIO.read(in));
            }
        } catch (Exception ignored) {
            // fall through to the placeholder
        }
        BufferedImage img = new BufferedImage(36, 32, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(90, 80, 60));
        g.fillRoundRect(6, 4, 24, 24, 6, 6);
        g.dispose();
        return new ImageIcon(img);
    }

    /**
     * Fixture series (real papi responses), shifted so the newest point sits {@code lagSeconds}
     * before {@code nowEpoch}: TimeSeriesChart anchors its x axis to the wall clock.
     */
    static TimeseriesResponse series(String resource, long nowEpoch, long lagSeconds, long step) {
        try (InputStream in = ItemViewFakes.class.getResourceAsStream(resource)) {
            InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8);
            // papi fixtures are a bare array, wiki v2 fixtures are {"data": [...], ...}
            TimeseriesPoint[] raw = resource.contains("wiki-")
                ? new Gson().fromJson(reader, TimeseriesResponse.class).getData().toArray(new TimeseriesPoint[0])
                : new Gson().fromJson(reader, TimeseriesPoint[].class);
            long newest = raw.length == 0 ? nowEpoch : raw[raw.length - 1].getTimestamp();
            long shift = (nowEpoch - lagSeconds) - newest;
            List<TimeseriesPoint> out = new ArrayList<>();
            for (TimeseriesPoint p : raw) {
                out.add(new TimeseriesPoint(p.getTimestamp() + shift, p.getAvgHighPrice(), p.getAvgLowPrice(),
                    p.getHighPriceVolume(), p.getLowPriceVolume()));
            }
            return new TimeseriesResponse(out, null, nowEpoch - 86400, nowEpoch, step);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
