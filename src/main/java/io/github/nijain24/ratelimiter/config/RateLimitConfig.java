package io.github.nijain24.ratelimiter.config;

import java.util.Map;
import java.util.Optional;

/**
 * An immutable, validated snapshot of the whole configuration. A reload builds a new snapshot
 * and swaps it in atomically, so a request always sees one consistent version, never a mix.
 *
 * @param tenants        tenantId to resolved config
 * @param tenantByApiKey apiKey to the tenantId that owns it (keys are globally unique)
 */
public record RateLimitConfig(Map<String, TenantConfig> tenants, Map<String, String> tenantByApiKey) {

    public RateLimitConfig {
        tenants = Map.copyOf(tenants);
        tenantByApiKey = Map.copyOf(tenantByApiKey);
    }

    /**
     * Returns the tenant only if {@code apiKey} belongs to {@code tenantId}. This stops one tenant
     * from spending (or probing) another tenant's quota by just sending a different tenantId.
     */
    public Optional<TenantConfig> authenticate(String tenantId, String apiKey) {
        String owner = tenantByApiKey.get(apiKey);
        if (owner == null || !owner.equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(tenants.get(owner));
    }
}
