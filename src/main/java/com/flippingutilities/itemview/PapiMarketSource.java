package com.flippingutilities.itemview;

import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.utilities.HttpHeaders;
import com.flippingutilities.utilities.WikiDataSource;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Item page data from papi (the osrs.cloud price API, Timescale-backed, Cloudflare-cached).
 *
 * <ul>
 *   <li>series: /prices/series/{interval}/{id}/{from}/{to}. "to" is snapped to the interval so
 *   every client in the same bucket asks for the same URL (edge cache hit), and the response is
 *   kept in process until the next bucket.</li>
 *   <li>24h volume: bulk /volumes (~23 KB gzip for every item), kept 5 minutes.</li>
 *   <li>insta prices: bulk /prices/latest kept 30 s (liveQuotes = null, the consented default),
 *   or from liveQuotes when given.</li>
 * </ul>
 * Only built by MarketSourceSelector for logged-in users who consented to papi requests.
 */
public final class PapiMarketSource implements MarketDataSource {
    private final OkHttpClient http;
    private final Gson gson;
    private final String baseUrl;
    private final Clock clock;
    private final Function<Integer, MarketQuote> liveQuotes;

    final SingleFlightCache<String, TimeseriesResponse> seriesCache;
    final SingleFlightCache<String, Map<Integer, Long>> volumeCache;
    final SingleFlightCache<String, Map<Integer, MarketQuote>> latestCache;

    public PapiMarketSource(OkHttpClient http, Gson gson, String baseUrl, Clock clock,
                            Function<Integer, MarketQuote> liveQuotes) {
        this.http = http;
        this.gson = gson;
        this.baseUrl = baseUrl;
        this.clock = clock;
        this.liveQuotes = liveQuotes;
        this.seriesCache = new SingleFlightCache<>(40, clock, (r, at) -> nextBucket(r.getTimestep(), at));
        this.volumeCache = new SingleFlightCache<>(1, clock, (r, at) -> at.plus(Duration.ofMinutes(5)));
        this.latestCache = new SingleFlightCache<>(1, clock, (r, at) -> at.plusSeconds(30));
    }

    /** papi host for a wiki market, or null when papi does not serve it (DMM: use the wiki). */
    public static String baseUrlFor(WikiDataSource market) {
        switch (market) {
            case REGULAR:
                return "https://papi.osrs.cloud";
            case HARDCORE:
                return "https://papi-hc.osrs.cloud";
            default:
                return null;
        }
    }

    @Override
    public String attribution() {
        return "prices: osrs.cloud";
    }

    @Override
    public CompletableFuture<MarketQuote> quote(int itemId) {
        CompletableFuture<MarketQuote> prices;
        MarketQuote live = liveQuotes == null ? null : liveQuotes.apply(itemId);
        if (live != null) {
            prices = CompletableFuture.completedFuture(live);
        } else {
            prices = latestCache.get("latest", () -> getJson("/prices/latest").thenApply(this::parseLatest))
                .thenApply(all -> all.getOrDefault(itemId, MarketQuote.empty()));
        }
        CompletableFuture<Map<Integer, Long>> volumes = volumeCache
            .get("volumes", () -> getJson("/volumes").thenApply(this::parseVolumes))
            // volume is secondary: a failed /volumes must not fail the price block
            .exceptionally(e -> Collections.emptyMap());
        return prices.thenCombine(volumes, (q, v) -> q.withDailyVolume(v.get(itemId)));
    }

    @Override
    public CompletableFuture<TimeseriesResponse> series(int itemId, Timestep timestep) {
        Window w = window(timestep, clock.instant());
        String path = String.format("/prices/series/%s/%d/%d/%d?limit=500", w.interval, itemId, w.from, w.to);
        return seriesCache.get(path, () -> getJson(path).thenApply(json -> {
            TimeseriesPoint[] points = gson.fromJson(json, TimeseriesPoint[].class);
            if (points == null || Arrays.asList(points).contains(null)) {
                throw new IllegalStateException("papi series: invalid body");
            }
            return new TimeseriesResponse(Arrays.asList(points), (long) itemId, w.from, w.to, w.step);
        }));
    }

    /** Window for a chart timestep; "to" snapped to the start of the current bucket. */
    static Window window(Timestep timestep, Instant now) {
        String interval;
        long step;
        switch (timestep) {
            case FIVE_MINUTES:
                interval = "5m";
                step = 300;
                break;
            case ONE_HOUR:
                interval = "1h";
                step = 3600;
                break;
            case SIX_HOURS:
                interval = "6h";
                step = 21600;
                break;
            default:
                interval = "24h";
                step = 86400;
                break;
        }
        long to = now.getEpochSecond() / step * step;
        return new Window(interval, step, to - timestep.getMaxTimeRangeSeconds(), to);
    }

    static final class Window {
        final String interval;
        final long step;
        final long from;
        final long to;

        Window(String interval, long step, long from, long to) {
            this.interval = interval;
            this.step = step;
            this.from = from;
            this.to = to;
        }
    }

    private static Instant nextBucket(Long stepSeconds, Instant fetchedAt) {
        long step = stepSeconds == null || stepSeconds <= 0 ? 300 : stepSeconds;
        long next = (fetchedAt.getEpochSecond() / step + 1) * step;
        return Instant.ofEpochSecond(next + 15);
    }

    private Map<Integer, MarketQuote> parseLatest(String json) {
        Map<Integer, MarketQuote> out = new HashMap<>();
        for (JsonElement e : gson.fromJson(json, JsonArray.class)) {
            JsonObject o = e.getAsJsonObject();
            out.put(o.get("id").getAsInt(), new MarketQuote(
                longOrNull(o, "instabuy"), longOrNull(o, "instasell"),
                longOrNull(o, "instabuyTime"), longOrNull(o, "instasellTime"), null));
        }
        return out;
    }

    private Map<Integer, Long> parseVolumes(String json) {
        Map<Integer, Long> out = new HashMap<>();
        for (JsonElement e : gson.fromJson(json, JsonArray.class)) {
            JsonObject o = e.getAsJsonObject();
            out.put(o.get("id").getAsInt(), o.get("volume").getAsLong());
        }
        return out;
    }

    private static Long longOrNull(JsonObject o, String key) {
        JsonElement v = o.get(key);
        return v == null || v.isJsonNull() ? null : (long) v.getAsDouble();
    }

    private CompletableFuture<String> getJson(String path) {
        CompletableFuture<String> result = new CompletableFuture<>();
        Request request = new Request.Builder()
            .url(baseUrl + path)
            .header(HttpHeaders.USER_AGENT_HEADER, HttpHeaders.userAgent())
            .build();
        try {
            http.newCall(request).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    result.completeExceptionally(e);
                }

                @Override
                public void onResponse(Call call, Response response) {
                    try (ResponseBody body = response.body()) {
                        if (!response.isSuccessful() || body == null) {
                            // typed: the caches wait a 429 out (Retry-After) for every key
                            throw new HttpStatusException("papi HTTP " + response.code() + " " + path, response.code(),
                                response.header("Retry-After"));
                        }
                        result.complete(body.string());
                    } catch (IOException | RuntimeException e) {
                        result.completeExceptionally(e);
                    }
                }
            });
        } catch (RuntimeException e) {
            result.completeExceptionally(e);
        }
        return result;
    }
}
