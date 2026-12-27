package org.scholarflow.statistics.application;

import java.time.Duration;
import java.util.Comparator;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Small process-local cache whose entries are scoped to a public-data version. */
final class VersionedResultCache<K, V> {
    private final long ttlNanos;
    private final int maximumEntries;
    private final LongSupplier ticker;
    private final ConcurrentHashMap<CacheKey<K>, Entry<V>> entries = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<CacheKey<K>, CompletableFuture<V>> computations =
            new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();

    VersionedResultCache(Duration ttl, int maximumEntries) {
        this(ttl, maximumEntries, System::nanoTime);
    }

    VersionedResultCache(Duration ttl, int maximumEntries, LongSupplier ticker) {
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isZero() || ttl.isNegative())
            throw new IllegalArgumentException("ttl must be positive");
        if (maximumEntries < 1)
            throw new IllegalArgumentException("maximumEntries must be positive");
        this.ttlNanos = ttl.toNanos();
        this.maximumEntries = maximumEntries;
        this.ticker = Objects.requireNonNull(ticker, "ticker");
    }

    V get(long version, K query, Supplier<V> calculation) {
        if (version < 1) throw new IllegalArgumentException("version must be positive");
        CacheKey<K> key = new CacheKey<>(version, Objects.requireNonNull(query, "query"));
        Objects.requireNonNull(calculation, "calculation");
        Entry<V> cached = entries.get(key);
        long now = ticker.getAsLong();
        if (cached != null && !cached.expiredAt(now)) return cached.value();
        if (cached != null) entries.remove(key, cached);

        CompletableFuture<V> created = new CompletableFuture<>();
        CompletableFuture<V> active = computations.putIfAbsent(key, created);
        if (active != null) return await(active);
        try {
            V value = Objects.requireNonNull(calculation.get(), "calculation returned null");
            entries.put(
                    key,
                    new Entry<>(value, ticker.getAsLong() + ttlNanos, sequence.incrementAndGet()));
            evictIfNeeded();
            created.complete(value);
            return value;
        } catch (RuntimeException | Error error) {
            created.completeExceptionally(error);
            throw error;
        } finally {
            computations.remove(key, created);
        }
    }

    private void evictIfNeeded() {
        if (entries.size() <= maximumEntries) return;
        entries.entrySet().stream()
                .min(Comparator.comparingLong(entry -> entry.getValue().sequence()))
                .ifPresent(entry -> entries.remove(entry.getKey(), entry.getValue()));
    }

    private static <V> V await(CompletableFuture<V> active) {
        try {
            return active.join();
        } catch (CompletionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error fatal) throw fatal;
            throw error;
        }
    }

    private record CacheKey<K>(long version, K query) {}

    private record Entry<V>(V value, long expiresAt, long sequence) {
        boolean expiredAt(long now) {
            return now - expiresAt >= 0;
        }
    }
}
