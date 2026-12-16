package com.flippingutilities.itemview;

import com.flippingutilities.jobs.TimeseriesFetcher;
import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Today's sources: insta prices from the plugin's 60 s wiki /latest feed, chart from the wiki v2
 * timeseries through the existing TimeseriesFetcher (already coalesced and cached). 24h volume
 * is summed from the 24h (5 minute) series, which the page loads by default anyway.
 * Needed for DMM, which papi does not serve.
 */
public final class WikiMarketSource implements MarketDataSource {
    private final TimeseriesFetcher fetcher;
    private final Function<Integer, MarketQuote> liveQuotes;

    public WikiMarketSource(TimeseriesFetcher fetcher, Function<Integer, MarketQuote> liveQuotes) {
        this.fetcher = fetcher;
        this.liveQuotes = liveQuotes;
    }

    @Override
    public CompletableFuture<MarketQuote> quote(int itemId) {
        MarketQuote live = liveQuotes.apply(itemId);
        MarketQuote base = live == null ? MarketQuote.empty() : live;
        return fetcher.fetch(itemId, Timestep.FIVE_MINUTES)
            .thenApply(r -> base.withDailyVolume(sumVolume(r)))
            .exceptionally(e -> base);
    }

    @Override
    public CompletableFuture<TimeseriesResponse> series(int itemId, Timestep timestep) {
        return fetcher.fetch(itemId, timestep);
    }

    @Override
    public String attribution() {
        return "prices: OSRS Wiki";
    }

    static Long sumVolume(TimeseriesResponse response) {
        long total = 0;
        boolean any = false;
        for (TimeseriesPoint p : response.getData()) {
            if (p.getHighPriceVolume() != null) {
                total += p.getHighPriceVolume();
                any = true;
            }
            if (p.getLowPriceVolume() != null) {
                total += p.getLowPriceVolume();
                any = true;
            }
        }
        return any ? total : null;
    }
}
