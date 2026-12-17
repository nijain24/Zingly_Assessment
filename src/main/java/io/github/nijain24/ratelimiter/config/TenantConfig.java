package io.github.nijain24.ratelimiter.config;

import io.github.nijain24.ratelimiter.core.LimitPolicy;

import java.util.Set;

/** A fully resolved tenant: tier defaults merged with tenant overrides. */
public record TenantConfig(String tenantId, String tier, LimitPolicy policy, Set<String> apiKeys) {
}
