package com.game.gate.session;

import com.game.api.proto.ClientReply;
import com.game.api.proto.ZoneRedirect;
import com.game.gate.metrics.GateMetrics;
import com.game.gate.metrics.GateMetrics.DrainMigration;
import com.game.proto.login.GateMigrationResponse;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 本 gate 排空时把在线连接迁到同区别的 gate：每秒挑一批闲着的会话，替每个会话向 login 要一张迁移票据，拿到就推 124 请客户端改连过去
 * （C++ 版 {@code cpp/nodes/gate/handler/rpc/drain_migration.cpp}；取舍见 {@code docs/design/architecture.md} §6「gate 排空」）。
 *
 * <p><b>许可</b>就是 Redis 里打给本 gate 当前实例的排空标记。{@link #onDrainMark} 每 5 秒收到一次读数，读到标记就续
 * {@value #PERMIT_LEASE_MS} 毫秒；Redis 读不到时没有读数，撑到许可到期为止。该不该迁最终由 login 在签票时现判：它回「没在排空」或
 * 「开关关着」本轮就停，下一次读到标记再问。
 *
 * <p><b>线程</b>：{@link #onDrainMark} 与 {@link #tick} 在 gate 的后台线程上调；会话状态只在会话自己的线程上读写
 * （{@link ClientSession#execute}）；许可、名额、在途数是 volatile / 原子量。
 */
public final class GateDrainMigrator {

    private static final Logger log = LoggerFactory.getLogger(GateDrainMigrator.class);

    /** 每秒最多替多少个会话要票。迁一个人等于一次短重连；4500 人的 gate 约 4 分钟迁完，排空期限是 25 分钟。 */
    static final int RATE_PER_SECOND = 20;
    static final int MAX_IN_FLIGHT = 2 * RATE_PER_SECOND;
    static final long PERMIT_LEASE_MS = 15_000L;
    /** 没迁成的会话隔多久再试。 */
    static final long RETRY_AFTER_MS = 10_000L;

    private final SessionRegistry sessions;
    private final ClientDispatcher dispatcher;
    private final int requestMessageId;
    private final GateMetrics metrics;
    private final AtomicInteger quota = new AtomicInteger();
    private final AtomicInteger inFlight = new AtomicInteger();
    /** 许可到什么时候（单调时钟毫秒）；0 = 没有许可。 */
    private volatile long permitUntilMs;

    /** @param requestMessageId {@code ClientPlayerLogin.RequestGateMigration} 的消息号 */
    public GateDrainMigrator(SessionRegistry sessions, ClientDispatcher dispatcher, int requestMessageId) {
        this.sessions = sessions;
        this.dispatcher = dispatcher;
        this.requestMessageId = requestMessageId;
        this.metrics = dispatcher.metrics();
        metrics.bindDrainMigration(() -> permitted(nowMs()) ? 1 : 0, inFlight::get);
    }

    /** 一次排空标记读数。{@code draining} = 标记在，而且是打给本实例的。 */
    public void onDrainMark(boolean draining) {
        if (!draining) {
            stop("the drain mark is gone");
            return;
        }
        if (permitUntilMs == 0) {
            log.info("gate is draining, moving its players to other gates rate_per_second={}", RATE_PER_SECOND);
        }
        permitUntilMs = nowMs() + PERMIT_LEASE_MS;
    }

    /** 每秒一拍：放出这一秒的名额，让每个会话在自己的线程上判断要不要领。 */
    public void tick() {
        if (!permitted(nowMs())) {
            return;
        }
        quota.set(RATE_PER_SECOND);
        for (ClientSession s : sessions.all()) {
            if (quota.get() <= 0 || inFlight.get() >= MAX_IN_FLIGHT) {
                return;
            }
            s.execute(() -> tryMigrate(s));
        }
    }

    private void tryMigrate(ClientSession s) {
        long now = nowMs();
        if (!permitted(now) || s.migrationInFlight || (s.migrationRetryAtMs != 0 && now < s.migrationRetryAtMs)
                || !movable(s) || !takeQuota()) {
            return;
        }
        s.migrationInFlight = true;
        long playerId = s.playerId;
        metrics.drainMigration(DrainMigration.REQUESTED);
        dispatcher.callLoginForGate(s, requestMessageId).whenComplete((reply, error) -> {
            // 在途数在这里减，不等会话线程：连接已关、会话线程不再收任务时也不漏
            inFlight.decrementAndGet();
            s.execute(() -> onTicket(s, playerId, reply, error));
        });
    }

    private boolean takeQuota() {
        if (quota.getAndDecrement() <= 0) {
            return false;
        }
        if (inFlight.incrementAndGet() > MAX_IN_FLIGHT) {
            inFlight.decrementAndGet();
            return false;
        }
        return true;
    }

    /**
     * 这个会话现在能不能迁：已登录，没有任何请求排着或在途，不在进场、换节点途中。要票前与票回来后用同一份判断。
     *
     * <p>C++ 版对选角界面的连接多一条「最近 5 分钟没进过游戏」，因为进场的后台链 gate 看不见；这里进场的每一步都在会话状态里
     * （调用在途、替客户端等归属、等 scene 确认），不用靠时间避让。
     */
    private static boolean movable(ClientSession s) {
        if (!s.verified || s.account.isEmpty() || s.redirected || s.closing || s.closed) {
            return false;
        }
        if (s.inFlight || s.enterWait != null || !s.pending.isEmpty() || s.backendInFlight || !s.backendQueue.isEmpty()
                || s.sceneLane.hasPendingWork()) {
            return false;
        }
        return s.playerId == 0 || (s.presenceOnline && !s.transferEntering && s.pendingSceneEntry == null);
    }

    private void onTicket(ClientSession s, long askedPlayerId, ClientReply reply, Throwable error) {
        s.migrationInFlight = false;
        GateMigrationResponse ticket = GateMigrationResponse.getDefaultInstance();
        if (error == null && reply != null) {
            try {
                ticket = GateMigrationResponse.parseFrom(reply.getBody());
            } catch (InvalidProtocolBufferException e) {
                log.warn("cannot parse the gate migration ticket from login session={}", Integer.toUnsignedString(s.sessionId()), e);
            }
        } else {
            log.debug("gate migration ticket request failed session={}", Integer.toUnsignedString(s.sessionId()), error);
        }
        switch (ticket.getResult()) {
            case GATE_MIGRATION_RESULT_OK -> {
                if (!movable(s) || s.playerId != askedPlayerId) {
                    retryLater(s, DrainMigration.STALE_REPLY);
                } else if (dispatcher.redirectForDrain(s, redirect(ticket))) {
                    metrics.drainMigration(DrainMigration.OFFERED);
                } else {
                    retryLater(s, DrainMigration.FAILED);
                }
            }
            case GATE_MIGRATION_RESULT_NOT_DRAINING -> {
                metrics.drainMigration(DrainMigration.NOT_DRAINING);
                stop("login does not see this gate draining");
            }
            case GATE_MIGRATION_RESULT_DISABLED -> {
                metrics.drainMigration(DrainMigration.DISABLED);
                stop("migration is switched off in login");
            }
            case GATE_MIGRATION_RESULT_NO_TARGET -> retryLater(s, DrainMigration.NO_TARGET);
            default -> retryLater(s, DrainMigration.FAILED);
        }
    }

    private static ZoneRedirect redirect(GateMigrationResponse ticket) {
        return ZoneRedirect.newBuilder()
                .setGateHost(ticket.getTargetGateIp())
                .setGatePort(ticket.getTargetGatePort())
                .setGateWsUrl(ticket.getTargetGateWsUrl())
                .setTokenPayload(ticket.getTokenPayload())
                .setTokenSignature(ticket.getTokenSignature())
                .setTokenDeadline(ticket.getTokenDeadline())
                .build();
    }

    private void retryLater(ClientSession s, DrainMigration outcome) {
        metrics.drainMigration(outcome);
        s.migrationRetryAtMs = nowMs() + RETRY_AFTER_MS;
    }

    private void stop(String reason) {
        if (permitUntilMs != 0) {
            permitUntilMs = 0;
            log.info("gate drain migration stopped: {}", reason);
        }
    }

    private boolean permitted(long nowMs) {
        long until = permitUntilMs;
        return until != 0 && nowMs < until;
    }

    private long nowMs() {
        return TimeUnit.NANOSECONDS.toMillis(dispatcher.nanoClock().getAsLong());
    }
}
