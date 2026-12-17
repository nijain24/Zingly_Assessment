package io.github.nijain24.ratelimiter.core;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Hammers single limiters from many threads and checks that the quota is never exceeded.
 *
 * <p>Each test releases all threads at once from a latch, to get as many CAS collisions as
 * possible. Without the CAS loop (with a plain read-then-write) these tests admit more than the
 * limit within a few runs.
 */
class RateLimiterConcurrencyTest {

    private static final int THREADS = 64;
    private static final int CALLS_PER_THREAD = 2_000;
    private static final long NOW = 1_700_000_040_000L;

    /** Time frozen: the only correct answer is "exactly limit admitted", for both algorithms. */
    @ParameterizedTest
    @EnumSource(Algorithm.class)
    void frozenTime_admitsExactlyTheLimit(Algorithm algorithm) throws Exception {
        long limit = 1_000;
        RateLimiter limiter = RateLimiter.create(new LimitPolicy(algorithm, limit, Duration.ofMinutes(1)), NOW);

        LongAdder allowed = new LongAdder();
        LongAdder rejected = new LongAdder();
        runConcurrently(() -> {
            for (int i = 0; i < CALLS_PER_THREAD; i++) {
                (limiter.tryAcquire(NOW).allowed() ? allowed : rejected).increment();
            }
        });

        assertThat(allowed.sum()).isEqualTo(limit);
        assertThat(rejected.sum()).isEqualTo((long) THREADS * CALLS_PER_THREAD - limit);
        assertThat(limiter.usage(NOW).remaining()).isZero();
    }

    /**
     * Time advancing while threads race, across many window boundaries. Each admitted request is
     * credited to the window its Decision reports (via resetAt), and no window may hold more than
     * the limit.
     */
    @RepeatedTest(5)
    void fixedWindow_advancingTime_neverExceedsLimitInAnyWindow() throws Exception {
        long limit = 50;
        long windowMillis = 100;
        RateLimiter limiter = new FixedWindowRateLimiter(
                new LimitPolicy(Algorithm.FIXED_WINDOW, limit, Duration.ofMillis(windowMillis)));
        AtomicLong clock = new AtomicLong(NOW);
        Map<Long, LongAdder> admittedPerWindow = new ConcurrentHashMap<>();

        runConcurrently(() -> {
            for (int i = 0; i < CALLS_PER_THREAD; i++) {
                long now = (i % 10 == 0) ? clock.incrementAndGet() : clock.get();
                Decision d = limiter.tryAcquire(now);
                if (d.allowed()) {
                    admittedPerWindow.computeIfAbsent(d.resetAtMillis(), k -> new LongAdder()).increment();
                }
            }
        });

        assertThat(admittedPerWindow).hasSizeGreaterThan(10);   // really did cross many boundaries
        admittedPerWindow.forEach((windowEnd, count) ->
                assertThat(count.sum()).as("window ending %d", windowEnd).isLessThanOrEqualTo(limit));
    }

    /**
     * Token bucket upper bound under advancing time: over [t0, t1] at most
     * capacity + rate * (t1 - t0) requests can be admitted.
     */
    @RepeatedTest(5)
    void tokenBucket_advancingTime_neverExceedsCapacityPlusRefill() throws Exception {
        long limit = 100;
        long windowMillis = 1_000;   // 0.1 token per ms
        AtomicLong clock = new AtomicLong(NOW);
        RateLimiter limiter = new TokenBucketRateLimiter(
                new LimitPolicy(Algorithm.TOKEN_BUCKET, limit, Duration.ofMillis(windowMillis)), NOW);
        LongAdder allowed = new LongAdder();

        runConcurrently(() -> {
            for (int i = 0; i < CALLS_PER_THREAD; i++) {
                long now = (i % 20 == 0) ? clock.incrementAndGet() : clock.get();
                if (limiter.tryAcquire(now).allowed()) allowed.increment();
            }
        });

        long elapsed = clock.get() - NOW;
        long upperBound = limit + (elapsed * limit) / windowMillis;
        assertThat(elapsed).isGreaterThan(windowMillis);   // refill was really exercised
        assertThat(allowed.sum()).isLessThanOrEqualTo(upperBound);
    }

    private static void runConcurrently(Runnable task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            CountDownLatch ready = new CountDownLatch(THREADS);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    task.run();
                    return null;
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> f : futures) f.get(30, TimeUnit.SECONDS);   // rethrows any worker failure
        } finally {
            pool.shutdownNow();
        }
    }
}
