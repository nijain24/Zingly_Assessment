package io.github.nijain24.ratelimiter.core;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class TokenBucketRateLimiterTest {

    private static final long T0 = 1_700_000_000_000L;
    // 60 per minute = 1 token per second.
    private final LimitPolicy policy = new LimitPolicy(Algorithm.TOKEN_BUCKET, 60, Duration.ofSeconds(60));

    @Test
    void startsFullAndAllowsABurstUpToCapacity() {
        var bucket = new TokenBucketRateLimiter(policy, T0);
        for (int i = 0; i < 60; i++) {
            assertThat(bucket.tryAcquire(T0).allowed()).as("request %d", i).isTrue();
        }
        Decision rejected = bucket.tryAcquire(T0);
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfterMillis()).isEqualTo(1_000);
        assertThat(rejected.resetAtMillis()).isEqualTo(T0 + 60_000);
    }

    @Test
    void refillsContinuouslyAtLimitPerWindow() {
        var bucket = drained();

        assertThat(bucket.tryAcquire(T0 + 999).allowed()).isFalse();
        assertThat(bucket.tryAcquire(T0 + 1_000).allowed()).isTrue();   // exactly 1 token earned
        assertThat(bucket.tryAcquire(T0 + 1_000).allowed()).isFalse();
        assertThat(bucket.usage(T0 + 10_000).remaining()).isEqualTo(9);   // 9 more seconds, 9 more tokens
    }

    @Test
    void fractionalRefillIsExactWithoutFloatingPointDrift() {
        // 7 per 3s: one token every 428.57ms. Doubles would accumulate error; integer units do not.
        var odd = new LimitPolicy(Algorithm.TOKEN_BUCKET, 7, Duration.ofSeconds(3));
        var bucket = new TokenBucketRateLimiter(odd, T0);
        for (int i = 0; i < 7; i++) bucket.tryAcquire(T0);

        // Over exactly 3s, advanced 1ms at a time, exactly 7 tokens must be earned, no more, no less.
        int admitted = 0;
        for (long t = T0 + 1; t <= T0 + 3_000; t++) {
            if (bucket.tryAcquire(t).allowed()) admitted++;
        }
        assertThat(admitted).isEqualTo(7);
    }

    @Test
    void neverRefillsBeyondCapacityAfterLongIdle() {
        var bucket = drained();
        Usage usage = bucket.usage(T0 + Duration.ofDays(3).toMillis());
        assertThat(usage.remaining()).isEqualTo(60);
        assertThat(usage.used()).isZero();
    }

    @Test
    void wallClockSteppingBackwardsAddsNoTokens() {
        var bucket = drained();
        assertThat(bucket.tryAcquire(T0 - 30_000).allowed()).isFalse();
        // And time spent "in the past" is not credited when the clock recovers.
        assertThat(bucket.tryAcquire(T0 + 999).allowed()).isFalse();
        assertThat(bucket.tryAcquire(T0 + 1_000).allowed()).isTrue();
    }

    @Test
    void handlesLargestAllowedPolicyWithoutOverflow() {
        var huge = new LimitPolicy(Algorithm.TOKEN_BUCKET, LimitPolicy.MAX_LIMIT, LimitPolicy.MAX_WINDOW);
        var bucket = new TokenBucketRateLimiter(huge, T0);
        Decision d = bucket.tryAcquire(T0);
        assertThat(d.allowed()).isTrue();
        assertThat(d.remaining()).isEqualTo(LimitPolicy.MAX_LIMIT - 1);
        assertThat(bucket.usage(T0 + LimitPolicy.MAX_WINDOW.toMillis() - 1).remaining()).isEqualTo(LimitPolicy.MAX_LIMIT);
    }

    private TokenBucketRateLimiter drained() {
        var bucket = new TokenBucketRateLimiter(policy, T0);
        for (int i = 0; i < 60; i++) bucket.tryAcquire(T0);
        assertThat(bucket.tryAcquire(T0).allowed()).isFalse();
        return bucket;
    }
}
