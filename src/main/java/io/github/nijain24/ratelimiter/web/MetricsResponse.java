package io.github.nijain24.ratelimiter.web;

import io.github.nijain24.ratelimiter.core.Algorithm;
import io.github.nijain24.ratelimiter.service.TenantStats;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * @param unauthorizedRequests checks rejected because of an unknown tenant or a wrong key (not tied to any tenant)
 * @param tenants              per-tenant metrics, keyed by tenantId
 */
public record MetricsResponse(long unauthorizedRequests, Map<String, TenantMetrics> tenants) {

    /**
     * @param allowed      checks admitted since startup
     * @param rejected     checks rejected for being over quota since startup
     * @param currentUsage quota consumed in the current window or bucket
     * @param remaining    quota left right now
     */
    public record TenantMetrics(String tier, Algorithm algorithm, long limit, long windowSeconds,
                                long allowed, long rejected, long currentUsage, long remaining,
                                Instant resetAt) {
    }

    static MetricsResponse from(List<TenantStats> stats, long unauthorized) {
        Map<String, TenantMetrics> tenants = new LinkedHashMap<>();
        for (TenantStats s : stats) {
            tenants.put(s.tenantId(), new TenantMetrics(
                    s.tier(),
                    s.policy().algorithm(),
                    s.policy().limit(),
                    s.policy().window().toSeconds(),
                    s.allowed(),
                    s.rejected(),
                    s.usage().used(),
                    s.usage().remaining(),
                    Instant.ofEpochMilli(s.usage().resetAtMillis())));
        }
        return new MetricsResponse(unauthorized, tenants);
    }
}
