package com.game.scene.afkpass;

import static com.game.scene.world.SceneMessageIds.tip;

import com.game.player.store.state.HostedRecapState;
import com.game.proto.AckHostedRecapRequest;
import com.game.proto.AckHostedRecapResponse;
import com.game.proto.AfkPassInfo;
import com.game.proto.AfkPassPlanView;
import com.game.proto.BuyAfkPassRequest;
import com.game.proto.BuyAfkPassResponse;
import com.game.proto.GetAfkPassResponse;
import com.game.proto.GmSetAfkPassRequest;
import com.game.proto.GmSetAfkPassResponse;
import com.game.proto.HostedRecapSummary;
import com.game.proto.SetAfkPassSettingsRequest;
import com.game.proto.SetAfkPassSettingsResponse;
import com.game.scene.audit.AssetAudit;
import com.game.scene.bag.BagFeature;
import com.game.scene.bag.BagService;
import com.game.scene.currency.CurrencyService;
import com.game.scene.player.Bag;
import com.game.scene.player.BagType;
import com.game.scene.player.PlayerBags;
import com.game.scene.player.PlayerTravelPass;
import com.game.scene.player.Wallet;
import com.game.scene.world.SceneClock;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.table.AfkPassErrorTip;
import com.game.table.CommonErrorTip;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 挂机月卡服务（{@code SceneAfkPassClientPlayer} 430–432；对齐 C++ {@code AfkPassSystem}）。
 *
 * <p>特性与 2026-11-22 收口约束：
 * <ul>
 *   <li>{@code BuyAfkPass} 与 {@code GmSetAfkPass} 共用全局可写门禁（冻结/交接/退场一律拒返 {@code kAfkPassFrozen(32003)}）；</li>
 *   <li>{@code BuyAfkPass} 按 {@code client_request_id} 去重（内存 64 条环缓冲 + 存档列 {@code afk_pass_last_req_id}）、
 *       报价校验（32000）、上限校验（32002）、经 {@link CurrencyService} 扣币（32001）并立即触发关键进度存盘；</li>
 *   <li>Redis 投影（{@code <ns>:player:afk_pass:<playerId>}）仅在确认写成功后才推进 {@code confirmedSeq}，
 *       失败的 SET 与 DEL 在加载、存盘提交及 60s 托管心跳中自动自愈，不留脏键。</li>
 * </ul>
 */
public final class AfkPassService {

    private static final Logger log = LoggerFactory.getLogger(AfkPassService.class);

    public static final int INVALID_PARAMETER = CommonErrorTip.common_error.kInvalidParameter_VALUE;
    public static final int PRICE_CHANGED = AfkPassErrorTip.afk_pass_error.kAfkPassPriceChanged_VALUE;
    public static final int CURRENCY_NOT_ENOUGH = AfkPassErrorTip.afk_pass_error.kAfkPassCurrencyNotEnough_VALUE;
    public static final int STACK_LIMIT = AfkPassErrorTip.afk_pass_error.kAfkPassStackLimit_VALUE;
    public static final int FROZEN = AfkPassErrorTip.afk_pass_error.kAfkPassFrozen_VALUE;
    public static final int UNAVAILABLE = AfkPassErrorTip.afk_pass_error.kAfkPassUnavailable_VALUE;
    public static final int BAG_FULL = AfkPassErrorTip.afk_pass_error.kAfkPassBagFull_VALUE;
    public static final int PLAN_INVALID = AfkPassErrorTip.afk_pass_error.kAfkPassPlanInvalid_VALUE;

    /** Redis 投影异步写接口（成功完成返回 true，失败或异常视为未确认，后续自愈重发）。 */
    public interface ProjectionSink {
        CompletionStage<Boolean> set(long playerId, long expiresAtSec, Duration ttl);
        CompletionStage<Boolean> delete(long playerId);

        ProjectionSink NOOP = new ProjectionSink() {
            @Override public CompletionStage<Boolean> set(long playerId, long expiresAtSec, Duration ttl) {
                return CompletableFuture.completedFuture(true);
            }
            @Override public CompletionStage<Boolean> delete(long playerId) {
                return CompletableFuture.completedFuture(true);
            }
        };
    }

    private final AfkPassTables tables;
    private final CurrencyService currency;
    private final SceneClock clock;
    private final ProjectionSink projection;
    private final Executor logicExecutor;
    private volatile BagService bags;
    private volatile java.util.function.LongFunction<ScenePlayer> playerLookup;

