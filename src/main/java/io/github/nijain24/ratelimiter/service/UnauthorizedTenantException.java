package io.github.nijain24.ratelimiter.service;

/**
 * The tenantId is unknown or the apiKey does not belong to it. Both cases deliberately produce
 * the same error, so callers cannot use the endpoint to discover which tenants exist.
 */
public class UnauthorizedTenantException extends RuntimeException {

    public UnauthorizedTenantException() {
        super("Unknown tenant or invalid API key");
    }
}
