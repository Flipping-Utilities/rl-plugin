package com.flippingutilities.itemview;

import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.utilities.WikiDataSource;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Picks the item page's price source on every call, so logging out or withdrawing consent takes
 * effect on the next request.
 *
 * Policy (owner decision): papi is a third-party host from the user's point of view, so it is
 * only contacted for logged-in users who explicitly consented. Everyone else - the default -
 * uses the wiki endpoints the plugin already calls (v2 /latest feed + v2 /timeseries, whose
 * points carry volumes). DMM always uses the wiki (papi has no DMM market).
 */
public final class MarketSourceSelector implements MarketDataSource {
    private final BooleanSupplier loggedIn;
    private final BooleanSupplier papiConsent;
    private final Supplier<WikiDataSource> market;
    private final MarketDataSource wiki;
    private final Function<String, MarketDataSource> papiFactory;
    private final Map<WikiDataSource, MarketDataSource> papiByMarket = new EnumMap<>(WikiDataSource.class);

    /**
     * @param papiFactory builds a papi source for a base URL; called lazily, at most once per
     *                    market, and only once consent was given (nothing touches papi before).
     */
    public MarketSourceSelector(BooleanSupplier loggedIn, BooleanSupplier papiConsent,
                                Supplier<WikiDataSource> market, MarketDataSource wiki,
                                Function<String, MarketDataSource> papiFactory) {
        this.loggedIn = loggedIn;
        this.papiConsent = papiConsent;
        this.market = market;
        this.wiki = wiki;
        this.papiFactory = papiFactory;
    }

    /** The source the next request will use. */
    public synchronized MarketDataSource current() {
        WikiDataSource m = market.get();
        String papiBase = PapiMarketSource.baseUrlFor(m);
        if (papiBase == null || !loggedIn.getAsBoolean() || !papiConsent.getAsBoolean()) {
            return wiki;
        }
        return papiByMarket.computeIfAbsent(m, k -> papiFactory.apply(papiBase));
    }

    @Override
    public CompletableFuture<MarketQuote> quote(int itemId) {
        return current().quote(itemId);
    }

    @Override
    public CompletableFuture<TimeseriesResponse> series(int itemId, Timestep timestep) {
        return current().series(itemId, timestep);
    }

    @Override
    public String attribution() {
        return current().attribution();
    }
}
