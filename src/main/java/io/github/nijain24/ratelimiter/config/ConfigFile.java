package io.github.nijain24.ratelimiter.config;

import io.github.nijain24.ratelimiter.core.Algorithm;

import java.util.List;
import java.util.Map;

/**
 * Raw shape of {@code rate-limits.yaml}, exactly as written by an operator. Everything is
 * nullable here; {@link ConfigParser} validates it and resolves it into a {@link RateLimitConfig}.
 */
record ConfigFile(Map<String, TierSpec> tiers, List<TenantSpec> tenants) {

    /** Defaults for a tier. A tier may leave {@code limit} out (e.g. ENTERPRISE) and force each tenant to set it. */
    record TierSpec(Algorithm algorithm, Long limit, Long windowSeconds) {
    }

    /** A tenant inherits everything from its tier and may override algorithm, limit and window. */
    record TenantSpec(String tenantId, String tier, List<String> apiKeys,
                      Algorithm algorithm, Long limit, Long windowSeconds) {
    }
}
