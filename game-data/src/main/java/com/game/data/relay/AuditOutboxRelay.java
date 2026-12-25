package com.game.data.relay;

import com.game.common.workshard.LoopLiveness;
import com.game.discovery.workshard.GaugeFreshness;
import com.game.discovery.workshard.LoopLivenessMeters;
import com.game.discovery.workshard.RedisWorkShardMembership;
import com.game.player.store.PlayerMapper;
import com.game.player.store.audit.AuditOutboxForwarder;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * 审计发件箱转发器（{@link AuditOutboxForwarder}）的宿主：一条线程按各副本分到的片一轮轮转发，指标也在这里登记。
 * 成员表所在的 Redis 连不上时不转发，行留在 {@code player_audit_outbox} 里，每 10 秒重试。
 */
public final class AuditOutboxRelay implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(AuditOutboxRelay.class);
    /** 指标的 service 标签（分片覆盖率与循环停摆两条通用告警都按它分组）。 */
    static final String SERVICE = "player-store";
    private static final long CONNECT_RETRY_MS = 10_000L;
    /** 一轮抛出 Error 时歇多久再跑下一轮。 */
    private static final long PANIC_DELAY_MS = 1_000L;
    private static final long STOP_WAIT_MS = 10_000L;

    private final PlayerMapper mapper;
    private final AuditOutboxForwarder.Publisher publisher;
    private final Supplier<RedisWorkShardMembership> memberships;
    private final BooleanSupplier publishable;
    private final MeterRegistry meters;
    private Thread thread;
    private volatile boolean running;
    /** 到下一轮等多久。只在转发线程上读写。 */
    private long waitMs;

    /**
     * @param memberships 建成员表（会连 Redis，连不上抛异常；只在转发线程上调用）
     * @param publishable 现在能不能发：审计已启用且 topic 核对过。不能发时只量积压年龄
     */
    public AuditOutboxRelay(PlayerMapper mapper, AuditOutboxForwarder.Publisher publisher,
                            Supplier<RedisWorkShardMembership> memberships, BooleanSupplier publishable, MeterRegistry meters) {
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.memberships = Objects.requireNonNull(memberships, "memberships");
        this.publishable = Objects.requireNonNull(publishable, "publishable");
        this.meters = Objects.requireNonNull(meters, "meters");
    }

    @Override
    public synchronized void start() {
        if (!running) {
            running = true;
            thread = Thread.ofPlatform().name("data-audit-relay").daemon(true).start(this::run);
        }
    }

    private void run() {
        LoopLiveness liveness = LoopLivenessMeters.bind(meters, new LoopLiveness(SERVICE, "audit_relay"));
        try (RedisWorkShardMembership shards = connect()) {
            AuditOutboxForwarder relay = new AuditOutboxForwarder(mapper, publisher, shards.membership(), System::currentTimeMillis);
            LoopLivenessMeters.bindOwnedShards(meters, SERVICE, AuditOutboxForwarder.SHARD_KIND, shards.membership());
            register(relay);
            GaugeFreshness backlogAge = GaugeFreshness.expect(meters, "data.audit_outbox_age", Duration.ofMinutes(10));
            while (running) {
                relay.setPaused(!publishable.getAsBoolean());
                waitMs = PANIC_DELAY_MS;
                liveness.runGuarded(() -> {
                    waitMs = relay.runOnce();
                    if (relay.backlogAgeKnown()) {
                        backlogAge.refreshed();
                    }
                });
                Thread.sleep(waitMs);
            }
        } catch (InterruptedException e) {
            // 只有 stop() 会中断这条线程
        }
        // 只在有意停止时摘掉活性指标；异常退出要留着，循环停摆告警靠它
        liveness.close();
        log.info("audit outbox relay stopped");
    }

    private RedisWorkShardMembership connect() throws InterruptedException {
        while (true) {
            try {
                RedisWorkShardMembership shards = memberships.get();
                shards.start();
                return shards;
            } catch (RuntimeException e) {
                log.warn("audit outbox relay cannot reach the shard membership in Redis, retry in {} ms: {}", CONNECT_RETRY_MS, e.toString());
                Thread.sleep(CONNECT_RETRY_MS);
            }
        }
    }

    private void register(AuditOutboxForwarder relay) {
        Gauge.builder("game.player.store.audit.outbox.oldest.age.seconds", relay, AuditOutboxForwarder::oldestBacklogAgeSeconds)
                .description("Age of the oldest audit outbox row in the shards this instance owns")
                .register(meters);
        Gauge.builder("game.player.store.audit.outbox.paused", relay, r -> r.isPaused() ? 1 : 0)
                .description("1 while the audit outbox relay only measures the backlog and publishes nothing")
                .register(meters);
        FunctionCounter.builder("game.player.store.audit.outbox.bad.rows", relay, AuditOutboxForwarder::refusedRows)
                .description("Audit outbox rows Kafka refused one by one; they stay in the table and are retried")
                .register(meters);
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        thread.interrupt();
        try {
            thread.join(STOP_WAIT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
