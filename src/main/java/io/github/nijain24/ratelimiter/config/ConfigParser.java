package io.github.nijain24.ratelimiter.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.github.nijain24.ratelimiter.core.Algorithm;
import io.github.nijain24.ratelimiter.core.LimitPolicy;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Parses and validates the tier/tenant file. Accepts YAML, and therefore JSON too (JSON is valid YAML).
 *
 * <p>Validation reports <em>every</em> problem at once rather than stopping at the first, and is
 * strict about unknown fields: a typo such as {@code limt: 100} is a hard error, not a tenant
 * that silently falls back to the tier default.
 */
public final class ConfigParser {

    private static final ObjectMapper MAPPER = new ObjectMapper(YAMLFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)   // a key given twice is an error, not "last one wins"
            .build())
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);

    private ConfigParser() {
    }

    public static RateLimitConfig parse(byte[] content) {
        ConfigFile file;
        try {
            file = MAPPER.readValue(content, ConfigFile.class);
        } catch (JsonProcessingException e) {
            throw new InvalidConfigException("cannot parse file: " + e.getOriginalMessage(), e);
        } catch (IOException e) {
            throw new InvalidConfigException("cannot parse file: " + e.getMessage(), e);
        }
        if (file == null) {
            throw new InvalidConfigException(List.of("file is empty"));
        }
        return resolve(file);
    }

    private static RateLimitConfig resolve(ConfigFile file) {
        List<String> problems = new ArrayList<>();
        Map<String, ConfigFile.TierSpec> tiers = file.tiers() == null ? Map.of() : file.tiers();
        List<ConfigFile.TenantSpec> tenantSpecs = file.tenants() == null ? List.of() : file.tenants();

        if (tiers.isEmpty()) {
            problems.add("at least one tier must be defined under 'tiers'");
        }

        Map<String, TenantConfig> tenants = new HashMap<>();
        Map<String, String> tenantByApiKey = new HashMap<>();

        for (int i = 0; i < tenantSpecs.size(); i++) {
            ConfigFile.TenantSpec spec = tenantSpecs.get(i);
            String where = "tenants[" + i + "]";
            if (spec == null) {
                problems.add(where + ": empty entry");
                continue;
            }
            if (isBlank(spec.tenantId())) {
                problems.add(where + ": tenantId is required");
                continue;
            }
            where = "tenant '" + spec.tenantId() + "'";
            if (tenants.containsKey(spec.tenantId())) {
                problems.add(where + ": duplicate tenantId");
                continue;
            }

            ConfigFile.TierSpec tier = spec.tier() == null ? null : tiers.get(spec.tier());
            if (tier == null) {
                problems.add(where + ": unknown tier '" + spec.tier() + "' (known: " + tiers.keySet() + ")");
                continue;
            }

            Set<String> keys = new LinkedHashSet<>();
            if (spec.apiKeys() == null || spec.apiKeys().isEmpty()) {
                problems.add(where + ": at least one apiKey is required");
            } else {
                for (String key : spec.apiKeys()) {
                    if (isBlank(key)) {
                        problems.add(where + ": blank apiKey");
                    } else if (tenantByApiKey.containsKey(key) || !keys.add(key)) {
                        problems.add(where + ": apiKey is already assigned"
                                + (tenantByApiKey.containsKey(key) ? " to tenant '" + tenantByApiKey.get(key) + "'" : ""));
                    }
                }
            }

            LimitPolicy policy = resolvePolicy(where, tier, spec, problems);
            if (policy != null) {
                tenants.put(spec.tenantId(), new TenantConfig(spec.tenantId(), spec.tier(), policy, Set.copyOf(keys)));
                keys.forEach(k -> tenantByApiKey.put(k, spec.tenantId()));
            }
        }

        if (!problems.isEmpty()) {
            throw new InvalidConfigException(problems);
        }
        return new RateLimitConfig(tenants, tenantByApiKey);
    }

    private static LimitPolicy resolvePolicy(String where, ConfigFile.TierSpec tier, ConfigFile.TenantSpec spec,
                                             List<String> problems) {
        Algorithm algorithm = firstNonNull(spec.algorithm(), tier.algorithm());
        Long limit = firstNonNull(spec.limit(), tier.limit());
        Long windowSeconds = firstNonNull(spec.windowSeconds(), tier.windowSeconds());

        List<String> missing = new ArrayList<>();
        if (algorithm == null) missing.add("algorithm");
        if (limit == null) missing.add("limit");
        if (windowSeconds == null) missing.add("windowSeconds");
        if (!missing.isEmpty()) {
            problems.add(where + ": " + missing + " not set on the tenant or its tier '" + spec.tier() + "'");
            return null;
        }
        try {
            return new LimitPolicy(algorithm, limit, Duration.ofSeconds(windowSeconds));
        } catch (IllegalArgumentException e) {
            problems.add(where + ": " + e.getMessage());
            return null;
        }
    }

    private static <T> T firstNonNull(T a, T b) {
        return a != null ? a : b;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
