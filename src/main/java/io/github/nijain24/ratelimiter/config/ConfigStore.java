package io.github.nijain24.ratelimiter.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Owns the current {@link RateLimitConfig} and hot-reloads it.
 *
 * <ul>
 *   <li><b>Startup:</b> the file is loaded once, and a missing or invalid file stops the
 *       application from starting (fail fast: better than serving with no limits).</li>
 *   <li><b>Hot reload:</b> the file is polled on a background thread. A changed file is parsed and
 *       validated off the request path, then swapped in with one atomic reference write. An
 *       invalid edit is logged and <em>ignored</em>: the last good config keeps serving, so a typo
 *       in production never drops every tenant's limits.</li>
 * </ul>
 *
 * Polling (instead of {@code WatchService}) is deliberate: it works the same for files edited in
 * place, files replaced by an atomic rename, and Kubernetes ConfigMap symlink swaps, and the
 * file is tiny.
 */
@Component
public class ConfigStore {

    private static final Logger log = LoggerFactory.getLogger(ConfigStore.class);

    private final Resource location;
    private final AtomicReference<RateLimitConfig> current = new AtomicReference<>();
    private final List<Consumer<RateLimitConfig>> listeners = new CopyOnWriteArrayList<>();
    private volatile byte[] lastContent;

    public ConfigStore(RateLimiterProperties properties) {
        if (properties.configLocation() == null) {
            throw new IllegalStateException("ratelimiter.config-location must be set");
        }
        this.location = properties.configLocation();
        byte[] content = read();
        current.set(ConfigParser.parse(content));
        lastContent = content;
        log.info("Loaded rate limit config from {} ({} tenants)", location, current.get().tenants().size());
    }

    public RateLimitConfig current() {
        return current.get();
    }

    /** Registers a callback that runs after each successful reload, with the new config. */
    public void onReload(Consumer<RateLimitConfig> listener) {
        listeners.add(listener);
    }

    /**
     * Re-reads the file and applies it if its content changed.
     *
     * @return true if a new config was applied
     */
    @Scheduled(fixedDelayString = "${ratelimiter.reload-interval:PT5S}",
            initialDelayString = "${ratelimiter.reload-interval:PT5S}")
    public synchronized boolean reloadIfChanged() {
        byte[] content;
        try {
            content = read();
        } catch (RuntimeException e) {
            log.error("Config reload skipped: cannot read {}; keeping current config", location, e);
            return false;
        }
        if (Arrays.equals(content, lastContent)) {
            return false;
        }
        try {
            RateLimitConfig next = ConfigParser.parse(content);
            current.set(next);
            lastContent = content;
            listeners.forEach(l -> l.accept(next));
            log.info("Reloaded rate limit config from {} ({} tenants)", location, next.tenants().size());
            return true;
        } catch (InvalidConfigException e) {
            // Remember the bad content so the same broken file is not re-parsed and re-logged every tick.
            lastContent = content;
            log.error("Config reload rejected; keeping current config. {}", e.getMessage());
            return false;
        }
    }

    private byte[] read() {
        try (InputStream in = location.getInputStream()) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read rate limit config from " + location, e);
        }
    }
}
