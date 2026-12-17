package io.github.nijain24.ratelimiter.core;

/**
 * Read-only view of a limiter's state at a point in time; taking it consumes no quota.
 *
 * @param used          quota consumed and not yet restored
 * @param remaining     requests that could be admitted right now
 * @param resetAtMillis epoch millis at which the quota is fully restored
 */
public record Usage(long used, long remaining, long resetAtMillis) {
}
