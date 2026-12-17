package io.github.nijain24.ratelimiter.web;

import io.github.nijain24.ratelimiter.support.MutableClock;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Clock;
import java.time.Duration;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** End to end through HTTP: JSON contract, status codes, headers and error bodies. */
@SpringBootTest(properties = {
        "ratelimiter.config-location=classpath:test-rate-limits.yaml",
        "ratelimiter.reload-interval=PT1H"
})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class RateLimitApiIntegrationTest {

    // 2023-11-14T22:14:00Z: an exact minute boundary, so the fixed window resets 60s later.
    static final long START = 1_700_000_040_000L;

    @TestConfiguration
    static class FixedTime {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(START);
        }
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    Clock clock;

    @Test
    void fixedWindowTenant_allowedUntilLimit_thenRejectedWithRetryInfo_thenResets() throws Exception {
        check("free-tenant", "free-key")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("ALLOWED"))
                .andExpect(jsonPath("$.tenantId").value("free-tenant"))
                .andExpect(jsonPath("$.limit").value(3))
                .andExpect(jsonPath("$.remaining").value(2))
                .andExpect(jsonPath("$.resetAt").value("2023-11-14T22:15:00Z"))
                .andExpect(jsonPath("$.retryAfterMs").doesNotExist())
                .andExpect(header().string("X-RateLimit-Remaining", "2"));
        check("free-tenant", "free-key").andExpect(jsonPath("$.remaining").value(1));
        check("free-tenant", "free-key").andExpect(jsonPath("$.remaining").value(0));

        ((MutableClock) clock).advance(Duration.ofSeconds(20));
        check("free-tenant", "free-key")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("REJECTED"))
                .andExpect(jsonPath("$.remaining").value(0))
                .andExpect(jsonPath("$.retryAfterMs").value(40_000))
                .andExpect(header().string("Retry-After", "40"));

        ((MutableClock) clock).advance(Duration.ofSeconds(40));
        check("free-tenant", "free-key").andExpect(jsonPath("$.decision").value("ALLOWED"));
    }

    @Test
    void tokenBucketTenant_burstsToCapacity() throws Exception {
        for (int i = 0; i < 5; i++) {
            check("pro-tenant", "pro-key").andExpect(jsonPath("$.decision").value("ALLOWED"));
        }
        check("pro-tenant", "pro-key")
                .andExpect(jsonPath("$.decision").value("REJECTED"))
                .andExpect(jsonPath("$.retryAfterMs").value(12_000));   // 5 per minute = 1 token / 12s
    }

    @Test
    void metricsReflectTraffic() throws Exception {
        for (int i = 0; i < 5; i++) check("free-tenant", "free-key");
        check("free-tenant", "wrong-key");

        mvc.perform(get("/metrics"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unauthorizedRequests").value(1))
                .andExpect(jsonPath("$.tenants['free-tenant'].tier").value("FREE"))
                .andExpect(jsonPath("$.tenants['free-tenant'].algorithm").value("FIXED_WINDOW"))
                .andExpect(jsonPath("$.tenants['free-tenant'].allowed").value(3))
                .andExpect(jsonPath("$.tenants['free-tenant'].rejected").value(2))
                .andExpect(jsonPath("$.tenants['free-tenant'].currentUsage").value(3))
                .andExpect(jsonPath("$.tenants['free-tenant'].remaining").value(0))
                .andExpect(jsonPath("$.tenants['pro-tenant'].allowed").value(0))
                .andExpect(jsonPath("$.tenants['pro-tenant'].remaining").value(5));
    }

    @Test
    void wrongKey_is401ProblemJson() throws Exception {
        check("free-tenant", "pro-key")
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Content-Type", MediaType.APPLICATION_PROBLEM_JSON_VALUE))
                .andExpect(jsonPath("$.detail").value("Unknown tenant or invalid API key"));
    }

    @Test
    void missingFields_are400WithPerFieldErrors() throws Exception {
        mvc.perform(post("/check").contentType(MediaType.APPLICATION_JSON).content("{\"tenantId\": \"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.tenantId").exists())
                .andExpect(jsonPath("$.errors.apiKey").exists());
    }

    @Test
    void malformedJson_is400() throws Exception {
        mvc.perform(post("/check").contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest());
    }

    private ResultActions check(String tenantId, String apiKey) throws Exception {
        return mvc.perform(post("/check")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"tenantId\": \"%s\", \"apiKey\": \"%s\"}".formatted(tenantId, apiKey)));
    }
}
