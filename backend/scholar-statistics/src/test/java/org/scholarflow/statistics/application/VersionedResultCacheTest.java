package org.scholarflow.statistics.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class VersionedResultCacheTest {
    @Test
    void separatesVersionsAndQueriesAndExpiresEntries() {
        AtomicLong ticker = new AtomicLong();
        VersionedResultCache<String, String> cache =
                new VersionedResultCache<>(Duration.ofNanos(10), 4, ticker::get);
        AtomicInteger calculations = new AtomicInteger();

        assertThat(cache.get(1, "same", () -> "first-" + calculations.incrementAndGet()))
                .isEqualTo("first-1");
        assertThat(cache.get(1, "same", () -> "unexpected")).isEqualTo("first-1");
        assertThat(cache.get(2, "same", () -> "second-" + calculations.incrementAndGet()))
                .isEqualTo("second-2");
        assertThat(cache.get(2, "other", () -> "third-" + calculations.incrementAndGet()))
                .isEqualTo("third-3");

        ticker.set(10);
        assertThat(cache.get(1, "same", () -> "expired-" + calculations.incrementAndGet()))
                .isEqualTo("expired-4");
        assertThat(calculations).hasValue(4);
    }

    @Test
    void doesNotCacheFailuresAndBoundsEntryCount() {
        VersionedResultCache<Integer, Integer> cache =
                new VersionedResultCache<>(Duration.ofMinutes(1), 1);
        AtomicInteger calculations = new AtomicInteger();

        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                cache.get(
                                        1,
                                        1,
                                        () -> {
                                            calculations.incrementAndGet();
                                            throw new IllegalArgumentException("unavailable");
                                        }));
        assertThat(cache.get(1, 1, calculations::incrementAndGet)).isEqualTo(2);
        assertThat(cache.get(1, 2, calculations::incrementAndGet)).isEqualTo(3);
        assertThat(cache.get(1, 1, calculations::incrementAndGet)).isEqualTo(4);
    }

    @Test
    void concurrentRequestsForOneVersionAndQueryShareOneCalculation() throws Exception {
        VersionedResultCache<String, String> cache =
                new VersionedResultCache<>(Duration.ofMinutes(1), 4);
        AtomicInteger calculations = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<String> first =
                    executor.submit(
                            () ->
                                    cache.get(
                                            1,
                                            "query",
                                            () -> {
                                                calculations.incrementAndGet();
                                                started.countDown();
                                                await(release);
                                                return "result";
                                            }));
            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
            Future<String> second =
                    executor.submit(
                            () ->
                                    cache.get(
                                            1,
                                            "query",
                                            () -> {
                                                calculations.incrementAndGet();
                                                return "duplicate";
                                            }));
            release.countDown();

            assertThat(first.get(1, TimeUnit.SECONDS)).isEqualTo("result");
            assertThat(second.get(1, TimeUnit.SECONDS)).isEqualTo("result");
            assertThat(calculations).hasValue(1);
        }
    }

    @Test
    void rechecksCacheWhenAnotherCalculationFinishesBetweenMissAndFlightRegistration()
            throws Exception {
        AtomicInteger calculations = new AtomicInteger();
        AtomicInteger misses = new AtomicInteger();
        CountDownLatch firstMiss = new CountDownLatch(1);
        CountDownLatch releaseFirstMiss = new CountDownLatch(1);
        VersionedResultCache<String, String> cache =
                new VersionedResultCache<>(
                        Duration.ofMinutes(1),
                        4,
                        System::nanoTime,
                        () -> {
                            if (misses.getAndIncrement() == 0) {
                                firstMiss.countDown();
                                await(releaseFirstMiss);
                            }
                        });

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<String> delayed =
                    executor.submit(
                            () ->
                                    cache.get(
                                            1,
                                            "query",
                                            () -> "duplicate-" + calculations.incrementAndGet()));
            assertThat(firstMiss.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(cache.get(1, "query", () -> "first-" + calculations.incrementAndGet()))
                    .isEqualTo("first-1");

            releaseFirstMiss.countDown();
            assertThat(delayed.get(1, TimeUnit.SECONDS)).isEqualTo("first-1");
            assertThat(calculations).hasValue(1);
        }
    }

    @Test
    void concurrentDistinctWritesNeverLeaveTheCacheOverItsEntryLimit() throws Exception {
        int writers = 12;
        int maximumEntries = 2;
        VersionedResultCache<Integer, Integer> cache =
                new VersionedResultCache<>(Duration.ofMinutes(1), maximumEntries);
        CountDownLatch calculationsReady = new CountDownLatch(writers);
        CountDownLatch releaseCalculations = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(writers)) {
            @SuppressWarnings("unchecked")
            Future<Integer>[] results = new Future[writers];
            for (int key = 0; key < writers; key++) {
                int currentKey = key;
                results[key] =
                        executor.submit(
                                () ->
                                        cache.get(
                                                1,
                                                currentKey,
                                                () -> {
                                                    calculationsReady.countDown();
                                                    await(releaseCalculations);
                                                    return currentKey;
                                                }));
            }
            assertThat(calculationsReady.await(1, TimeUnit.SECONDS)).isTrue();
            releaseCalculations.countDown();
            for (int key = 0; key < writers; key++)
                assertThat(results[key].get(1, TimeUnit.SECONDS)).isEqualTo(key);
            assertThat(cache.size()).isLessThanOrEqualTo(maximumEntries);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(1, TimeUnit.SECONDS)) throw new IllegalStateException("timed out");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", error);
        }
    }
}
