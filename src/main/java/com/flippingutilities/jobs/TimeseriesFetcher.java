package com.flippingutilities.jobs;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.model.CachedTimeseries;
import com.flippingutilities.model.LruLinkedHashMap;
import com.flippingutilities.model.TimeseriesCacheKey;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.itemview.HttpStatusException;
import com.flippingutilities.utilities.HttpHeaders;
import com.flippingutilities.utilities.WikiDataSource;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.concurrent.CompletableFuture;

@Slf4j
@Singleton
public class TimeseriesFetcher {
    // v2 replaced the granularity ("timestep") parameter with required lookback periods;
    // the point spacing is decided by the API and reported in the response. The URL depends on
    // the market of the current world (see WikiDataSource).
    private static final String QUERY_PARAM_LOOKBACK = "lookback";
    private static final String QUERY_PARAM_ID = "id";
    private static final int MAX_CACHE_SIZE = 40;

    private final OkHttpClient httpClient;
    private final FlippingPlugin plugin;
    // Cache lookup and request registration must be atomic: multiple UI consumers can
    // request the same graph before its first response reaches the cache.
    private final Object requestLock = new Object();
    private final Map<TimeseriesCacheKey, CachedTimeseries> cache = new LruLinkedHashMap<>(MAX_CACHE_SIZE);
    private final Map<TimeseriesCacheKey, CompletableFuture<TimeseriesResponse>> pending = new HashMap<>();
    // Error answers of the server are remembered for HttpStatusException.FAILURE_TTL (a 429 for its Retry-After, every
    // key): during an outage each chart costs one request per window, not one per view. A request that got no answer
    // (offline, timeout) is not: the charts' Retry buttons must ask again once the connection is back.
    private final Map<TimeseriesCacheKey, Failure> failures = new LruLinkedHashMap<>(MAX_CACHE_SIZE);
    private Failure rateLimited;
    private final Clock clock;

    @Inject
    public TimeseriesFetcher(OkHttpClient httpClient, FlippingPlugin plugin) {
        this(httpClient, plugin, Clock.systemUTC());
    }

    TimeseriesFetcher(OkHttpClient httpClient, FlippingPlugin plugin, Clock clock) {
        this.httpClient = httpClient;
        this.plugin = plugin;
        this.clock = clock;
    }

    private static final class Failure {
        final Throwable error;
        final Instant until;

        Failure(Throwable error, Instant until) {
            this.error = error;
            this.until = until;
        }
    }

    /** Compatibility entry point for callers that only need successful responses. */
    public void fetch(int itemId, Timestep timestep, Consumer<TimeseriesResponse> callback) {
        Objects.requireNonNull(callback, "callback");
        fetch(itemId, timestep).thenAccept(response -> notifyCallback(callback, response));
    }

    /**
     * Share one HTTP request per item and timestep, completing every caller on
     * success or failure. Each caller owns its future: cancelling one consumer
     * does not cancel the shared request or prevent another view from receiving it.
     * Completions can run on the calling thread (cache hit) or HTTP dispatcher.
     */
    public CompletableFuture<TimeseriesResponse> fetch(int itemId, Timestep timestep) {
        Objects.requireNonNull(timestep, "timestep");
        WikiDataSource source = plugin == null ? WikiDataSource.REGULAR : plugin.getCurrentWikiDataSource();
        TimeseriesCacheKey cacheKey = new TimeseriesCacheKey(itemId, timestep, source);
        CompletableFuture<TimeseriesResponse> shared;
        synchronized (requestLock) {
            CachedTimeseries cachedData = cache.get(cacheKey);
            if (cachedData != null && !cachedData.isStale()) {
                return CompletableFuture.completedFuture(cachedData.getResponse());
            }
            shared = pending.get(cacheKey);
            if (shared != null) {
                return shared.thenApply(response -> response);
            }
            Instant now = clock.instant();
            Failure failed = rateLimited != null && now.isBefore(rateLimited.until) ? rateLimited : failures.get(cacheKey);
            if (failed != null && now.isBefore(failed.until)) {
                CompletableFuture<TimeseriesResponse> f = new CompletableFuture<>();
                f.completeExceptionally(failed.error);
                return f;
            }
            shared = new CompletableFuture<>();
            pending.put(cacheKey, shared);
        }
        CompletableFuture<TimeseriesResponse> caller = shared.thenApply(response -> response);

        try {
            HttpUrl url = HttpUrl
                    .parse(source.getTimeseriesUrl())
                    .newBuilder()
                    .addQueryParameter(QUERY_PARAM_LOOKBACK, timestep.getApiValue())
                    .addQueryParameter(QUERY_PARAM_ID, String.valueOf(itemId))
                    .build();

            Request request = new Request.Builder()
                    .header(HttpHeaders.USER_AGENT_HEADER, HttpHeaders.userAgent())
                    .url(url)
                    .build();

            httpClient.newCall(request).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    fail(cacheKey, itemId, e, false);
                }

                @Override
                public void onResponse(Call call, Response response) {
                    TimeseriesResponse result;
                    try (ResponseBody body = response.body()) {
                        if (!response.isSuccessful()) {
                            throw new HttpStatusException("HTTP " + response.code(), response.code(),
                                response.header("Retry-After"));
                        }
                        if (body == null) {
                            throw new IOException("Response has no body");
                        }
                        result = plugin.gson.fromJson(body.string(), TimeseriesResponse.class);
                        if (result == null || result.getData() == null || result.getData().contains(null)) {
                            throw new IOException("Response has no valid price history list");
                        }
                    } catch (IOException | RuntimeException e) {
                        fail(cacheKey, itemId, e, true);
                        return;
                    }

                    CompletableFuture<TimeseriesResponse> completion;
                    synchronized (requestLock) {
                        cache.put(cacheKey, new CachedTimeseries(result, Instant.now(), timestep));
                        failures.remove(cacheKey);
                        completion = pending.remove(cacheKey);
                    }
                    // Never run callers while holding the cache/request lock. A callback
                    // can re-enter fetch or fail without blocking the other subscribers.
                    completion.complete(result);
                }
            });
        } catch (RuntimeException e) {
            // Enqueue can fail synchronously, for example after dispatcher shutdown.
            fail(cacheKey, itemId, e, false);
        }
        return caller;
    }

    /** @param answered the server answered (an error status or an unreadable body): remembered for a while */
    private void fail(TimeseriesCacheKey cacheKey, int itemId, Exception error, boolean answered) {
        CompletableFuture<TimeseriesResponse> completion;
        synchronized (requestLock) {
            completion = pending.remove(cacheKey);
            Instant now = clock.instant();
            HttpStatusException limit = HttpStatusException.rateLimit(error);
            if (limit != null) {
                rateLimited = new Failure(error, now.plus(limit.rateLimitWait()));
            } else if (answered) {
                failures.put(cacheKey, new Failure(error, now.plus(HttpStatusException.FAILURE_TTL)));
            }
        }
        log.warn("[TimeseriesFetcher] Request failed for item {}: {}", itemId, error.getMessage());
        if (completion != null) {
            completion.completeExceptionally(error);
        }
    }

    private void notifyCallback(Consumer<TimeseriesResponse> callback, TimeseriesResponse response) {
        try {
            callback.accept(response);
        } catch (RuntimeException e) {
            log.warn("[TimeseriesFetcher] Price history callback failed", e);
        }
    }
}