    public AfkPassService withBags(BagService bags) {
        this.bags = bags;
        return this;
    }

    public AfkPassService bindPlayerLookup(java.util.function.LongFunction<ScenePlayer> lookup) {
        this.playerLookup = Objects.requireNonNull(lookup, "lookup");
        return this;
    }

    public AfkPassService(AfkPassTables tables, CurrencyService currency, SceneClock clock) {
        this(tables, currency, clock, ProjectionSink.NOOP, Runnable::run);
    }

    public AfkPassService(AfkPassTables tables, CurrencyService currency, SceneClock clock,
                          ProjectionSink projection, Executor logicExecutor) {
        this.tables = Objects.requireNonNull(tables, "tables");
        this.currency = Objects.requireNonNull(currency, "currency");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.projection = projection == null ? ProjectionSink.NOOP : projection;
        this.logicExecutor = logicExecutor == null ? Runnable::run : logicExecutor;
    }

    private long nowSeconds() {
        return Math.floorDiv(clock.epochMillis(), 1000L);
    }

    /** 430 GetAfkPass：只读查询月卡状态与当前报价。 */
    public GetAfkPassResponse getInfo(ScenePlayer player) {
        return GetAfkPassResponse.newBuilder()
                .setErrorMessage(tip(0))
                .setInfo(buildInfo(player, nowSeconds()))
                .build();
    }

    /** 431 BuyAfkPass：支持多套餐（30天月卡/90天季享卡）+ 开卡一次性绑定道具/头像框原子直赠 + 满包零扣费防呆。 */
    public BuyAfkPassResponse buy(SceneWorld world, ScenePlayer player, BuyAfkPassRequest req) {
        return buy(world, player, req, null);
    }

