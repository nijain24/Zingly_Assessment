package io.github.nijain24.ratelimiter.core;

import java.time.Duration;
import java.util.Objects;

/**
 * An immutable description of a quota: at most {@code limit} requests per {@code window},
 * enforced with {@code algorithm}.
 *
 * <p>Value semantics matter: on config hot-reload a tenant's limiter is only rebuilt (and its
 * state lost) when its policy is no longer {@code equals} to the previous one.
 */
public record LimitPolicy(Algorithm algorithm, long limit, Duration window) {

    /** Upper bound that keeps token-bucket arithmetic ({@code limit * windowMillis}) inside a long. */
    public static final long MAX_LIMIT = 1_000_000_000L;
    public static final Duration MAX_WINDOW = Duration.ofDays(1);

    public LimitPolicy {
        Objects.requireNonNull(algorithm, "algorithm");
        Objects.requireNonNull(window, "window");
        if (limit <= 0 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be in [1, " + MAX_LIMIT + "], was " + limit);
        }
        if (window.toMillis() <= 0 || window.compareTo(MAX_WINDOW) > 0) {
            throw new IllegalArgumentException("window must be between 1ms and 1 day, was " + window);
        }
    }

    public long windowMillis() {
        return window.toMillis();
    }
}
