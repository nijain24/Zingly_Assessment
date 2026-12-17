package io.github.nijain24.ratelimiter.service;

import io.github.nijain24.ratelimiter.config.ConfigStore;
import io.github.nijain24.ratelimiter.config.RateLimiterProperties;
import io.github.nijain24.ratelimiter.core.Algorithm;
import io.github.nijain24.ratelimiter.support.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The service with a real ConfigStore over a temp file, so tests can edit the file to exercise hot reload. */
class RateLimiterServiceTest {

    private static final String BASE = """
            tiers:
              FREE: { algorithm: FIXED_WINDOW, limit: 100, windowSeconds: 60 }
              PRO:  { algorithm: TOKEN_BUCKET, limit: 500, windowSeconds: 60 }
            tenants:
              - { tenantId: free, tier: FREE, apiKeys: [free-key] }
              - { tenantId: pro,  tier: PRO,  apiKeys: [pro-key-1, pro-key-2] }
            """;

    @TempDir
    Path dir;
    private Path file;
    private final MutableClock clock = new MutableClock(1_700_000_040_000L);
    private ConfigStore store;
    private RateLimiterService service;

    @BeforeEach
    void setUp() throws IOException {
        file = dir.resolve("rate-limits.yaml");
        Files.writeString(file, BASE);
        store = new ConfigStore(new RateLimiterProperties(new FileSystemResource(file)));
        service = new RateLimiterService(store, clock);
    }

    // ---- Concurrency through the full service path (auth + registry + limiter + metrics) ----

    @Test
    void manyThreadsAcrossTenantsAndKeys_eachTenantGetsExactlyItsLimit_andMetricsAddUp() throws Exception {
        int threads = 48;
        int callsPerThread = 1_000;
        String[][] callers = {{"free", "free-key"}, {"pro", "pro-key-1"}, {"pro", "pro-key-2"}};

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        LongAdder freeAllowed = new LongAdder();
        LongAdder proAllowed = new LongAdder();
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            String[] caller = callers[t % callers.length];
            futures.add(pool.submit(() -> {
                go.await();
                for (int i = 0; i < callsPerThread; i++) {
                    if (service.check(caller[0], caller[1]).decision().allowed()) {
                        (caller[0].equals("free") ? freeAllowed : proAllowed).increment();
                    }
                }
                return null;
            }));
        }
        go.countDown();
        for (Future<?> f : futures) f.get(30, TimeUnit.SECONDS);
        pool.shutdown();

        // Both keys of "pro" draw from the same tenant quota.
        assertThat(freeAllowed.sum()).isEqualTo(100);
        assertThat(proAllowed.sum()).isEqualTo(500);

        Map<String, TenantStats> stats = statsByTenant();
        long freeCalls = (long) (threads / 3) * callsPerThread;
        long proCalls = (long) (2 * threads / 3) * callsPerThread;
        assertThat(stats.get("free").allowed()).isEqualTo(100);
        assertThat(stats.get("free").rejected()).isEqualTo(freeCalls - 100);
        assertThat(stats.get("pro").allowed()).isEqualTo(500);
        assertThat(stats.get("pro").rejected()).isEqualTo(proCalls - 500);
        assertThat(stats.get("pro").usage().used()).isEqualTo(500);
    }

    @Test
    void oneTenantExhaustingItsQuotaDoesNotAffectAnother() {
        for (int i = 0; i < 100; i++) service.check("free", "free-key");
        assertThat(service.check("free", "free-key").decision().allowed()).isFalse();
        assertThat(service.check("pro", "pro-key-1").decision().allowed()).isTrue();
    }

    // ---- Authentication ----

    @Test
    void wrongKeyOrUnknownTenantIsUnauthorizedAndConsumesNoQuota() {
        assertThatThrownBy(() -> service.check("free", "pro-key-1")).isInstanceOf(UnauthorizedTenantException.class);
        assertThatThrownBy(() -> service.check("ghost", "free-key")).isInstanceOf(UnauthorizedTenantException.class);

        assertThat(service.unauthorizedCount()).isEqualTo(2);
        assertThat(statsByTenant().get("free").usage().used()).isZero();
        assertThat(statsByTenant().get("pro").usage().used()).isZero();
    }

    // ---- Hot reload ----

    @Test
    void reload_changedPolicyTakesEffect_unchangedTenantKeepsItsState() throws IOException {
        for (int i = 0; i < 100; i++) service.check("free", "free-key");
        for (int i = 0; i < 10; i++) service.check("pro", "pro-key-1");

        rewrite(BASE.replace("limit: 100", "limit: 150"));

        // FREE got a new policy (fresh limiter); PRO is untouched and did not get a free refill.
        assertThat(service.check("free", "free-key").decision().allowed()).isTrue();
        assertThat(statsByTenant().get("free").policy().limit()).isEqualTo(150);
        assertThat(statsByTenant().get("pro").usage().used()).isEqualTo(10);
        // Counters survive reloads.
        assertThat(statsByTenant().get("free").allowed()).isEqualTo(101);
    }

    @Test
    void reload_canSwitchATenantsAlgorithm() throws IOException {
        rewrite(BASE + "  - { tenantId: new, tier: FREE, algorithm: TOKEN_BUCKET, apiKeys: [new-key] }\n");
        assertThat(service.check("new", "new-key").decision().allowed()).isTrue();
        assertThat(statsByTenant().get("new").policy().algorithm()).isEqualTo(Algorithm.TOKEN_BUCKET);
    }

    @Test
    void reload_removedTenantIsRejected() throws IOException {
        service.check("pro", "pro-key-1");
        rewrite(BASE.replace("  - { tenantId: pro,  tier: PRO,  apiKeys: [pro-key-1, pro-key-2] }\n", ""));

        assertThatThrownBy(() -> service.check("pro", "pro-key-1")).isInstanceOf(UnauthorizedTenantException.class);
        assertThat(statsByTenant()).doesNotContainKey("pro");
    }

    @Test
    void reload_invalidFileIsIgnoredAndLastGoodConfigKeepsServing() throws IOException {
        Files.writeString(file, BASE.replace("tier: PRO", "tier: PLATINUM"));
        assertThat(store.reloadIfChanged()).isFalse();
        assertThat(service.check("pro", "pro-key-1").decision().allowed()).isTrue();

        Files.delete(file);
        assertThat(store.reloadIfChanged()).isFalse();
        assertThat(service.check("pro", "pro-key-1").decision().allowed()).isTrue();
    }

    @Test
    void reload_unchangedFileIsANoOp() {
        assertThat(store.reloadIfChanged()).isFalse();
    }

    @Test
    void metricsReportFullQuotaForTenantsThatHaveNotCalledYet() {
        TenantStats pro = statsByTenant().get("pro");
        assertThat(pro.allowed()).isZero();
        assertThat(pro.usage().remaining()).isEqualTo(500);
    }

    @Test
    void windowRollsOverWithTheClock() {
        for (int i = 0; i < 100; i++) service.check("free", "free-key");
        assertThat(service.check("free", "free-key").decision().allowed()).isFalse();
        clock.advance(Duration.ofSeconds(60));
        assertThat(service.check("free", "free-key").decision().allowed()).isTrue();
    }

    private void rewrite(String content) throws IOException {
        Files.writeString(file, content);
        assertThat(store.reloadIfChanged()).isTrue();
    }

    private Map<String, TenantStats> statsByTenant() {
        return service.stats().stream().collect(Collectors.toMap(TenantStats::tenantId, Function.identity()));
    }
}
