package io.github.nijain24.ratelimiter.service;

import io.github.nijain24.ratelimiter.config.ConfigStore;
import io.github.nijain24.ratelimiter.config.RateLimitConfig;
import io.github.nijain24.ratelimiter.config.TenantConfig;
import io.github.nijain24.ratelimiter.core.Decision;
import io.github.nijain24.ratelimiter.core.LimitPolicy;
import io.github.nijain24.ratelimiter.core.RateLimiter;
import io.github.nijain24.ratelimiter.core.Usage;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Authenticates the caller, finds the tenant's limiter and records the outcome.
 *
 * <p><b>Concurrency model (no global lock anywhere on the request path):</b>
 * <ol>
 *   <li>Config: one volatile read of an immutable snapshot ({@link ConfigStore#current()}).</li>
 *   <li>Limiter lookup: {@link ConcurrentHashMap#get}, which never locks. A limiter is created
 *       once per tenant through {@code computeIfAbsent}, which locks one hash bin, once.</li>
 *   <li>Admission: a lock-free CAS on that tenant's own state, so tenants never contend with each other.</li>
 *   <li>Counters: {@link LongAdder}s, which spread increments across cells under contention.</li>
 * </ol>
 * No I/O happens on this path; config file I/O runs on the scheduler thread.
 */
@Service
public class RateLimiterService {

    private final ConfigStore configStore;
    private final Clock clock;
    private final ConcurrentMap<String, RateLimiter> limiters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counters> counters = new ConcurrentHashMap<>();
    private final LongAdder unauthorized = new LongAdder();

    public RateLimiterService(ConfigStore configStore, Clock clock) {
        this.configStore = configStore;
        this.clock = clock;
        configStore.onReload(this::applyReload);
    }

    public CheckResult check(String tenantId, String apiKey) {
        TenantConfig tenant = configStore.current().authenticate(tenantId, apiKey).orElse(null);
        if (tenant == null) {
            unauthorized.increment();
            throw new UnauthorizedTenantException();
        }
        long now = clock.millis();
        Decision decision = limiterFor(tenant, now).tryAcquire(now);
        countersFor(tenant.tenantId()).record(decision.allowed());
        return new CheckResult(tenant.tenantId(), decision);
    }

    /** Metrics for every currently configured tenant, sorted by tenantId. */
    public List<TenantStats> stats() {
        long now = clock.millis();
        return configStore.current().tenants().values().stream()
                .sorted(Comparator.comparing(TenantConfig::tenantId))
                .map(t -> statsFor(t, now))
                .toList();
    }

    public long unauthorizedCount() {
        return unauthorized.sum();
    }

    private TenantStats statsFor(TenantConfig tenant, long now) {
        LimitPolicy policy = tenant.policy();
        RateLimiter limiter = limiters.get(tenant.tenantId());
        // A tenant that has not called yet has a full quota; report it without creating a limiter.
        Usage usage = limiter != null
                ? limiter.usage(now)
                : RateLimiter.create(policy, now).usage(now);
        Counters c = counters.get(tenant.tenantId());
        return new TenantStats(tenant.tenantId(), tenant.tier(), policy,
                c == null ? 0 : c.allowed.sum(), c == null ? 0 : c.rejected.sum(), usage);
    }

    private RateLimiter limiterFor(TenantConfig tenant, long now) {
        RateLimiter limiter = limiters.get(tenant.tenantId());
        if (limiter != null) {
            return limiter;
        }
        // Read the policy from the *latest* snapshot inside the lambda. A request still holding the
        // previous snapshot must not create a limiter with a stale policy after a reload; and any
        // limiter created before the swap is corrected by applyReload, which runs after it.
        return limiters.computeIfAbsent(tenant.tenantId(), id -> {
            TenantConfig latest = configStore.current().tenants().getOrDefault(id, tenant);
            return RateLimiter.create(latest.policy(), now);
        });
    }

    private Counters countersFor(String tenantId) {
        Counters c = counters.get(tenantId);
        return c != null ? c : counters.computeIfAbsent(tenantId, id -> new Counters());
    }

    /**
     * After a reload: drop state for removed tenants, and rebuild a limiter only if that tenant's
     * policy actually changed. Tenants whose policy is unchanged keep their in-flight window or
     * bucket, so a reload does not hand everyone a fresh quota.
     */
    private void applyReload(RateLimitConfig config) {
        long now = clock.millis();
        limiters.keySet().retainAll(config.tenants().keySet());
        counters.keySet().retainAll(config.tenants().keySet());
        config.tenants().values().forEach(tenant ->
                limiters.computeIfPresent(tenant.tenantId(), (id, existing) ->
                        existing.policy().equals(tenant.policy()) ? existing : RateLimiter.create(tenant.policy(), now)));
    }

    private static final class Counters {
        final LongAdder allowed = new LongAdder();
        final LongAdder rejected = new LongAdder();

        void record(boolean wasAllowed) {
            (wasAllowed ? allowed : rejected).increment();
        }
    }
}
