package io.github.nijain24.ratelimiter.web;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.nijain24.ratelimiter.core.Decision;
import io.github.nijain24.ratelimiter.service.CheckResult;

import java.time.Instant;

/**
 * @param remaining    requests still admissible right now
 * @param resetAt      when the quota is fully restored
 * @param retryAfterMs only on REJECTED: how long until a retry can succeed
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CheckResponse(Outcome decision, String tenantId, long limit, long remaining,
                            Instant resetAt, Long retryAfterMs) {

    public enum Outcome { ALLOWED, REJECTED }

    static CheckResponse from(CheckResult result) {
        Decision d = result.decision();
        return new CheckResponse(
                d.allowed() ? Outcome.ALLOWED : Outcome.REJECTED,
                result.tenantId(),
                d.limit(),
                d.remaining(),
                Instant.ofEpochMilli(d.resetAtMillis()),
                d.allowed() ? null : d.retryAfterMillis());
    }
}
