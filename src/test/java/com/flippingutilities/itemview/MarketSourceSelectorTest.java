package com.flippingutilities.itemview;

import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.utilities.WikiDataSource;
import com.google.gson.Gson;
import org.junit.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class MarketSourceSelectorTest {
    private final AtomicBoolean loggedIn = new AtomicBoolean();
    private final AtomicBoolean consent = new AtomicBoolean();
    private final AtomicReference<WikiDataSource> market = new AtomicReference<>(WikiDataSource.REGULAR);
    private final List<String> papiBuilt = new ArrayList<>();
    private final MarketDataSource wiki = named("wiki");
    private final MarketSourceSelector selector = new MarketSourceSelector(loggedIn::get, consent::get, market::get,
        wiki, base -> {
            papiBuilt.add(base);
            return named(base);
        });

    @Test
    public void defaultsToTheWikiAndNeverBuildsPapiWithoutConsent() {
        assertSame(wiki, selector.current());
        loggedIn.set(true);
        assertSame(wiki, selector.current()); // logged in is not consent
        loggedIn.set(false);
        consent.set(true);
        assertSame(wiki, selector.current()); // consent needs a logged-in user
        assertTrue(papiBuilt.isEmpty());
    }

    @Test
    public void loggedInAndConsentedUsesPapiPerMarketUntilConsentIsWithdrawn() {
        loggedIn.set(true);
        consent.set(true);
        assertEquals("https://papi.osrs.cloud", selector.attribution());
        market.set(WikiDataSource.HARDCORE);
        assertEquals("https://papi-hc.osrs.cloud", selector.attribution());
        market.set(WikiDataSource.DMM);
        assertSame(wiki, selector.current()); // papi has no DMM
        market.set(WikiDataSource.REGULAR);
        selector.current();
        assertEquals(2, papiBuilt.size()); // built once per market
        consent.set(false);
        assertSame(wiki, selector.current());
    }

    /** The wiki v2 timeseries carries per-point volumes, so the free path gets volume bars too. */
    @Test
    public void wikiTimeseriesFixtureParsesVolumes() throws Exception {
        TimeseriesResponse r;
        try (InputStreamReader in = new InputStreamReader(
            getClass().getResourceAsStream("/itemview/wiki-ts-24h-4151.json"), StandardCharsets.UTF_8)) {
            r = new Gson().fromJson(in, TimeseriesResponse.class);
        }
        assertEquals(300L, (long) r.getTimestep());
        long withVolume = r.getData().stream()
            .filter(p -> p.getHighPriceVolume() != null && p.getLowPriceVolume() != null).count();
        assertTrue(withVolume > 250);
        Long total = WikiMarketSource.sumVolume(r);
        assertNotNull(total);
        long manual = 0;
        for (TimeseriesPoint p : r.getData()) {
            manual += (p.getHighPriceVolume() == null ? 0 : p.getHighPriceVolume())
                + (p.getLowPriceVolume() == null ? 0 : p.getLowPriceVolume());
        }
        assertEquals(manual, (long) total);
    }

    private static MarketDataSource named(String name) {
        return new MarketDataSource() {
            @Override
            public CompletableFuture<MarketQuote> quote(int itemId) {
                return CompletableFuture.completedFuture(MarketQuote.empty());
            }

            @Override
            public CompletableFuture<TimeseriesResponse> series(int itemId, Timestep timestep) {
                return new CompletableFuture<>();
            }

            @Override
            public String attribution() {
                return name;
            }
        };
    }
}
