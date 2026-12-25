package com.game.discovery.zone;

import com.game.common.zone.MergedZoneResolver;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 合服映射的进程内副本（同 mmorpg {@code placement.MergedZoneCache}）。建的时候读一次，读不到就起不来：没有映射就分不清「没合过服」和「读不到」。
 * 之后每 {@link #REFRESH_INTERVAL} 重读一次，读失败留着旧的；合服写完映射，各进程最迟一个周期之后按新的算。
 *
 * <p>装配：{@code @Bean(destroyMethod = "close")}，用的类收 {@code Supplier<MergedZoneResolver>}（传 {@code cache::current}），测试直接给一份固定映射。
 */
public final class MergedZoneCache implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MergedZoneCache.class);

    static final Duration REFRESH_INTERVAL = Duration.ofSeconds(5);
    private static final int READ_TIMEOUT_SECONDS = 3;

    private final DataSource source;
    private final Counter refreshed;
    private final Counter failed;
    private final ScheduledExecutorService refresher;
    private volatile MergedZoneResolver current;

    /** @throws IllegalStateException 映射读不到，或者表写坏了 */
    public MergedZoneCache(DataSource source, MeterRegistry registry) {
        this.source = Objects.requireNonNull(source, "source");
        this.refreshed = refreshes(registry, "ok");
        this.failed = refreshes(registry, "error");
        try {
            this.current = read();
        } catch (SQLException e) {
            throw new IllegalStateException("cannot start without the merged zone map", e);
        }
        log.info("merged zone map loaded: [{}]", current);
        this.refresher = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("merged-zone-refresh").daemon(true).factory());
        refresher.scheduleWithFixedDelay(this::refresh, REFRESH_INTERVAL.toMillis(), REFRESH_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
    }

    private static Counter refreshes(MeterRegistry registry, String result) {
        return Counter.builder("game.merged.zone.refreshes")
                .description("Reloads of the merged zone map; on error the previous map stays in use")
                .tag("result", result)
                .register(registry);
    }

    /** 当前映射，从不为 null。 */
    public MergedZoneResolver current() {
        return current;
    }

    /** 定时任务的一拍；测试直接调用。 */
    void refresh() {
        try {
            MergedZoneResolver next = read();
            if (!next.rawMappings().equals(current.rawMappings())) {
                current = next;
                log.info("merged zone map changed: [{}]", next);
            }
            refreshed.increment();
        } catch (Throwable t) {
            // 抛出去定时任务就停了，从此再也看不到新的合服
            failed.increment();
            log.warn("merged zone map not reloaded, keeping [{}]: {}", current, t.toString());
        }
    }

    private MergedZoneResolver read() throws SQLException {
        try (var connection = source.getConnection()) {
            return MergedZoneResolver.read(connection, READ_TIMEOUT_SECONDS);
        }
    }

    @Override
    public void close() {
        refresher.shutdown();
    }
}
