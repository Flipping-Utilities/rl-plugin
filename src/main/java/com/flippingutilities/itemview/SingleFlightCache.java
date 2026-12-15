package com.flippingutilities.itemview;

import com.flippingutilities.model.LruLinkedHashMap;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * TTL cache with request coalescing: concurrent callers for one key share one load; each
 * caller gets its own dependent future, so cancelling one view never cancels the shared load.
 * Failures are not cached (the next call retries). Same pattern as TimeseriesFetcher, made generic.
 */
public final class SingleFlightCache<K, V> {
    private final Object lock = new Object();
    private final Map<K, Entry<V>> values;
    private final Map<K, CompletableFuture<V>> pending = new HashMap<>();
    private final Clock clock;
    /** (value, fetchedAt) -> expiresAt */
    private final BiFunction<V, Instant, Instant> expiry;

    final AtomicInteger loads = new AtomicInteger();
    final AtomicInteger hits = new AtomicInteger();
    final AtomicInteger coalesced = new AtomicInteger();

    public SingleFlightCache(int maxEntries, Clock clock, BiFunction<V, Instant, Instant> expiry) {
        this.values = new LruLinkedHashMap<>(maxEntries);
        this.clock = clock;
        this.expiry = expiry;
    }

    public CompletableFuture<V> get(K key, Supplier<CompletableFuture<V>> loader) {
        CompletableFuture<V> shared;
        synchronized (lock) {
            Entry<V> entry = values.get(key);
            if (entry != null && clock.instant().isBefore(entry.expiresAt)) {
                hits.incrementAndGet();
                return CompletableFuture.completedFuture(entry.value);
            }
            shared = pending.get(key);
            if (shared != null) {
                coalesced.incrementAndGet();
                return shared.thenApply(v -> v);
            }
            shared = new CompletableFuture<>();
            pending.put(key, shared);
        }
        loads.incrementAndGet();
        CompletableFuture<V> caller = shared.thenApply(v -> v);
        CompletableFuture<V> load;
        try {
            load = loader.get();
        } catch (RuntimeException e) {
            load = new CompletableFuture<>();
            load.completeExceptionally(e);
        }
        CompletableFuture<V> target = shared;
        load.whenComplete((value, failure) -> {
            synchronized (lock) {
                pending.remove(key);
                if (failure == null) {
                    Instant now = clock.instant();
                    values.put(key, new Entry<>(value, expiry.apply(value, now)));
                }
            }
            // complete outside the lock: callbacks may re-enter get()
            if (failure == null) {
                target.complete(value);
            } else {
                target.completeExceptionally(failure);
            }
        });
        return caller;
    }

    /** Last value even if expired (for stale-while-error display); null if never loaded. */
    public V peek(K key) {
        synchronized (lock) {
            Entry<V> entry = values.get(key);
            return entry == null ? null : entry.value;
        }
    }

    private static final class Entry<V> {
        final V value;
        final Instant expiresAt;

        Entry(V value, Instant expiresAt) {
            this.value = value;
            this.expiresAt = expiresAt;
        }
    }
}