    public BuyAfkPassResponse buy(SceneWorld world, ScenePlayer player, BuyAfkPassRequest req, BagFeature bagView) {
        long nowSec = nowSeconds();
        long reqId = req.getClientRequestId();
        if (reqId == 0) {
            return buyError(INVALID_PARAMETER);
        }
        var ledger = player.clientRequestLedger();
        if (!ledger.isValid()) {
            return buyError(UNAVAILABLE);
        }
        var fingerprint = com.game.scene.player.PlayerClientRequestLedger.fingerprint(
                req.toBuilder().clearClientRequestId().build());
        var check = ledger.check(reqId, com.game.scene.player.PlayerClientRequestLedger.KIND_BUY_AFK_PASS, fingerprint);
        if (check.verdict() == com.game.scene.player.PlayerClientRequestLedger.Verdict.REPLAY) {
            return BuyAfkPassResponse.newBuilder()
                    .setErrorMessage(tip(0))
                    .setInfo(buildInfo(player, nowSec))
                    .setReplayed(true)
                    .build();
        }
        if (check.verdict() == com.game.scene.player.PlayerClientRequestLedger.Verdict.MISMATCH) {
            return buyError(INVALID_PARAMETER);
        }
        if (player.hasAfkPassRequest(reqId)) {
            return BuyAfkPassResponse.newBuilder()
                    .setErrorMessage(tip(0))
                    .setInfo(buildInfo(player, nowSec))
                    .setReplayed(true)
                    .build();
        }
        if (!isPlayerMutable(world, player)) {
            return buyError(FROZEN);
        }
        if (tables.rule() == null) {
            return buyError(UNAVAILABLE);
        }
        AfkPassTables.Rule rule = tables.plan(req.getPlanId());
        if (rule == null) {
            return buyError(PLAN_INVALID);
        }
        int expectedDays = req.getExpectedPeriodDays();
        if (req.getExpectedCurrencyType() != rule.priceCurrencyType()
                || req.getExpectedPrice() != rule.price()
                || (expectedDays != 0 && expectedDays != rule.periodDays())) {
            return BuyAfkPassResponse.newBuilder()
                    .setErrorMessage(tip(PRICE_CHANGED))
                    .setInfo(buildInfo(player, nowSec))
                    .build();
        }
        long before = player.afkPassExpiresAt();
        OptionalLong afterOpt = AfkPassRules.nextExpiry(before, nowSec, rule.periodDays(), rule.maxRemainingDays());
        if (afterOpt.isEmpty()) {
            return buyError(STACK_LIMIT);
        }
        if (player.wallet().balance(rule.priceCurrencyType()) < rule.price()) {
            return buyError(CURRENCY_NOT_ENOUGH);
        }
        // 直赠的纪念头像框先在副本上记一遍，记得进去再收钱；记不进去就是游历手记存档坏了
        PlayerTravelPass candidatePass = player.travelPass().copy();
        if (!candidatePass.grantBonusFrame(rule.planId(), rule.bonusFrameKey())) {
            log.error("[AfkPass] purchase refused: bonus frame cannot be recorded in the travel pass player_id={} plan_id={} bonus_frame_key={}",
                    Long.toUnsignedString(player.playerId()), rule.planId(), rule.bonusFrameKey());
            return buyError(UNAVAILABLE);
        }

        // 先规划开卡一次性绑定直赠道具，满包直接拒回（零扣费、零副作用）。
        PlayerBags candidateBags = null;
        List<Bag.Written> written = List.of();
        BagService bagSvc = this.bags;
        boolean hasBonusItem = rule.bonusItemId() != 0 && rule.bonusItemCount() > 0;
        if (hasBonusItem && bagSvc != null) {
            candidateBags = PlayerBags.restore(player.bags().toState());
            candidateBags.normalize(bagSvc.tables());
            Bag.AddResult addRes = bagSvc.prepareEquipmentGrant(
                    player, candidateBags, Map.of(rule.bonusItemId(), (long) rule.bonusItemCount()), true);
            if (!addRes.ok()) {
                int tipId = addRes.tip() == Bag.NO_SPACE ? BAG_FULL
                        : addRes.tip() == BagService.REFUSED && player.frozen() ? FROZEN : UNAVAILABLE;
                return buyError(tipId);
            }
            written = addRes.written();
        }

        Wallet.Change deducted = currency.deduct(player, rule.priceCurrencyType(), rule.price(),
                AssetAudit.Reason.AFK_PASS_BUY, reqId);
        if (!deducted.ok()) {
            int tipId = deducted.tipId() == Wallet.FROZEN ? FROZEN : CURRENCY_NOT_ENOUGH;
            return buyError(tipId);
        }

        if (candidateBags != null) {
            player.bags().commitPrepared(candidateBags);
            String extra = "{\"source\":\"afk_pass_bonus\",\"plan_id\":" + rule.planId() + "}";
            bagSvc.auditEquipment(player, List.of(), written, AssetAudit.Reason.AFK_PASS_BONUS_GRANT, reqId, extra);
        }
        player.travelPass().replaceFrom(candidatePass);

        long after = afterOpt.getAsLong();
        player.setAfkPassExpiresAt(after);
        player.recordAfkPassRequest(reqId);
        ledger.remember(com.game.player.store.state.ClientRequestRecordState.newBuilder()
                .setKey(reqId)
                .setKind(com.game.scene.player.PlayerClientRequestLedger.KIND_BUY_AFK_PASS)
                .setFingerprint(fingerprint));
        world.requestKeyProgressSave(player);
        log.info("[AfkPass] metric=afk_pass_bought player_id={} plan_id={} expires_before={} expires_after={} price={} currency_type={} client_request_id={}",
                Long.toUnsignedString(player.playerId()), rule.planId(), before, after, rule.price(), rule.priceCurrencyType(),
                Long.toUnsignedString(reqId));
        BuyAfkPassResponse.Builder resp = BuyAfkPassResponse.newBuilder()
                .setErrorMessage(tip(0))
                .setInfo(buildInfo(player, nowSec))
                .setReplayed(false);
        if (hasBonusItem && bagView != null) {
            resp.setBag(bagView.snapshot(player, BagType.INVENTORY));
        }
        return resp.build();
    }

    /** 432 GmSetAfkPass：dev/test 专用设定剩余时长（0 = 清除）。 */
    public GmSetAfkPassResponse gmSet(SceneWorld world, ScenePlayer player, GmSetAfkPassRequest req) {
        long remaining = Integer.toUnsignedLong(req.getRemainingSeconds());
        if (remaining > AfkPassRules.GM_MAX_REMAINING_SECONDS) {
            return GmSetAfkPassResponse.newBuilder().setErrorMessage(tip(INVALID_PARAMETER)).build();
        }
        if (!isPlayerMutable(world, player)) {
            return GmSetAfkPassResponse.newBuilder().setErrorMessage(tip(FROZEN)).build();
        }
        long nowSec = nowSeconds();
        long before = player.afkPassExpiresAt();
        long after = AfkPassRules.gmExpiry(nowSec, remaining);
        player.setAfkPassExpiresAt(after);
        world.requestKeyProgressSave(player);
        log.info("[AfkPass] metric=afk_pass_gm_set player_id={} expires_before={} expires_after={} remaining_seconds={}",
                Long.toUnsignedString(player.playerId()), before, after, remaining);
        return GmSetAfkPassResponse.newBuilder()
                .setErrorMessage(tip(0))
                .setInfo(buildInfo(player, nowSec))
                .build();
    }

