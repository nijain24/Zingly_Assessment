package io.github.nijain24.ratelimiter.web;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CheckRequest(
        @NotBlank @Size(max = 128) String tenantId,
        @NotBlank @Size(max = 256) String apiKey) {
}
