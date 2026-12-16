package com.flippingutilities.itemview;

import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;

import java.util.concurrent.CompletableFuture;

/**
 * Prices for the item page. Futures complete on an HTTP or cache thread, never on the EDT;
 * each caller owns its future (cancelling it must not cancel a request another view shares).
 */
public interface MarketDataSource {
    CompletableFuture<MarketQuote> quote(int itemId);

    CompletableFuture<TimeseriesResponse> series(int itemId, Timestep timestep);

    /** Shown under the chart ("prices: osrs.cloud"). */
    String attribution();
}