    /** 522 SetAfkPassSettings：修改离线托管偏好设置（例如离队/解散自动回主城安全区）。 */
    public SetAfkPassSettingsResponse setSettings(SceneWorld world, ScenePlayer player, SetAfkPassSettingsRequest req) {
        if (!isPlayerMutable(world, player)) {
            return SetAfkPassSettingsResponse.newBuilder().setErrorMessage(tip(FROZEN)).build();
        }
        long nowSec = nowSeconds();
        HostedRecapState current = player.hostedRecap();
        boolean desired = req.getAutoReturnCityOnTeamEnd();
        if (current.getAutoReturnCityOnTeamEnd() != desired) {
            player.setHostedRecap(current.toBuilder().setAutoReturnCityOnTeamEnd(desired).build());
            world.requestKeyProgressSave(player);
            log.info("[AfkPass] metric=afk_pass_settings_updated player_id={} auto_return_city={}",
                    Long.toUnsignedString(player.playerId()), desired ? 1 : 0);
        }
        return SetAfkPassSettingsResponse.newBuilder()
                .setErrorMessage(tip(0))
                .setInfo(buildInfo(player, nowSec))
                .build();
    }

    /** 523 AckHostedRecap：按 started_at 幂等确认已阅离线托管收获简报，仅清除简报计数器并保留偏好设置。 */
    public AckHostedRecapResponse ackHostedRecap(SceneWorld world, ScenePlayer player, AckHostedRecapRequest req) {
        if (!isPlayerMutable(world, player)) {
            return AckHostedRecapResponse.newBuilder().setErrorMessage(tip(FROZEN)).build();
        }
        long nowSec = nowSeconds();
        HostedRecapState current = player.hostedRecap();
        long requestedStart = req.getStartedAt();
        if (current.getPendingAck() && (requestedStart == 0L || current.getStartedAt() == requestedStart)) {
            long ackedStart = current.getStartedAt();
            player.setHostedRecap(clearRecapFields(current).build());
            world.requestKeyProgressSave(player);
            log.info("[AfkPass] metric=afk_hosted_recap_acked player_id={} started_at={}",
                    Long.toUnsignedString(player.playerId()), Long.toUnsignedString(ackedStart));
        }
        return AckHostedRecapResponse.newBuilder()
                .setErrorMessage(tip(0))
                .setInfo(buildInfo(player, nowSec))
                .build();
    }

    /** 离线托管会话启动：若已有进行中会话（跨节点托管落点/排空迁移）则沿用原起点与累计，不丢历史收益。 */
    public static void onHostingStarted(SceneWorld world, ScenePlayer player, long nowSec) {
        if (player == null) {
            return;
        }
        HostedRecapState current = player.hostedRecap();
        if (current.getStartedAt() != 0L && current.getEndedAt() == 0L) {
            return;
        }
        HostedRecapState next = clearRecapFields(current)
                .setStartedAt(nowSec != 0L ? nowSec : 1L)
                .build();
        player.setHostedRecap(next);
        if (world != null && isPlayerMutable(world, player)) {
            world.requestKeyProgressSave(player);
        }
    }

    /** 战斗结算同帧汇总离线托管真实入账收益（零额外免费产出；与资产同事务落盘）。 */
    public static void recordHostedBattleSettlement(ScenePlayer player, boolean won, long expGained,
                                                    long silverGained, int itemCount, long nowSec) {
        if (player == null || player.connectionLostHold() == null || !player.connectionLostHold().hostingStarted()) {
            return;
        }
        HostedRecapState current = player.hostedRecap();
        HostedRecapState.Builder b = (current.getStartedAt() == 0L || current.getEndedAt() != 0L)
                ? clearRecapFields(current).setStartedAt(nowSec != 0L ? nowSec : 1L)
                : current.toBuilder();
        b.setBattleCount(saturatingAddInt(b.getBattleCount(), 1));
        if (won) {
            b.setWinCount(saturatingAddInt(b.getWinCount(), 1));
        }
        if (expGained > 0L) {
            b.setExpGained(saturatingAddLong(b.getExpGained(), expGained));
        }
        if (silverGained > 0L) {
            b.setSilverGained(saturatingAddLong(b.getSilverGained(), silverGained));
        }
        if (itemCount > 0) {
            b.setItemCount(saturatingAddInt(b.getItemCount(), itemCount));
        }
        player.setHostedRecap(b.build());
    }

