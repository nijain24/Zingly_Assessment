package io.github.nijain24.ratelimiter.core;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class FixedWindowRateLimiterTest {

    // A window boundary: 1_700_000_040_000 is an exact multiple of 60s.
    private static final long WINDOW_START = 1_700_000_040_000L;
    private final LimitPolicy policy = new LimitPolicy(Algorithm.FIXED_WINDOW, 3, Duration.ofSeconds(60));

    @Test
    void admitsExactlyLimitThenRejects() {
        var limiter = new FixedWindowRateLimiter(policy);
        long now = WINDOW_START + 1_000;

        assertThat(limiter.tryAcquire(now).remaining()).isEqualTo(2);
        assertThat(limiter.tryAcquire(now).remaining()).isEqualTo(1);
        assertThat(limiter.tryAcquire(now).remaining()).isEqualTo(0);

        Decision rejected = limiter.tryAcquire(now);
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.remaining()).isZero();
    }

    @Test
    void resetTimeIsTheEndOfTheAlignedWindow() {
        var limiter = new FixedWindowRateLimiter(policy);
        long now = WINDOW_START + 15_000;

        Decision allowed = limiter.tryAcquire(now);
        assertThat(allowed.resetAtMillis()).isEqualTo(WINDOW_START + 60_000);
        assertThat(allowed.retryAfterMillis()).isZero();

        limiter.tryAcquire(now);
        limiter.tryAcquire(now);
        Decision rejected = limiter.tryAcquire(now);
        assertThat(rejected.retryAfterMillis()).isEqualTo(45_000);
    }

    @Test
    void quotaIsRestoredAtTheBoundaryAndNotBefore() {
        var limiter = new FixedWindowRateLimiter(policy);
        for (int i = 0; i < 3; i++) limiter.tryAcquire(WINDOW_START);

        assertThat(limiter.tryAcquire(WINDOW_START + 59_999).allowed()).isFalse();
        assertThat(limiter.tryAcquire(WINDOW_START + 60_000).allowed()).isTrue();
    }

    @Test
    void wallClockSteppingBackwardsDoesNotReopenAnOldWindow() {
        var limiter = new FixedWindowRateLimiter(policy);
        long nextWindow = WINDOW_START + 60_000;
        for (int i = 0; i < 3; i++) limiter.tryAcquire(nextWindow);

        // NTP pulls the clock back into the previous window: must not get another 3.
        assertThat(limiter.tryAcquire(WINDOW_START + 59_000).allowed()).isFalse();
    }

    @Test
    void usageDoesNotConsumeQuota() {
        var limiter = new FixedWindowRateLimiter(policy);
        limiter.tryAcquire(WINDOW_START);

        for (int i = 0; i < 10; i++) limiter.usage(WINDOW_START);

        Usage usage = limiter.usage(WINDOW_START);
        assertThat(usage.used()).isEqualTo(1);
        assertThat(usage.remaining()).isEqualTo(2);
        assertThat(limiter.usage(WINDOW_START + 60_000).used()).isZero();
    }
}
