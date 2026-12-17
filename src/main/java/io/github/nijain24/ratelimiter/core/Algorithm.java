package io.github.nijain24.ratelimiter.core;

/** The limiting algorithms a tenant can be configured with. */
public enum Algorithm {
    /** Counter that resets at fixed, epoch-aligned window boundaries. */
    FIXED_WINDOW,
    /** Bucket of {@code limit} tokens refilled continuously at {@code limit / window}. */
    TOKEN_BUCKET
}
