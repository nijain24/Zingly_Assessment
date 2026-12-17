package io.github.nijain24.ratelimiter.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.io.Resource;

/**
 * @param configLocation where the tier/tenant file lives ({@code file:...} or {@code classpath:...})
 */
@ConfigurationProperties(prefix = "ratelimiter")
public record RateLimiterProperties(Resource configLocation) {
}
