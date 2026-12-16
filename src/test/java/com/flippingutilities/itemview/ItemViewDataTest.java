package com.flippingutilities.itemview;

import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.google.gson.Gson;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ItemViewDataTest {
    private static final Instant NOW = Instant.ofEpochSecond(1_797_360_900L);
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    // ---- metrics ----

    @Test
    public void marginIsInstaBuyAfterTaxMinusInstaSell() {
        MarketQuote q = new MarketQuote(793_824L, 773_583L, null, null, null);
        ItemMetrics m = ItemMetrics.of(4151, q, new GeLimitState(70, 45, NOW));
        assertEquals(15_876L, (long) m.getTaxEach()); // floor(2%)
        assertEquals(793_824L - 15_876L - 773_583L, (long) m.getMarginAfterTax());
        assertEquals(4_365L * 45, (long) m.getPotentialProfit()); // remaining, not total
        assertEquals(4_365d / 773_583d, m.getRoi(), 1e-12);
    }

    @Test
    public void taxIsCappedAndExemptItemsPayNone() {
        MarketQuote big = new MarketQuote(1_500_000_000L, 1_400_000_000L, null, null, null);
        assertEquals(5_000_000L, (long) ItemMetrics.of(20997, big, null).getTaxEach());
        MarketQuote bond = new MarketQuote(10_000_000L, 9_000_000L, null, null, null);
        assertEquals(0L, (long) ItemMetrics.of(13190, bond, null).getTaxEach()); // OSRS bond
    }

    @Test
    public void missingSidesNeverBecomeZero() {
        ItemMetrics m = ItemMetrics.of(4151, new MarketQuote(100L, null, null, null, null), null);
        assertEquals(2L, (long) m.getTaxEach());
        assertNull(m.getMarginAfterTax());
        assertNull(m.getRoi());
        assertNull(m.getPotentialProfit());
        assertNull(ItemMetrics.of(4151, MarketQuote.empty(), null).getTaxEach());
    }

    // ---- single flight ----

    @Test
    public void concurrentCallersShareOneLoadAndCancellingOneKeepsTheOther() {
        SingleFlightCache<String, String> cache = new SingleFlightCache<>(4, CLOCK, (v, at) -> at.plusSeconds(60));
        CompletableFuture<String> load = new CompletableFuture<>();
        CompletableFuture<String> a = cache.get("k", () -> load);
        CompletableFuture<String> b = cache.get("k", () -> {
            throw new AssertionError("second load");
        });
        a.cancel(false);
        load.complete("v");
        assertEquals("v", b.join());
        assertEquals("v", cache.get("k", () -> null).join()); // hit
        assertEquals(1, cache.loads.get());
        assertEquals(1, cache.coalesced.get());
        assertEquals(1, cache.hits.get());
    }

    @Test
    public void failuresAreNotCached() {
        SingleFlightCache<String, String> cache = new SingleFlightCache<>(4, CLOCK, (v, at) -> at.plusSeconds(60));
        CompletableFuture<String> boom = new CompletableFuture<>();
        boom.completeExceptionally(new IllegalStateException("503"));
        assertTrue(cache.get("k", () -> boom).isCompletedExceptionally());
        assertEquals("ok", cache.get("k", () -> CompletableFuture.completedFuture("ok")).join());
        assertEquals(2, cache.loads.get());
    }

    // ---- papi ----

    @Test
    public void seriesWindowSnapsToTheBucketSoClientsShareEdgeCacheKeys() {
        PapiMarketSource.Window w = PapiMarketSource.window(Timestep.FIVE_MINUTES, NOW.plusSeconds(123));
        assertEquals("5m", w.interval);
        assertEquals(0, w.to % 300);
        assertEquals(86_400, w.to - w.from);
        PapiMarketSource.Window y = PapiMarketSource.window(Timestep.TWENTY_FOUR_HOURS, NOW);
        assertEquals("24h", y.interval);
        assertEquals(0, y.to % 86_400);
    }

    @Test
    public void papiSeriesParsesVolumesAndCoalescesConcurrentRequests() throws Exception {
        String body = new String(Files.readAllBytes(Paths.get("src/test/resources/itemview/series-5m-4151.json")),
            StandardCharsets.UTF_8);
        List<String> urls = new CopyOnWriteArrayList<>();
        CountDownLatch release = new CountDownLatch(1);
        OkHttpClient http = fake((req) -> {
            urls.add(req.url().toString());
            release.await(5, TimeUnit.SECONDS);
            return body;
        });
        PapiMarketSource papi = new PapiMarketSource(http, new Gson(), "https://papi.osrs.cloud", CLOCK, null);
        CompletableFuture<TimeseriesResponse> a = papi.series(4151, Timestep.FIVE_MINUTES);
        CompletableFuture<TimeseriesResponse> b = papi.series(4151, Timestep.FIVE_MINUTES);
        release.countDown();
        TimeseriesResponse r = a.get(5, TimeUnit.SECONDS);
        assertEquals(r, b.get(5, TimeUnit.SECONDS));
        assertEquals(1, urls.size());
        assertTrue(urls.get(0).startsWith("https://papi.osrs.cloud/prices/series/5m/4151/"));
        assertEquals(284, r.getData().size());
        assertEquals(300L, (long) r.getTimestep());
        assertTrue(r.getData().stream().anyMatch(p -> p.getLowPriceVolume() != null && p.getLowPriceVolume() > 0));
        // cached until the next bucket
        assertTrue(papi.series(4151, Timestep.FIVE_MINUTES).isDone());
        assertEquals(1, urls.size());
    }

    @Test
    public void quoteUsesLiveFeedAndSurvivesAVolumesOutage() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        OkHttpClient http = fake(req -> {
            calls.incrementAndGet();
            throw new java.io.IOException("down");
        });
        MarketQuote live = new MarketQuote(10L, 8L, 1L, 2L, null);
        PapiMarketSource papi = new PapiMarketSource(http, new Gson(), "https://papi.osrs.cloud", CLOCK, id -> live);
        MarketQuote q = papi.quote(561).get(5, TimeUnit.SECONDS);
        assertEquals(10L, (long) q.getInstaBuy());
        assertNull(q.getDailyVolume());
        assertEquals(1, calls.get()); // only /volumes was requested
    }

    @Test
    public void quoteFallsBackToPapiLatestAndMergesVolume() throws Exception {
        OkHttpClient http = fake(req -> req.url().encodedPath().equals("/volumes")
            ? "[{\"id\":4151,\"volume\":4126}]"
            : "[{\"id\":4151,\"instabuy\":793824,\"instasell\":773583,\"instabuyTime\":1,\"instasellTime\":2},"
            + "{\"id\":2,\"instabuy\":null,\"instasell\":5,\"instabuyTime\":null,\"instasellTime\":3}]");
        PapiMarketSource papi = new PapiMarketSource(http, new Gson(), "https://papi.osrs.cloud", CLOCK, id -> null);
        MarketQuote q = papi.quote(4151).get(5, TimeUnit.SECONDS);
        assertEquals(793_824L, (long) q.getInstaBuy());
        assertEquals(4_126L, (long) q.getDailyVolume());
        MarketQuote other = papi.quote(2).get(5, TimeUnit.SECONDS);
        assertNull(other.getInstaBuy());
        assertNull(other.getDailyVolume());
        assertFalse(papi.quote(999).get(5, TimeUnit.SECONDS).getInstaSell() != null);
    }

    @Test
    public void wikiVolumeSumsBothSides() {
        TimeseriesResponse r = new TimeseriesResponse(java.util.Arrays.asList(
            new com.flippingutilities.model.TimeseriesPoint(0, 1L, 1L, 3L, 4L),
            new com.flippingutilities.model.TimeseriesPoint(300, 1L, 1L, null, 2L)));
        assertEquals(9L, (long) WikiMarketSource.sumVolume(r));
        assertNull(WikiMarketSource.sumVolume(new TimeseriesResponse(Collections.emptyList())));
    }

    interface Handler {
        String handle(Request request) throws Exception;
    }

    private static OkHttpClient fake(Handler handler) {
        return new OkHttpClient.Builder().addInterceptor(chain -> {
            Request req = chain.request();
            String body;
            try {
                body = handler.handle(req);
            } catch (java.io.IOException e) {
                throw e;
            } catch (Exception e) {
                throw new java.io.IOException(e);
            }
            return new Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(ResponseBody.create(MediaType.parse("application/json"), body)).build();
        }).build();
    }
}
