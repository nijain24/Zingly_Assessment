package io.github.nijain24.ratelimiter.service;

import io.github.nijain24.ratelimiter.core.Decision;

/** The decision for one {@code /check}, together with the tenant it was made for. */
public record CheckResult(String tenantId, Decision decision) {
}
