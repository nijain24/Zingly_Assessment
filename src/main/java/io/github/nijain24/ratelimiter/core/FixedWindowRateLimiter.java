package io.github.nijain24.ratelimiter.core;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Fixed-window counter: at most {@code limit} admissions per epoch-aligned window
 * ({@code [k * window, (k + 1) * window)}).
 *
 * <p><b>Concurrency:</b> the whole state (window start + count) lives in one immutable record
 * behind an {@link AtomicReference} and is advanced with a compare-and-set loop. Because the
 * window and the count change together atomically, there is no race where one thread resets the
 * window while another increments the old count. Rejections never write, so a tenant that is
 * already over its limit causes no CAS contention at all.
 */
public final class FixedWindowRateLimiter implements RateLimiter {

    private record Window(long startMillis, long count) {
    }

    private final LimitPolicy policy;
    private final long windowMillis;
    private final AtomicReference<Window> state = new AtomicReference<>(new Window(Long.MIN_VALUE, 0));

    public FixedWindowRateLimiter(LimitPolicy policy) {
        this.policy = policy;
        this.windowMillis = policy.windowMillis();
    }

    @Override
    public Decision tryAcquire(long nowMillis) {
        while (true) {
            Window current = state.get();
            Window effective = effectiveWindow(current, nowMillis);
            long resetAt = effective.startMillis() + windowMillis;

            if (effective.count() >= policy.limit()) {
                return new Decision(false, policy.limit(), 0, resetAt, Math.max(1, resetAt - nowMillis));
            }
            Window next = new Window(effective.startMillis(), effective.count() + 1);
            if (state.compareAndSet(current, next)) {
                return new Decision(true, policy.limit(), policy.limit() - next.count(), resetAt, 0);
            }
            // Lost the race to another thread for this tenant: re-read and try again.
        }
    }

    @Override
    public Usage usage(long nowMillis) {
        Window effective = effectiveWindow(state.get(), nowMillis);
        return new Usage(effective.count(), policy.limit() - effective.count(),
                effective.startMillis() + windowMillis);
    }

    @Override
    public LimitPolicy policy() {
        return policy;
    }

    /**
     * The window that applies at {@code nowMillis}. If the stored window is already newer than
     * "now" (wall clock stepped backwards), keep using the stored window rather than re-opening an
     * older one, which would hand out a second full quota.
     */
    private Window effectiveWindow(Window current, long nowMillis) {
        long windowStart = nowMillis - Math.floorMod(nowMillis, windowMillis);
        return current.startMillis() >= windowStart ? current : new Window(windowStart, 0);
    }
}
