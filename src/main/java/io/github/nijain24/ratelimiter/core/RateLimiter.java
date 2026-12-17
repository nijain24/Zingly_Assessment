package io.github.nijain24.ratelimiter.core;

/**
 * A single quota bucket (one per tenant). Implementations must be thread-safe and must never
 * block: they are called on the request path of every {@code /check}.
 *
 * <p>The current time is passed in rather than read from a clock so that the algorithms are
 * pure functions of (state, now) and can be tested deterministically.
 */
public interface RateLimiter {

    /** Attempts to consume one unit of quota at {@code nowMillis} (epoch millis). */
    Decision tryAcquire(long nowMillis);

    /** Reports current usage without consuming quota. */
    Usage usage(long nowMillis);

    LimitPolicy policy();

    static RateLimiter create(LimitPolicy policy, long nowMillis) {
        return switch (policy.algorithm()) {
            case FIXED_WINDOW -> new FixedWindowRateLimiter(policy);
            case TOKEN_BUCKET -> new TokenBucketRateLimiter(policy, nowMillis);
        };
    }
}
