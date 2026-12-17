package io.github.nijain24.ratelimiter.core;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Token bucket: capacity {@code limit} tokens, refilled continuously at {@code limit / window}.
 * Each admitted request consumes one token. The bucket starts full.
 *
 * <p><b>Exact integer arithmetic.</b> Instead of fractional tokens (doubles drift, so that
 * 0.9999999 tokens could wrongly reject), the bucket is measured in <em>units</em> where
 * one token = {@code windowMillis} units. Each elapsed millisecond then adds exactly
 * {@code limit} units, and every quantity is an exact {@code long}. {@link LimitPolicy} bounds
 * {@code limit} and {@code window} so that {@code limit * windowMillis} cannot overflow.
 *
 * <p><b>Concurrency:</b> same pattern as {@link FixedWindowRateLimiter}: an immutable state
 * record behind an {@link AtomicReference}, advanced with CAS. The refill is computed on read
 * as a pure function of (state, now), so a rejection needs no write.
 */
public final class TokenBucketRateLimiter implements RateLimiter {

    private record Bucket(long units, long lastRefillMillis) {
    }

    private final LimitPolicy policy;
    private final long unitsPerToken;   // == windowMillis
    private final long capacityUnits;   // == limit * windowMillis
    private final long refillPerMilli;  // == limit
    private final AtomicReference<Bucket> state;

    public TokenBucketRateLimiter(LimitPolicy policy, long nowMillis) {
        this.policy = policy;
        this.unitsPerToken = policy.windowMillis();
        this.refillPerMilli = policy.limit();
        this.capacityUnits = Math.multiplyExact(policy.limit(), unitsPerToken);
        this.state = new AtomicReference<>(new Bucket(capacityUnits, nowMillis));
    }

    @Override
    public Decision tryAcquire(long nowMillis) {
        while (true) {
            Bucket current = state.get();
            Bucket refilled = refill(current, nowMillis);

            if (refilled.units() < unitsPerToken) {
                long retryAfter = ceilDiv(unitsPerToken - refilled.units(), refillPerMilli);
                return new Decision(false, policy.limit(), 0, fullAt(refilled), Math.max(1, retryAfter));
            }
            Bucket next = new Bucket(refilled.units() - unitsPerToken, refilled.lastRefillMillis());
            if (state.compareAndSet(current, next)) {
                return new Decision(true, policy.limit(), next.units() / unitsPerToken, fullAt(next), 0);
            }
        }
    }

    @Override
    public Usage usage(long nowMillis) {
        Bucket refilled = refill(state.get(), nowMillis);
        long remaining = refilled.units() / unitsPerToken;
        return new Usage(policy.limit() - remaining, remaining, fullAt(refilled));
    }

    @Override
    public LimitPolicy policy() {
        return policy;
    }

    /**
     * Adds the units earned since the last refill. Time never moves backwards for the bucket: if
     * the wall clock steps back we simply add nothing until it catches up.
     */
    private Bucket refill(Bucket bucket, long nowMillis) {
        long elapsed = nowMillis - bucket.lastRefillMillis();
        if (elapsed <= 0) {
            return bucket;
        }
        // After a full window the bucket is full regardless; capping here also prevents overflow.
        long units = elapsed >= unitsPerToken
                ? capacityUnits
                : Math.min(capacityUnits, bucket.units() + elapsed * refillPerMilli);
        return new Bucket(units, nowMillis);
    }

    private long fullAt(Bucket bucket) {
        return bucket.lastRefillMillis() + ceilDiv(capacityUnits - bucket.units(), refillPerMilli);
    }

    private static long ceilDiv(long a, long b) {
        return -Math.floorDiv(-a, b);
    }
}
