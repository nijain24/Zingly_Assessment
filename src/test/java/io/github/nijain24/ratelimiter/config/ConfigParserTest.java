package io.github.nijain24.ratelimiter.config;

import io.github.nijain24.ratelimiter.core.Algorithm;
import io.github.nijain24.ratelimiter.core.LimitPolicy;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigParserTest {

    private static final String TIERS = """
            tiers:
              FREE: { algorithm: FIXED_WINDOW, limit: 10, windowSeconds: 60 }
              ENTERPRISE: { algorithm: TOKEN_BUCKET, windowSeconds: 60 }
            """;

    @Test
    void tenantInheritsTierDefaultsAndCanOverrideThem() {
        RateLimitConfig config = parse(TIERS + """
                tenants:
                  - { tenantId: a, tier: FREE, apiKeys: [ka] }
                  - { tenantId: b, tier: FREE, algorithm: TOKEN_BUCKET, apiKeys: [kb] }
                  - { tenantId: c, tier: ENTERPRISE, limit: 50000, windowSeconds: 1, apiKeys: [kc1, kc2] }
                """);

        assertThat(config.tenants().get("a").policy())
                .isEqualTo(new LimitPolicy(Algorithm.FIXED_WINDOW, 10, Duration.ofSeconds(60)));
        assertThat(config.tenants().get("b").policy())
                .isEqualTo(new LimitPolicy(Algorithm.TOKEN_BUCKET, 10, Duration.ofSeconds(60)));
        assertThat(config.tenants().get("c").policy())
                .isEqualTo(new LimitPolicy(Algorithm.TOKEN_BUCKET, 50000, Duration.ofSeconds(1)));
        assertThat(config.authenticate("c", "kc2")).isPresent();
    }

    @Test
    void apiKeyMustBelongToTheClaimedTenant() {
        RateLimitConfig config = parse(TIERS + """
                tenants:
                  - { tenantId: a, tier: FREE, apiKeys: [ka] }
                  - { tenantId: b, tier: FREE, apiKeys: [kb] }
                """);

        assertThat(config.authenticate("a", "ka")).isPresent();
        assertThat(config.authenticate("a", "kb")).isEmpty();   // b's key cannot spend a's quota
        assertThat(config.authenticate("zzz", "ka")).isEmpty();
        assertThat(config.authenticate("a", "nope")).isEmpty();
    }

    @Test
    void reportsEveryProblemAtOnce() {
        assertThatThrownBy(() -> parse(TIERS + """
                tenants:
                  - { tenantId: a, tier: FREE, apiKeys: [shared] }
                  - { tenantId: a, tier: FREE, apiKeys: [other] }
                  - { tenantId: b, tier: GOLD, apiKeys: [kb] }
                  - { tenantId: c, tier: ENTERPRISE, apiKeys: [kc] }
                  - { tenantId: d, tier: FREE, apiKeys: [shared] }
                  - { tenantId: e, tier: FREE, limit: 0, apiKeys: [ke] }
                  - { tenantId: f, tier: FREE }
                """))
                .isInstanceOfSatisfying(InvalidConfigException.class, e -> assertThat(e.problems())
                        .anySatisfy(p -> assertThat(p).contains("'a'", "duplicate tenantId"))
                        .anySatisfy(p -> assertThat(p).contains("'b'", "unknown tier 'GOLD'"))
                        .anySatisfy(p -> assertThat(p).contains("'c'", "[limit] not set"))
                        .anySatisfy(p -> assertThat(p).contains("'d'", "already assigned to tenant 'a'"))
                        .anySatisfy(p -> assertThat(p).contains("'e'", "limit must be"))
                        .anySatisfy(p -> assertThat(p).contains("'f'", "at least one apiKey"))
                        .hasSize(6));
    }

    @Test
    void unknownFieldsAreRejectedSoTyposDoNotSilentlyFallBackToDefaults() {
        assertThatThrownBy(() -> parse(TIERS + """
                tenants:
                  - { tenantId: a, tier: FREE, limt: 5, apiKeys: [ka] }
                """))
                .isInstanceOf(InvalidConfigException.class)
                .hasMessageContaining("limt");
    }

    @Test
    void duplicateKeysAreRejected() {
        assertThatThrownBy(() -> parse(TIERS + "tenants: []\ntenants: []\n"))
                .isInstanceOf(InvalidConfigException.class)
                .hasMessageContaining("Duplicate field 'tenants'");
    }

    @Test
    void acceptsJson() {
        RateLimitConfig config = parse("""
                {"tiers": {"FREE": {"algorithm": "FIXED_WINDOW", "limit": 10, "windowSeconds": 60}},
                 "tenants": [{"tenantId": "a", "tier": "FREE", "apiKeys": ["ka"]}]}
                """);
        assertThat(config.tenants()).containsKey("a");
    }

    @Test
    void rejectsEmptyAndMalformedFiles() {
        assertThatThrownBy(() -> parse("")).isInstanceOf(InvalidConfigException.class);
        assertThatThrownBy(() -> parse("tiers: [oops")).isInstanceOf(InvalidConfigException.class);
        assertThatThrownBy(() -> parse("tenants: []")).isInstanceOf(InvalidConfigException.class)
                .hasMessageContaining("at least one tier");
    }

    private static RateLimitConfig parse(String yaml) {
        return ConfigParser.parse(yaml.getBytes(StandardCharsets.UTF_8));
    }
}
