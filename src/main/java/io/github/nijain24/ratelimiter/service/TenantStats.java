package io.github.nijain24.ratelimiter.service;

import io.github.nijain24.ratelimiter.core.LimitPolicy;
import io.github.nijain24.ratelimiter.core.Usage;

/**
 * Point-in-time metrics for one tenant.
 *
 * @param allowed  admitted checks since startup (kept across config reloads)
 * @param rejected rejected checks since startup (kept across config reloads)
 * @param usage    quota consumed in the current window / bucket
 */
public record TenantStats(String tenantId, String tier, LimitPolicy policy,
                          long allowed, long rejected, Usage usage) {
}
