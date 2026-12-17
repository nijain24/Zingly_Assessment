package io.github.nijain24.ratelimiter.core;

/**
 * Outcome of a single {@link RateLimiter#tryAcquire} call.
 *
 * @param allowed          whether the request was admitted (and therefore consumed quota)
 * @param limit            the configured quota for the window
 * @param remaining        requests that could still be admitted right now, after this one
 * @param resetAtMillis    epoch millis at which the quota is fully restored
 * @param retryAfterMillis when rejected, how long until at least one request would be admitted; 0 when allowed
 */
public record Decision(boolean allowed, long limit, long remaining, long resetAtMillis, long retryAfterMillis) {
}