    /** 离线托管结束（玩家重连接回或托管到期退出）：封账 ended_at 并置 pending_ack=true。 */
    public static void onHostingEnded(SceneWorld world, ScenePlayer player, long nowSec, boolean requestSave) {
        if (player == null) {
            return;
        }
        HostedRecapState current = player.hostedRecap();
        if (current.getStartedAt() == 0L || current.getEndedAt() != 0L) {
            return;
        }
        long endedAt = Long.compareUnsigned(nowSec, current.getStartedAt()) >= 0 ? nowSec : current.getStartedAt();
        player.setHostedRecap(current.toBuilder()
                .setEndedAt(endedAt)
                .setPendingAck(true)
                .build());
        if (requestSave && world != null && isPlayerMutable(world, player)) {
            world.requestKeyProgressSave(player);
        }
    }

    private static HostedRecapState.Builder clearRecapFields(HostedRecapState current) {
        return current.toBuilder()
                .setStartedAt(0L)
                .setEndedAt(0L)
                .setBattleCount(0)
                .setWinCount(0)
                .setExpGained(0L)
                .setSilverGained(0L)
                .setItemCount(0)
                .setPendingAck(false);
    }

    private static int saturatingAddInt(int base, int delta) {
        long sum = Integer.toUnsignedLong(base) + Integer.toUnsignedLong(delta);
        return sum >= 0xFFFF_FFFFL ? 0xFFFF_FFFF : (int) sum;
    }

    private static long saturatingAddLong(long base, long delta) {
        if (delta <= 0L) {
            return base;
        }
        long sum = base + delta;
        return Long.compareUnsigned(sum, base) < 0 ? -1L : sum;
    }

    /** 进场加载完成后按已提交存档值重建 Redis 投影（纠正残留或回档脏键）。 */
    public void onPlayerLoaded(ScenePlayer player) {
        long expiresAt = player.afkPassExpiresAt();
        long seq = player.initAfkPassProjection(expiresAt);
        sendProjection(player, expiresAt, seq, nowSeconds(), "loaded");
    }

    /** 在线存盘提交确认后同步 Redis 投影；若上次未确认，即使到期值未变也自动补发自愈。 */
    public void onSaveCommitted(ScenePlayer player, long committedExpiresAtSec) {
        if (!player.needsAfkPassProjectionSync(committedExpiresAtSec)) {
            return;
        }
        long seq = player.nextAfkPassProjectionSeq(committedExpiresAtSec);
        sendProjection(player, committedExpiresAtSec, seq, nowSeconds(), "committed");
    }

    /** 离线托管 60s 心跳周期刷新 Redis 投影（有效月卡补写防丢键；未确认的 DEL 补发清脏键）。 */
    public void refreshProjection(ScenePlayer player) {
        long nowSec = nowSeconds();
        long committed = player.committedAfkPassExpiresAt();
        boolean active = AfkPassRules.projectionIsSet(committed, nowSec);
        if (!active && !player.hasUnconfirmedAfkPassProjection()) {
            return;
        }
        long seq = player.nextAfkPassProjectionSeq(committed);
        sendProjection(player, committed, seq, nowSec, "hosted_refresh");
    }

