package com.game.gateway.assign;

import com.game.api.proto.GateNodeInfo;
import com.game.common.token.GateTokenIssuer;
import com.game.common.token.GateTokenIssuer.IssuedGateToken;
import com.game.discovery.gate.GateInflight;
import com.game.discovery.gate.GatePicker;
import com.game.discovery.gate.GateSource;
import com.game.gateway.queue.LoginQueue;
import com.game.gateway.queue.QueueCapacity;
import com.game.gateway.queue.QueueTokens;
import com.game.gateway.ratelimit.RateLimitDecision;
import com.game.gateway.ratelimit.RateLimiter;
import com.game.gateway.store.ZoneRow;
import com.game.gateway.zone.ZoneDirectory;
import com.google.protobuf.ByteString;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 分配 gate：区服准入 → （排队打开时带令牌）轮询 → 开服限流 → （排队打开时）快速通道 / 入队 → 读 gate 目录 → 按人数随机二选一挑 gate（GatePicker，2026-10-18 起；此前取人数最少）→ 签令牌。
 *
 * <p>全部失败路径 fail-closed：区服不存在 / 不开放、目录不可达、没有可连接的 gate、排队存储出错，都不签令牌，
 * 以 {@link AssignGateResponse} 的业务码返回（HTTP 恒 200）。区服准入在一切之前，维护中的区不会触达 Redis；
 * 排队中的轮询同样先过准入（运维把区切成维护时排队者被拦下）。
 *
 * <p>排队（同 mmorpg AssignGateLogic，{@link Queueing} 为空即关闭——关闭时 {@code queue_token} 照收不用）：
 * <ol>
 *   <li>带 {@code queue_token}：按令牌轮询（{@link #poll}）；</li>
 *   <li>队列为空且快速通道原子占位成功（占位数 &lt; 容量 − 在线）：直接签；</li>
 *   <li>否则入队回 100（{@code queue_source="login"}、令牌、名次从 0 起、队长、建议轮询间隔）。</li>
 * </ol>
 * 与基线不同：<b>不做「账号已有在线会话就绕过排队」</b>——assign-gate 的 account 未经认证，按它绕过等于谁都能报一个在线账号插队。
 *
 * <p>开服限流（{@link RateLimiter}，同基线 AssignGateRateLimiter）：排队中的轮询不过限流（排队本身就是节流）；其余请求在区服准入之后、
 * 碰排队存储之前判——与基线不同，基线先限流再准入：不存在的区号也会建一个区桶键（谁都能按任意区号造键），维护中的区也消耗令牌。
 * 排队关闭时 {@code queue_token} 照收不用，也就不能拿它绕过限流。
 *
 * <p>线程模型：无可变状态，线程安全；会阻塞读 Redis / MySQL（区服目录缓存过期时），只在 Servlet 请求线程上调用。
 */
public final class AssignGateService {

    private static final Logger log = LoggerFactory.getLogger(AssignGateService.class);

    /** 排队打开时的依赖。{@code retryAfterMs} 是排在前面的人的轮询间隔，后面的见 {@link #retryAfterMs(long)}。 */
    public record Queueing(LoginQueue queue, QueueCapacity capacity, QueueTokens tokens, long retryAfterMs) {

        /** 0 基名次小于它的按配置的间隔轮询。 */
        private static final long FULL_RATE_RANKS = 2000;
        private static final long MAX_RETRY_AFTER_MS = 30_000;

        /**
         * 按名次拉长的轮询间隔（对照 Go RetryAfterForRank）：排得越后名次变化越慢，没必要 2 秒问一次，十万人排队时 Redis 的压力全来自
         * 轮询次数。{@link #FULL_RATE_RANKS} 名之后与名次成正比，上限 30 s、也不超过放行有效期的一半（轮到之后还剩一半时间来取），
         * 任何时候不短于配置值。
         */
        long retryAfterMs(long rank) {
            if (rank < FULL_RATE_RANKS) {
                return retryAfterMs;
            }
            long limit = Math.min(MAX_RETRY_AFTER_MS, queue.admitTtl().toMillis() / 2);
            return Math.max(retryAfterMs, Math.min(limit, retryAfterMs * (rank + 1) / FULL_RATE_RANKS));
        }
    }

    /** access_token 校验口：有效返回账号名；无效/过期/吊销返回空；后端存储或 RPC 故障抛 RuntimeException。 */
    @FunctionalInterface
    public interface AccessTokenAuthenticator {
        Optional<String> verify(String accessToken);
    }

    /** 重连/顶号免排队查口：检查账号的全部角色是否已有会话或有效重连租约落在本区（返回 player_id > 0 命中，0 未命中）。 */
    @FunctionalInterface
    public interface ReconnectingPlayerLookup {
        long find(String account, int zoneId);

        ReconnectingPlayerLookup NONE = (account, zoneId) -> 0L;
    }

    public static final long QUEUE_FULL_RETRY_MIN_MS = 30_000L;
    public static final long QUEUE_FULL_RETRY_JITTER_MS = 10_000L;

    private final ZoneDirectory zones;
    private final GateSource gates;
    private final GateTokenIssuer issuer;
    private final Queueing queueing;
    private final RateLimiter limiter;
    private final Clock clock;
    private final GateInflight inflight;
    private final AccessTokenAuthenticator authenticator;
    private final boolean legacyGateLoginEnabled;
    private final Consumer<AssignGateMetrics.AuthOutcome> authObserver;
    private final ReconnectingPlayerLookup reconnectingLookup;
    private final Runnable onQueueFull;
    private final Runnable onReconnectBypass;
    private final LongSupplier fullRetryAfterMs;

    /** 不排队。 */
    public AssignGateService(ZoneDirectory zones, GateSource gates, GateTokenIssuer issuer) {
        this(zones, gates, issuer, null, Clock.systemUTC());
    }

    /** @param queueing 排队依赖；为 null 表示排队关闭 */
    public AssignGateService(ZoneDirectory zones, GateSource gates, GateTokenIssuer issuer, Queueing queueing,
                             Clock clock) {
        this(zones, gates, issuer, queueing, null, clock, new GateInflight());
    }

    /**
     * @param queueing 排队依赖；为 null 表示排队关闭
     * @param limiter  开服限流；为 null 表示不限流
     */
    public AssignGateService(ZoneDirectory zones, GateSource gates, GateTokenIssuer issuer, Queueing queueing,
                             RateLimiter limiter, Clock clock) {
        this(zones, gates, issuer, queueing, limiter, clock, new GateInflight());
    }

    public AssignGateService(ZoneDirectory zones, GateSource gates, GateTokenIssuer issuer, Queueing queueing,
                             RateLimiter limiter, Clock clock, GateInflight inflight) {
        this(zones, gates, issuer, queueing, limiter, clock, inflight, null, true, outcome -> { });
    }

    public AssignGateService(ZoneDirectory zones, GateSource gates, GateTokenIssuer issuer, Queueing queueing,
                             RateLimiter limiter, Clock clock, GateInflight inflight,
                             AccessTokenAuthenticator authenticator, boolean legacyGateLoginEnabled,
                             Consumer<AssignGateMetrics.AuthOutcome> authObserver) {
        this(zones, gates, issuer, queueing, limiter, clock, inflight, authenticator, legacyGateLoginEnabled,
                authObserver, ReconnectingPlayerLookup.NONE, () -> { }, () -> { },
                () -> QUEUE_FULL_RETRY_MIN_MS + ThreadLocalRandom.current().nextLong(QUEUE_FULL_RETRY_JITTER_MS));
    }

    public AssignGateService(ZoneDirectory zones, GateSource gates, GateTokenIssuer issuer, Queueing queueing,
                             RateLimiter limiter, Clock clock, GateInflight inflight,
                             AccessTokenAuthenticator authenticator, boolean legacyGateLoginEnabled,
                             Consumer<AssignGateMetrics.AuthOutcome> authObserver,
                             ReconnectingPlayerLookup reconnectingLookup,
                             Runnable onQueueFull, Runnable onReconnectBypass, LongSupplier fullRetryAfterMs) {
        this.zones = zones;
        this.gates = gates;
        this.issuer = issuer;
        this.queueing = queueing;
        this.limiter = limiter;
        this.clock = clock;
        this.inflight = inflight;
        this.authenticator = authenticator;
        this.legacyGateLoginEnabled = legacyGateLoginEnabled;
        this.authObserver = authObserver == null ? outcome -> { } : authObserver;
        this.reconnectingLookup = reconnectingLookup == null ? ReconnectingPlayerLookup.NONE : reconnectingLookup;
        this.onQueueFull = onQueueFull == null ? () -> { } : onQueueFull;
        this.onReconnectBypass = onReconnectBypass == null ? () -> { } : onReconnectBypass;
        this.fullRetryAfterMs = fullRetryAfterMs == null
                ? () -> QUEUE_FULL_RETRY_MIN_MS + ThreadLocalRandom.current().nextLong(QUEUE_FULL_RETRY_JITTER_MS)
                : fullRetryAfterMs;
    }

    public AssignGateResponse assign(int zoneId) {
        return assign(zoneId, null);
    }

    public AssignGateResponse assign(int zoneId, String queueToken) {
        return assign(zoneId, queueToken, null, null, null);
    }

    public AssignGateResponse assign(int zoneId, String queueToken, String clientIp, String account) {
        return assign(zoneId, queueToken, clientIp, account, null);
    }

    /**
     * 分配 gate：不再信任请求体自报的 {@code account}；带 {@code access_token} 时必须向 login 验权（拒绝回 401、存储故障回 500），
     * 冷却键仅用令牌摘要（{@code tok:<sha256前16字节>}），匿名分配仅在 {@code legacyGateLoginEnabled} 开启时允许且无冷却键。
     */
    public AssignGateResponse assign(int zoneId, String queueToken, String clientIp, String ignoredAccount,
                                     String accessToken) {
        AssignGateResponse rejected = admission(zoneId);
        if (rejected != null) {
            return rejected;
        }
        if (queueing != null && queueToken != null && !queueToken.isBlank()) {
            return poll(zoneId, queueToken);
        }
        String cooldownKey = null;
        String authenticatedAccount = "";
        if (accessToken != null && !accessToken.isBlank()) {
            if (authenticator == null) {
                authObserver.accept(AssignGateMetrics.AuthOutcome.ERROR);
                return AssignGateResponse.rejected(AssignGateResponse.CODE_INTERNAL,
                        AssignGateResponse.ERR_AUTH_UNAVAILABLE);
            }
            Optional<String> verifiedAccount;
            try {
                verifiedAccount = authenticator.verify(accessToken);
            } catch (RuntimeException e) {
                log.error("assign-gate access_token 校验故障 zone={}: {}", zoneId, e.toString());
                authObserver.accept(AssignGateMetrics.AuthOutcome.ERROR);
                return AssignGateResponse.rejected(AssignGateResponse.CODE_INTERNAL,
                        AssignGateResponse.ERR_AUTH_UNAVAILABLE);
            }
            if (verifiedAccount == null || verifiedAccount.isEmpty() || verifiedAccount.get().isBlank()) {
                authObserver.accept(AssignGateMetrics.AuthOutcome.TOKEN_REJECTED);
                return AssignGateResponse.rejected(AssignGateResponse.CODE_AUTH_REJECTED,
                        AssignGateResponse.ERR_AUTH_REJECTED);
            }
            authObserver.accept(AssignGateMetrics.AuthOutcome.AUTHENTICATED);
            authenticatedAccount = verifiedAccount.get();
            cooldownKey = tokenCooldownKey(accessToken);
        } else if (!legacyGateLoginEnabled || queueing != null) {
            // 排队开启时必须持有有效 access_token，禁止匿名分配（否则单账号单槽、票据绑账号、重连免排队全部失效）
            authObserver.accept(AssignGateMetrics.AuthOutcome.ANONYMOUS_DENIED);
            return AssignGateResponse.rejected(AssignGateResponse.CODE_AUTH_REJECTED,
                    AssignGateResponse.ERR_AUTH_REQUIRED);
        } else {
            authObserver.accept(AssignGateMetrics.AuthOutcome.ANONYMOUS);
        }
        if (limiter != null) {
            RateLimitDecision decision = limiter.check(zoneId, clientIp, cooldownKey, RateLimiter.Scope.ASSIGN);
            if (decision.kind() == RateLimitDecision.Kind.QUEUE) {
                return AssignGateResponse.rateLimitQueueing(decision.retryAfterMs(), decision.queuePos());
            }
            if (decision.kind() == RateLimitDecision.Kind.DENY) {
                return AssignGateResponse.rejected(AssignGateResponse.CODE_RATE_LIMITED, decision.reason());
            }
        }
        List<GateNodeInfo> candidates;
        try {
            candidates = gates.listGates(zoneId);
        } catch (RuntimeException e) {
            log.error("读取 gate 目录失败，拒绝分配 zone={}", zoneId, e);
            return AssignGateResponse.rejected(AssignGateResponse.CODE_INTERNAL,
                    AssignGateResponse.ERR_GATE_DIRECTORY_UNAVAILABLE);
        }
        Optional<GateNodeInfo> picked = GatePicker.pick(zoneId, candidates, inflight);
        if (picked.isEmpty()) {
            log.warn("没有可分配的 gate zone={} 目录条目数={}", zoneId, candidates.size());
            return AssignGateResponse.rejected(AssignGateResponse.CODE_INTERNAL, AssignGateResponse.ERR_NO_GATE_AVAILABLE);
        }
        if (queueing == null) {
            return signAndRecord(zoneId, picked.get(), authenticatedAccount);
        }
        // 重连 / 顶号免排队：账号任一角色已在本区在线或重连租约内 -> 记在途占位后直接签票（票据绑定账号）
        long reconnectingPlayerId = findReconnectingPlayerBestEffort(authenticatedAccount, zoneId);
        if (reconnectingPlayerId != 0L) {
            try {
                queueing.queue().holdReconnectSlot(zoneId, reconnectingPlayerId);
            } catch (RuntimeException e) {
                log.warn("重连免排队写占位失败（继续放行） zone={} player={}: {}",
                        zoneId, Long.toUnsignedString(reconnectingPlayerId), e.toString());
            }
            onReconnectBypass.run();
            return signAndRecord(zoneId, picked.get(), authenticatedAccount);
        }
        try {
            ZoneRow zone = zones.find(zoneId).orElseThrow();
            if (queueing.queue().queueLength(zoneId) == 0
                    && queueing.queue().tryReserveFastPath(zoneId, queueing.capacity().budget(zone, candidates),
                            authenticatedAccount)) {
                return signAndRecord(zoneId, picked.get(), authenticatedAccount);
            }
            LoginQueue.Enqueued enqueued = queueing.queue().enqueue(zoneId, authenticatedAccount);
            if (enqueued.full()) {
                onQueueFull.run();
                log.error("登录排队已满，拒绝入队 zone={} total={}", zoneId, enqueued.total());
                return AssignGateResponse.rateLimitQueueing(fullRetryAfterMs.getAsLong(), -1L);
            }
            String token = queueing.tokens().sign(enqueued.queueId(), zoneId,
                    clock.millis() / 1000 + QueueTokens.MAX_AGE.toSeconds());
            return AssignGateResponse.loginQueueing(token, enqueued.rank(), enqueued.total(),
                    queueing.retryAfterMs(enqueued.rank()));
        } catch (RuntimeException e) {
            log.error("登录排队存储出错，拒绝分配 zone={}", zoneId, e);
            return AssignGateResponse.rejected(AssignGateResponse.CODE_INTERNAL, AssignGateResponse.ERR_QUEUE_UNAVAILABLE);
        }
    }

    /**
     * {@code POST /api/queue-status}（同基线 queryQueueStatus）：缺令牌 410 {@code missing_queue_token}；排队关闭 410
     * {@code queue_disabled}；先过区服准入（请求没带区时取令牌里的区——基线不带区就跳过准入）；再轮询。
     */
    public AssignGateResponse queueStatus(int zoneId, String queueToken) {
        if (queueToken == null || queueToken.isBlank()) {
            return AssignGateResponse.rejected(AssignGateResponse.CODE_QUEUE_EXPIRED,
                    AssignGateResponse.ERR_MISSING_QUEUE_TOKEN);
        }
        if (queueing == null) {
            // 同基线顺序：带了区先过准入，再报排队关闭
            if (zoneId != 0) {
                AssignGateResponse rejected = admission(zoneId);
                if (rejected != null) {
                    return rejected;
                }
            }
            return AssignGateResponse.rejected(AssignGateResponse.CODE_QUEUE_EXPIRED, AssignGateResponse.ERR_QUEUE_DISABLED);
        }
        int zone = zoneId;
        if (zone == 0) {
            Optional<QueueTokens.Claims> claims = queueing.tokens().verify(queueToken, clock.millis() / 1000);
            if (claims.isEmpty()) {
                return expired();
            }
            zone = claims.get().zoneId();
        }
        AssignGateResponse rejected = admission(zone);
        if (rejected != null) {
            return rejected;
        }
        return poll(zone, queueToken);
    }

    /**
     * 按令牌轮询：令牌验不过 / 不是这个区的 / 条目不在了 → 410 {@code queue_token_expired}；还在排 → 100（同一个令牌）；
     * 已放行 → 取走放行槽、为选好的 gate 签 gate 令牌（有效期从此刻算起）→ 0。
     */
    private AssignGateResponse poll(int zoneId, String queueToken) {
        Optional<QueueTokens.Claims> claims = queueing.tokens().verify(queueToken, clock.millis() / 1000);
        if (claims.isEmpty() || claims.get().zoneId() != zoneId) {
            return expired();
        }
        LoginQueue.Lookup lookup;
        try {
            lookup = queueing.queue().lookup(zoneId, claims.get().queueId());
        } catch (RuntimeException e) {
            log.error("登录排队轮询出错 zone={}", zoneId, e);
            return AssignGateResponse.rejected(AssignGateResponse.CODE_INTERNAL, AssignGateResponse.ERR_QUEUE_UNAVAILABLE);
        }
        return switch (lookup) {
            case LoginQueue.Admitted admitted -> {
                log.debug("排队放行取走 zone={} 等待 {} ms", zoneId, clock.millis() - admitted.enqueuedAtMs());
                yield signWithDigest(zoneId, recheckAdmittedGate(zoneId, admitted.gate()), admitted.accountDigest());
            }
            case LoginQueue.Waiting waiting -> AssignGateResponse.loginQueueing(queueToken, waiting.rank(), waiting.total(),
                    queueing.retryAfterMs(waiting.rank()));
            case LoginQueue.Expired ignored -> expired();
        };
    }

    /**
     * 排队领票时复核放行阶段选定的 gate（对齐权威主仓 loginqueue.NewAdmitSigner）：若目标 gate 已不在当前
     * 合格集合（离线、排空或达 90% 水位）则按当前目录重挑并记在途票；目录读不到或无候选时照签原放行 gate。
     */
    private GateNodeInfo recheckAdmittedGate(int zoneId, GateNodeInfo admitted) {
        List<GateNodeInfo> live;
        try {
            live = gates.listGates(zoneId);
        } catch (RuntimeException e) {
            log.warn("排队领票复核读 gate 目录失败，沿用原放行 gate zone={} node={}: {}",
                    zoneId, admitted.getNodeId(), e.toString());
            return admitted;
        }
        if (live == null || live.isEmpty()) {
            return admitted;
        }
        List<GateNodeInfo> eligible = GatePicker.eligible(zoneId, live);
        for (GateNodeInfo candidate : eligible) {
            if (candidate.getNodeId() == admitted.getNodeId()) {
                return candidate;
            }
        }
        Optional<GateNodeInfo> repicked = GatePicker.pick(zoneId, live, inflight);
        if (repicked.isEmpty()) {
            return admitted;
        }
        if (inflight != null) {
            inflight.record(repicked.get().getNodeId());
        }
        log.info("排队领票复核重挑 gate zone={} old_node={} new_node={}",
                zoneId, admitted.getNodeId(), repicked.get().getNodeId());
        return repicked.get();
    }

    /** 令牌冷却键：{@code tok:} + SHA-256 前 16 字节十六进制（不把令牌原文放进内存键）。 */
    public static String tokenCooldownKey(String accessToken) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(accessToken.getBytes(StandardCharsets.UTF_8));
            return "tok:" + HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 区服准入：放行回 null，否则回拒绝应答。 */
    private AssignGateResponse admission(int zoneId) {
        Optional<ZoneRow> zone;
        try {
            zone = zones.find(zoneId);
        } catch (RuntimeException e) {
            // 区服表读不到：fail-closed（同基线 zone_admission_unavailable）
            log.error("读取区服目录失败，拒绝分配 zone={}", zoneId, e);
            return AssignGateResponse.rejected(AssignGateResponse.CODE_INTERNAL,
                    AssignGateResponse.ERR_ZONE_ADMISSION_UNAVAILABLE);
        }
        if (zone.isEmpty()) {
            return AssignGateResponse.rejected(AssignGateResponse.CODE_ZONE_NOT_FOUND, AssignGateResponse.ERR_ZONE_NOT_FOUND);
        }
        return switch (zone.get().status()) {
            case MAINTENANCE -> AssignGateResponse.rejected(AssignGateResponse.CODE_ZONE_UNAVAILABLE,
                    AssignGateResponse.ERR_ZONE_MAINTENANCE);
            case CLOSED -> AssignGateResponse.rejected(AssignGateResponse.CODE_ZONE_UNAVAILABLE,
                    AssignGateResponse.ERR_ZONE_CLOSED);
            // 同基线：白名单不参与准入（assign-gate 的 account 未经认证，按它放行等于谁都能进），一律未开放
            case PREVIEW -> AssignGateResponse.rejected(AssignGateResponse.CODE_ZONE_UNAVAILABLE,
                    AssignGateResponse.ERR_ZONE_NOT_OPEN);
            case OPEN -> null;
        };
    }

    private long findReconnectingPlayerBestEffort(String account, int zoneId) {
        if (account == null || account.isBlank()) {
            return 0L;
        }
        try {
            return reconnectingLookup.find(account, zoneId);
        } catch (RuntimeException e) {
            log.warn("查询重连免排队失败（按新登录继续） zone={}: {}", zoneId, e.toString());
            return 0L;
        }
    }

    private AssignGateResponse signAndRecord(int zoneId, GateNodeInfo gate, String account) {
        AssignGateResponse resp = signWithDigest(zoneId, gate, GateTokenIssuer.ticketAccountDigest(account));
        if (inflight != null) {
            inflight.record(gate.getNodeId());
        }
        return resp;
    }

    private AssignGateResponse signWithDigest(int zoneId, GateNodeInfo gate, ByteString accountDigest) {
        IssuedGateToken token = issuer.issueWithAccountDigest(gate.getNodeId(), zoneId, accountDigest);
        log.debug("已分配 gate zone={} node={} 在线={}", zoneId, gate.getNodeId(), Integer.toUnsignedLong(gate.getPlayerCount()));
        return AssignGateResponse.admitted(gate.getClientHost(), gate.getClientPort(), gate.getClientWsUrl(),
                token.payload().toByteArray(), token.signature().toByteArray(), token.deadlineEpochSec());
    }

    private static AssignGateResponse expired() {
        return AssignGateResponse.rejected(AssignGateResponse.CODE_QUEUE_EXPIRED, AssignGateResponse.ERR_QUEUE_TOKEN_EXPIRED);
    }
}
