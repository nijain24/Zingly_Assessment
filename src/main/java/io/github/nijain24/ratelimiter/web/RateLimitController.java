package io.github.nijain24.ratelimiter.web;

import io.github.nijain24.ratelimiter.core.Decision;
import io.github.nijain24.ratelimiter.service.CheckResult;
import io.github.nijain24.ratelimiter.service.RateLimiterService;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RateLimitController {

    private final RateLimiterService service;

    public RateLimitController(RateLimiterService service) {
        this.service = service;
    }

    /**
     * Returns 200 for both ALLOWED and REJECTED. The check itself succeeded, and the decision is the
     * payload. The caller (an API gateway or the upstream service) turns REJECTED into a 429 for
     * its own client. The standard rate-limit headers are also set so a gateway can pass them on.
     */
    @PostMapping("/check")
    public ResponseEntity<CheckResponse> check(@Valid @RequestBody CheckRequest request) {
        CheckResult result = service.check(request.tenantId(), request.apiKey());
        Decision d = result.decision();

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-RateLimit-Limit", Long.toString(d.limit()));
        headers.set("X-RateLimit-Remaining", Long.toString(d.remaining()));
        headers.set("X-RateLimit-Reset", Long.toString(Math.floorDiv(d.resetAtMillis() + 999, 1000)));
        if (!d.allowed()) {
            headers.set(HttpHeaders.RETRY_AFTER, Long.toString(Math.floorDiv(d.retryAfterMillis() + 999, 1000)));
        }
        return ResponseEntity.ok().headers(headers).body(CheckResponse.from(result));
    }

    @GetMapping("/metrics")
    public MetricsResponse metrics() {
        return MetricsResponse.from(service.stats(), service.unauthorizedCount());
    }
}