    public AfkPassInfo buildInfo(ScenePlayer player, long nowSec) {
        long expiresAt = player.afkPassExpiresAt();
        boolean active = AfkPassRules.isActive(expiresAt, nowSec);
        int weeklyQuota = AfkPassRules.weeklyFreeTrialQuota(active);
        int weeklyUsed = active
                ? Math.min(weeklyQuota, player.appearance().lightCardTrialUsedForWeek(AfkPassRules.utc8Monday05WeekStartMs(nowSec * 1000L)))
                : 0;
        HostedRecapState recap = player.hostedRecap();
        AfkPassInfo.Builder b = AfkPassInfo.newBuilder()
                .setExpiresAt(expiresAt)
                .setServerNow(nowSec)
                .setAutoReturnCityOnTeamEnd(recap.getAutoReturnCityOnTeamEnd())
                .setUnlockedLoadoutSlots(AfkPassRules.unlockedLoadoutSlots(active))
                .setStage2TradableEnabled(false) // 2026-12-07 官方 95:5 收口：轻享卡专注纯便利，不再作为搬砖可交易门票
                .setMarketListingLimit(AfkPassRules.marketListingLimit(active))
                .setStallDurationHours(AfkPassRules.stallDurationHours(active))
                .setWeeklyFreeTrialQuota(weeklyQuota)
                .setWeeklyFreeTrialUsed(weeklyUsed);
        if (recap.getStartedAt() != 0L) {
            b.setHostedRecap(HostedRecapSummary.newBuilder()
                    .setStartedAt(recap.getStartedAt())
                    .setEndedAt(recap.getEndedAt())
                    .setBattleCount(recap.getBattleCount())
                    .setWinCount(recap.getWinCount())
                    .setExpGained(recap.getExpGained())
                    .setSilverGained(recap.getSilverGained())
                    .setItemCount(recap.getItemCount())
                    .setPendingAck(recap.getPendingAck()));
        }
        AfkPassTables.Rule rule = tables.rule();
        if (rule != null) {
            b.setPriceCurrencyType(rule.priceCurrencyType())
                    .setPrice(rule.price())
                    .setPeriodDays(rule.periodDays())
                    .setMaxRemainingDays(rule.maxRemainingDays())
                    .setRemindBeforeHours(rule.remindBeforeHours())
                    .setBalance(player.wallet().balance(rule.priceCurrencyType()));
        }
        for (AfkPassTables.Rule p : tables.plans()) {
            b.addPlans(AfkPassPlanView.newBuilder()
                    .setPlanId(p.planId())
                    .setPeriodDays(p.periodDays())
                    .setPriceCurrencyType(p.priceCurrencyType())
                    .setPrice(p.price())
                    .setBonusItemId(p.bonusItemId())
                    .setBonusItemCount(p.bonusItemCount())
                    .setBonusFrameKey(p.bonusFrameKey())
                    .setIconKey(p.iconKey()));
        }
        return b.build();
    }

    private void sendProjection(ScenePlayer player, long expiresAtSec, long seq, long nowSec, String reason) {
        long playerId = player.playerId();
        long ownerEpoch = player.ownerEpoch();
        long instanceId = player.instanceId();
        java.util.function.LongFunction<ScenePlayer> lookup = this.playerLookup;
        // 仅在独立单测未装配 SceneWorld 时保留当前实例兜底；生产路径只捕获不可变身份值，禁止跨线程传播可变 ScenePlayer。
        ScenePlayer unboundFallback = lookup == null ? player : null;
        boolean set = AfkPassRules.projectionIsSet(expiresAtSec, nowSec);
        CompletionStage<Boolean> future;
        try {
            if (set) {
                long ttlSec = AfkPassRules.projectionTtlSeconds(expiresAtSec, nowSec);
                future = projection.set(playerId, expiresAtSec, Duration.ofSeconds(Math.max(1L, ttlSec)));
            } else {
                future = projection.delete(playerId);
            }
        } catch (RuntimeException e) {
            log.warn("[AfkPass] projection sync threw player_id={} op={} reason={}",
                    Long.toUnsignedString(playerId), set ? "set" : "del", reason, e);
            return;
        }
        future.whenComplete((ok, err) -> {
            if (err != null || !Boolean.TRUE.equals(ok)) {
                log.warn("[AfkPass] projection sync failed player_id={} op={} seq={} reason={}",
                        Long.toUnsignedString(playerId), set ? "set" : "del", seq, reason, err);
                return;
            }
            try {
                logicExecutor.execute(() -> {
                    ScenePlayer current = lookup != null ? lookup.apply(playerId) : unboundFallback;
                    if (current == null || current.instanceId() != instanceId || current.ownerEpoch() != ownerEpoch) {
                        log.debug("[AfkPass] stale projection confirmation dropped player_id={} epoch={} seq={}",
                                Long.toUnsignedString(playerId), ownerEpoch, seq);
                        return;
                    }
                    current.confirmAfkPassProjection(seq);
                });
            } catch (java.util.concurrent.RejectedExecutionException stopped) {
                log.debug("[AfkPass] projection confirmation dropped during shutdown player_id={} seq={}",
                        Long.toUnsignedString(playerId), seq);
            }
        });
    }

    private static boolean isPlayerMutable(SceneWorld world, ScenePlayer player) {
        return player != null && !player.frozen() && !world.switchInFlight(player) && player.ownerEpoch() > 0;
    }

    private static BuyAfkPassResponse buyError(int tipId) {
        return BuyAfkPassResponse.newBuilder().setErrorMessage(tip(tipId)).build();
    }
}
