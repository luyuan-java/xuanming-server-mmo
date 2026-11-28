package com.game.match.jianghu;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.match.dispatch.MatchMethodHandler;
import com.game.match.dispatch.MatchMethods;
import com.game.match.jianghu.JianghuDuelStore.CreateResult;
import com.game.match.jianghu.JianghuDuelStore.CreateStatus;
import com.game.match.jianghu.JianghuDuelStore.GrudgeApplyResult;
import com.game.match.jianghu.JianghuDuelStore.InviteRecord;
import com.game.proto.JianghuDuelBattleContext;
import com.game.proto.TipInfoMessage;
import com.game.proto.chat.PublishSystemWorldNoticeRequest;
import com.game.proto.chat.SystemWorldNoticeTemplate;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.ConfirmJianghuDuelMemberRequest;
import com.game.proto.match.ConfirmJianghuDuelMemberResponse;
import com.game.proto.match.CreateJianghuDuelInviteRequest;
import com.game.proto.match.CreateJianghuDuelInviteResponse;
import com.game.proto.match.DismissJianghuGrudgeRequest;
import com.game.proto.match.DismissJianghuGrudgeResponse;
import com.game.proto.match.JianghuDuelInviteState;
import com.game.proto.match.JianghuDuelInviteView;
import com.game.proto.match.JianghuDuelMemberView;
import com.game.proto.match.JianghuGrudgeEntry;
import com.game.proto.match.JianghuWritTier;
import com.game.proto.match.ListJianghuGrudgesRequest;
import com.game.proto.match.ListJianghuGrudgesResponse;
import com.game.proto.match.MatchMode;
import com.game.proto.match.RespondJianghuDuelInviteRequest;
import com.game.proto.match.RespondJianghuDuelInviteResponse;
import com.game.table.CommonErrorTip;
import com.game.table.JianghuErrorTip;
import com.game.table.JianghuRuleTable;
import com.game.table.MatchErrorTip;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 江湖恩怨与天墉生死状一期 match 侧领域服务（Java 双版对账，行为与 Go {@code go/match/internal/logic/jianghu_duel_logic.go} 严格一致）。
 *
 * <p>核心契约：
 * <ul>
 *   <li>1V1 单人直发目标确认；2-5V2-5 两阶段全员 30 秒确认，任意队员拒绝/超时/变动整单 0 扣费作废；</li>
 *   <li>严守拉黑拦截、闭关免战开关（全员互为好友可绕过）、同目标 5 分钟冷却与单日 20 次未成局上限（成局返还次数）；</li>
 *   <li>全部战书、冷却、每日计数与个人恩怨录经 {@link JianghuDuelStore} 落 SQL，开战 RPC 严守在锁/事务外执行；</li>
 *   <li>战果不触碰任何排位 Elo，按 {@code (player_id, owner_revision, peer_player_id)} 隔离个人恩怨录（至多 50 宿敌 × 20 战报），
 *       支持宿敌 ≥3 连胜 / 终结连胜高光全服播报与单向一笔勾销（再战自动重现）。</li>
 * </ul>
 */
public final class JianghuDuelService {

    private static final Logger log = LoggerFactory.getLogger(JianghuDuelService.class);

    public static final int MAX_TEAM_SIZE = 5;
    public static final int MAX_RIVALS = 50;
    public static final int MAX_LOGS_PER_RIVAL = 20;

    public record SocialRelationCheck(boolean hasAnyBlock, boolean allAreFriends) {
    }

    public record EligibilityCheck(boolean selfRefusesStrangers, boolean targetRefusesStrangers,
                                   boolean payerSufficientFee, boolean payerSilverFeePending) {
        public EligibilityCheck(boolean selfRefusesStrangers, boolean targetRefusesStrangers, boolean payerSufficientFee) {
            this(selfRefusesStrangers, targetRefusesStrangers, payerSufficientFee, false);
        }
    }

    public record GuildSummary(long guildId, String guildName) {
        public static final GuildSummary NONE = new GuildSummary(0L, "");
    }

    /** 跨服务只读与副作用港口（遵循 Actor/边界隔离，绝不共享可变状态）。 */
    public interface Ports {
        default Optional<List<Long>> authoritativeTeamOf(long captainPlayerId) {
            return Optional.empty();
        }

        default boolean isPlayerOnline(long playerId) {
            return true;
        }

        default boolean isPlayerInBattle(long playerId) {
            return false;
        }

        default SocialRelationCheck checkSocialRelations(List<Long> sideA, List<Long> sideB) {
            return new SocialRelationCheck(false, false);
        }

        default EligibilityCheck checkSceneEligibility(List<Long> sideA, List<Long> sideB, long payerId, JianghuWritTier tier) {
            return new EligibilityCheck(false, false, true);
        }

        default String displayName(long playerId) {
            return "道友" + Long.toUnsignedString(playerId);
        }

        default GuildSummary pureGuildOf(List<Long> members) {
            return GuildSummary.NONE;
        }

        default long launchBattle(JianghuDuelInviteView invite, JianghuDuelBattleContext duelContext) {
            return 0L;
        }

        default void publishWorldNotice(PublishSystemWorldNoticeRequest request) {
        }
    }

    private record RuleSnapshot(
            boolean enabled,
            long silverWritCost,
            int goldWritItemId,
            long inviteTtlMs,
            long teamConfirmMs,
            long sameTargetCooldownMs,
            int dailyUnmatchedLimit,
            int duelRoundLimit,
            int streakHighlightThreshold) {
        static RuleSnapshot from(JianghuRuleTable row) {
            if (row == null) {
                return new RuleSnapshot(true, 500L, 3415, 60_000L, 30_000L, 300_000L, 20, 30, 3);
            }
            return new RuleSnapshot(
                    row.getEnabled() != 0,
                    row.getSilverWritCost() > 0 ? row.getSilverWritCost() : 500L,
                    row.getGoldWritItemId() > 0 ? row.getGoldWritItemId() : 3415,
                    row.getInviteTtlSec() > 0 ? row.getInviteTtlSec() * 1000L : 60_000L,
                    row.getTeamConfirmSec() > 0 ? row.getTeamConfirmSec() * 1000L : 30_000L,
                    row.getSameTargetCooldownSec() > 0 ? row.getSameTargetCooldownSec() * 1000L : 300_000L,
                    row.getDailyUnmatchedInviteLimit() > 0 ? row.getDailyUnmatchedInviteLimit() : 20,
                    row.getDuelRoundLimit() > 0 ? row.getDuelRoundLimit() : 30,
                    row.getStreakHighlightThreshold() > 0 ? row.getStreakHighlightThreshold() : 3);
        }
    }

    private final Supplier<JianghuRuleTable> ruleSupplier;
    private final Ports ports;
    private final JianghuDuelStore store;
    private final LongSupplier clockMs;
    private final LongSupplier idGenerator;

    /** 纯内存默认构造（仅用于无库单测）；生产装配请使用带 {@link JianghuDuelStore} 的 5 参构造。 */
    public JianghuDuelService(Supplier<JianghuRuleTable> ruleSupplier, Ports ports,
                              LongSupplier clockMs, LongSupplier idGenerator) {
        this(ruleSupplier, ports, JianghuDuelStore.inMemory(), clockMs, idGenerator);
    }

    public JianghuDuelService(Supplier<JianghuRuleTable> ruleSupplier, Ports ports,
                              JianghuDuelStore store, LongSupplier clockMs, LongSupplier idGenerator) {
        this.ruleSupplier = Objects.requireNonNull(ruleSupplier, "ruleSupplier");
        this.ports = Objects.requireNonNull(ports, "ports");
        this.store = Objects.requireNonNull(store, "store");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.idGenerator = idGenerator != null ? idGenerator : new AtomicLong(1000L)::incrementAndGet;
    }

    /** UTC+8 每日 05:00 游戏日键 YYYYMMDD（与 Go {@code JianghuGameDayKey} 对齐）。 */
    public static int gameDayKey(long nowMs) {
        ZonedDateTime dt = Instant.ofEpochMilli(nowMs).atOffset(ZoneOffset.ofHours(8)).minusHours(5).toZonedDateTime();
        return dt.getYear() * 10000 + dt.getMonthValue() * 100 + dt.getDayOfMonth();
    }

    public CreateJianghuDuelInviteResponse createInvite(SessionContext session, CreateJianghuDuelInviteRequest req) {
        RuleSnapshot rule = RuleSnapshot.from(ruleSupplier.get());
        if (!rule.enabled()) {
            return CreateJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuDuelDisabled_VALUE)).build();
        }
        long callerId = session != null ? session.getPlayerId() : 0L;
        if (callerId == 0L) {
            return CreateJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(CommonErrorTip.common_error.kServiceUnavailable_VALUE)).build();
        }
        long targetId = req.getTargetPlayerId();
        if (targetId == 0L || targetId == callerId) {
            return CreateJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(MatchErrorTip.match_error.kMatchChallengeSelf_VALUE)).build();
        }
        JianghuWritTier tier = req.getWritTier();
        if (tier != JianghuWritTier.JIANGHU_WRIT_TIER_SILVER && tier != JianghuWritTier.JIANGHU_WRIT_TIER_GOLD_ITEM) {
            return CreateJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuInsufficientWritOrSilver_VALUE)).build();
        }

        List<Long> sideA = resolveSide(callerId, req.getChallengerMemberIdsList());
        List<Long> sideB = resolveSide(targetId, req.getTargetMemberIdsList());
        if (sideA == null || sideB == null || sideA.size() != sideB.size() || sideA.isEmpty() || sideA.size() > MAX_TEAM_SIZE) {
            return CreateJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuTeamSizeMismatch_VALUE)).build();
        }
        Set<Long> overlapCheck = new HashSet<>(sideA);
        for (long b : sideB) {
            if (!overlapCheck.add(b)) {
                return CreateJianghuDuelInviteResponse.newBuilder()
                        .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuTeamSizeMismatch_VALUE)).build();
            }
        }
        for (long pid : overlapCheck) {
            if (ports.isPlayerInBattle(pid)) {
                return CreateJianghuDuelInviteResponse.newBuilder()
                        .setErrorMessage(tip(MatchErrorTip.match_error.kMatchChallengeTargetBusy_VALUE)).build();
            }
            if (!ports.isPlayerOnline(pid)) {
                return CreateJianghuDuelInviteResponse.newBuilder()
                        .setErrorMessage(tip(MatchErrorTip.match_error.kMatchChallengeTargetOffline_VALUE)).build();
            }
        }

        SocialRelationCheck rel = ports.checkSocialRelations(sideA, sideB);
        if (rel.hasAnyBlock()) {
            return CreateJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuBlockedByPeer_VALUE)).build();
        }
        EligibilityCheck elig = ports.checkSceneEligibility(sideA, sideB, callerId, tier);
        if (elig.payerSilverFeePending()) {
            return CreateJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuDuelSilverFeePending_VALUE)).build();
        }
        if (!elig.payerSufficientFee()) {
            return CreateJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuInsufficientWritOrSilver_VALUE)).build();
        }
        if (elig.selfRefusesStrangers() && !rel.allAreFriends()) {
            return CreateJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuSelfRefusesStrangers_VALUE)).build();
        }
        if (elig.targetRefusesStrangers() && !rel.allAreFriends()) {
            return CreateJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuTargetRefusesStrangers_VALUE)).build();
        }

        GuildSummary guildA = ports.pureGuildOf(sideA);
        GuildSummary guildB = ports.pureGuildOf(sideB);
        long nowMs = clockMs.getAsLong();

        long inviteId = idGenerator.getAsLong();
        if (inviteId == 0L) {
            return CreateJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE)).build();
        }
        InviteRecord rec = new InviteRecord();
        rec.duelInviteId = inviteId;
        rec.writTier = tier;
        rec.teamSize = sideA.size();
        rec.challengerCaptainId = callerId;
        rec.targetCaptainId = targetId;
        rec.challengerAccount = session.getAccount();
        rec.challengerRevision = session.getOwnerRevision();
        rec.sideAGuildId = guildA.guildId();
        rec.sideAGuildName = guildA.guildName();
        rec.sideBGuildId = guildB.guildId();
        rec.sideBGuildName = guildB.guildName();
        rec.createdAtMs = nowMs;
        for (long pid : sideA) {
            rec.challengers.add(JianghuDuelMemberView.newBuilder()
                    .setPlayerId(pid).setName(ports.displayName(pid)).setConfirmed(pid == callerId));
        }
        for (long pid : sideB) {
            rec.targets.add(JianghuDuelMemberView.newBuilder()
                    .setPlayerId(pid).setName(ports.displayName(pid)).setConfirmed(false));
        }
        if (rec.teamSize == 1) {
            rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_PENDING_TARGET;
            rec.expiresAtMs = nowMs + rule.inviteTtlMs();
        } else {
            rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_CHALLENGER_TEAM;
            rec.confirmDeadlineMs = nowMs + rule.teamConfirmMs();
            rec.expiresAtMs = rec.confirmDeadlineMs + rule.inviteTtlMs();
        }

        try {
            CreateResult res = store.createInvite(rec, rule.sameTargetCooldownMs(), rule.dailyUnmatchedLimit(), nowMs);
            if (res.status() == CreateStatus.SAME_TARGET_COOLDOWN) {
                return CreateJianghuDuelInviteResponse.newBuilder()
                        .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuSameTargetCooldown_VALUE)).build();
            }
            if (res.status() == CreateStatus.DAILY_LIMIT_REACHED) {
                return CreateJianghuDuelInviteResponse.newBuilder()
                        .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuDailyInviteLimitReached_VALUE)).build();
            }
            if (res.status() == CreateStatus.TARGET_BUSY) {
                return CreateJianghuDuelInviteResponse.newBuilder()
                        .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE)).build();
            }
            return CreateJianghuDuelInviteResponse.newBuilder().setInvite(res.invite().toView(nowMs)).build();
        } catch (SQLException e) {
            log.warn("[jianghu] createInvite sql failed caller={} target={}: {}",
                    Long.toUnsignedString(callerId), Long.toUnsignedString(targetId), e.getMessage());
            return CreateJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE)).build();
        }
    }

    public ConfirmJianghuDuelMemberResponse confirmMember(SessionContext session, ConfirmJianghuDuelMemberRequest req) {
        RuleSnapshot rule = RuleSnapshot.from(ruleSupplier.get());
        if (!rule.enabled()) {
            return ConfirmJianghuDuelMemberResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuDuelDisabled_VALUE)).build();
        }
        long callerId = session != null ? session.getPlayerId() : 0L;
        long nowMs = clockMs.getAsLong();
        AtomicInteger tipCode = new AtomicInteger(0);
        AtomicBoolean includeInviteOnError = new AtomicBoolean(false);
        AtomicBoolean readyToFinalize = new AtomicBoolean(false);
        InviteRecord updated;
        try {
            updated = store.mutateInvite(req.getDuelInviteId(), (rec, checkTargetBusy) -> {
                if (rec.state != JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_CHALLENGER_TEAM
                        && rec.state != JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_TARGET_TEAM) {
                    tipCode.set(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE);
                    return false;
                }
                if (rec.confirmDeadlineMs > 0 && nowMs > rec.confirmDeadlineMs) {
                    rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED;
                    tipCode.set(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE);
                    includeInviteOnError.set(true);
                    return true;
                }
                List<JianghuDuelMemberView.Builder> activeSide =
                        rec.state == JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_CHALLENGER_TEAM
                                ? rec.challengers : rec.targets;
                JianghuDuelMemberView.Builder member = null;
                for (JianghuDuelMemberView.Builder m : activeSide) {
                    if (m.getPlayerId() == callerId) {
                        member = m;
                        break;
                    }
                }
                if (member == null) {
                    tipCode.set(JianghuErrorTip.jianghu_error.kJianghuNotInviteParticipant_VALUE);
                    return false;
                }
                if (!req.getAgree()) {
                    rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED;
                    return true;
                }
                member.setConfirmed(true);
                boolean allConfirmed = activeSide.stream().allMatch(JianghuDuelMemberView.Builder::getConfirmed);
                if (!allConfirmed) {
                    return true;
                }
                if (rec.state == JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_CHALLENGER_TEAM) {
                    if (checkTargetBusy.isTargetBusy(rec.targetCaptainId, nowMs)) {
                        rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED;
                        tipCode.set(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE);
                        includeInviteOnError.set(true);
                        return true;
                    }
                    rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_PENDING_TARGET;
                    rec.confirmDeadlineMs = 0L;
                    rec.expiresAtMs = nowMs + rule.inviteTtlMs();
                    return true;
                }
                readyToFinalize.set(true);
                return true;
            }, nowMs);
        } catch (SQLException e) {
            log.warn("[jianghu] confirmMember sql failed invite={}: {}",
                    Long.toUnsignedString(req.getDuelInviteId()), e.getMessage());
            return ConfirmJianghuDuelMemberResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE)).build();
        }
        if (updated == null) {
            return ConfirmJianghuDuelMemberResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE)).build();
        }
        if (tipCode.get() != 0) {
            ConfirmJianghuDuelMemberResponse.Builder b = ConfirmJianghuDuelMemberResponse.newBuilder()
                    .setErrorMessage(tip(tipCode.get()));
            if (includeInviteOnError.get()) {
                b.setInvite(updated.toView(nowMs));
            }
            return b.build();
        }
        if (readyToFinalize.get()) {
            return finalizeMatch(updated, JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_TARGET_TEAM, rule, nowMs);
        }
        return ConfirmJianghuDuelMemberResponse.newBuilder().setInvite(updated.toView(nowMs)).build();
    }

    public RespondJianghuDuelInviteResponse respondInvite(SessionContext session, RespondJianghuDuelInviteRequest req) {
        RuleSnapshot rule = RuleSnapshot.from(ruleSupplier.get());
        if (!rule.enabled()) {
            return RespondJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuDuelDisabled_VALUE)).build();
        }
        long callerId = session != null ? session.getPlayerId() : 0L;
        long nowMs = clockMs.getAsLong();
        AtomicInteger tipCode = new AtomicInteger(0);
        AtomicBoolean includeInviteOnError = new AtomicBoolean(false);
        AtomicBoolean readyToFinalize = new AtomicBoolean(false);
        InviteRecord updated;
        try {
            updated = store.mutateInvite(req.getDuelInviteId(), (rec, ignored) -> {
                if (rec.state != JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_PENDING_TARGET) {
                    tipCode.set(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE);
                    return false;
                }
                if (rec.targetCaptainId != callerId) {
                    tipCode.set(JianghuErrorTip.jianghu_error.kJianghuNotInviteParticipant_VALUE);
                    return false;
                }
                if (rec.expiresAtMs > 0 && nowMs > rec.expiresAtMs) {
                    rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED;
                    tipCode.set(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE);
                    includeInviteOnError.set(true);
                    return true;
                }
                if (!req.getAccept()) {
                    rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_DECLINED;
                    return true;
                }
                if (session != null) {
                    rec.targetAccount = session.getAccount();
                    rec.targetRevision = session.getOwnerRevision();
                }
                for (JianghuDuelMemberView.Builder m : rec.targets) {
                    if (m.getPlayerId() == callerId) {
                        m.setConfirmed(true);
                    }
                }
                if (rec.teamSize > 1) {
                    rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_TARGET_TEAM;
                    rec.confirmDeadlineMs = nowMs + rule.teamConfirmMs();
                    rec.expiresAtMs = rec.confirmDeadlineMs;
                    return true;
                }
                readyToFinalize.set(true);
                return true;
            }, nowMs);
        } catch (SQLException e) {
            log.warn("[jianghu] respondInvite sql failed invite={}: {}",
                    Long.toUnsignedString(req.getDuelInviteId()), e.getMessage());
            return RespondJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE)).build();
        }
        if (updated == null) {
            return RespondJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE)).build();
        }
        if (tipCode.get() != 0) {
            RespondJianghuDuelInviteResponse.Builder b = RespondJianghuDuelInviteResponse.newBuilder()
                    .setErrorMessage(tip(tipCode.get()));
            if (includeInviteOnError.get()) {
                b.setInvite(updated.toView(nowMs));
            }
            return b.build();
        }
        if (readyToFinalize.get()) {
            ConfirmJianghuDuelMemberResponse matched =
                    finalizeMatch(updated, JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_PENDING_TARGET, rule, nowMs);
            RespondJianghuDuelInviteResponse.Builder out = RespondJianghuDuelInviteResponse.newBuilder();
            if (matched.hasErrorMessage()) {
                out.setErrorMessage(matched.getErrorMessage());
            }
            if (matched.hasInvite()) {
                out.setInvite(matched.getInvite());
            }
            return out.build();
        }
        return RespondJianghuDuelInviteResponse.newBuilder().setInvite(updated.toView(nowMs)).build();
    }

    public ListJianghuGrudgesResponse listGrudges(SessionContext session) {
        long playerId = session != null ? session.getPlayerId() : 0L;
        long ownerRev = session != null ? session.getOwnerRevision() : 0L;
        long nowMs = clockMs.getAsLong();
        ListJianghuGrudgesResponse.Builder out = ListJianghuGrudgesResponse.newBuilder().setServerTimeMs(nowMs);
        try {
            for (JianghuGrudgeEntry entry : store.listGrudges(playerId, ownerRev)) {
                out.addGrudges(entry.toBuilder()
                        .setPeerOnline(ports.isPlayerOnline(entry.getPeerPlayerId()))
                        .build());
            }
            LinkedHashSet<Long> queryCaptains = new LinkedHashSet<>();
            if (playerId != 0L) {
                queryCaptains.add(playerId);
                ports.authoritativeTeamOf(playerId).ifPresent(queryCaptains::addAll);
            }
            for (InviteRecord r : store.listActiveInvitesForCaptains(new ArrayList<>(queryCaptains), nowMs)) {
                if (r.containsPlayer(playerId)) {
                    out.addActiveInvites(r.toView(nowMs));
                }
            }
            return out.build();
        } catch (SQLException e) {
            log.warn("[jianghu] listGrudges sql failed player={}: {}",
                    Long.toUnsignedString(playerId), e.getMessage());
            return ListJianghuGrudgesResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE))
                    .setServerTimeMs(nowMs).build();
        }
    }

    public DismissJianghuGrudgeResponse dismissGrudge(SessionContext session, DismissJianghuGrudgeRequest req) {
        long playerId = session != null ? session.getPlayerId() : 0L;
        long ownerRev = session != null ? session.getOwnerRevision() : 0L;
        try {
            boolean found = store.dismissGrudge(playerId, ownerRev, req.getPeerPlayerId());
            if (!found) {
                return DismissJianghuGrudgeResponse.newBuilder()
                        .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuGrudgeNotFound_VALUE)).build();
            }
            return DismissJianghuGrudgeResponse.getDefaultInstance();
        } catch (SQLException e) {
            log.warn("[jianghu] dismissGrudge sql failed player={} peer={}: {}",
                    Long.toUnsignedString(playerId), Long.toUnsignedString(req.getPeerPlayerId()), e.getMessage());
            return DismissJianghuGrudgeResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE)).build();
        }
    }

    /** 消费天墉生死状终局事件（绝不触碰排位 Elo）：VOID/0 回合跳过；正常完赛幂等入账双方队长恩怨录并按阈值播报高光。 */
    public boolean applyBattleResult(BattleResultEvent event, Map<Long, Long> ownerRevs) {
        if (event == null || event.getBattleId() == 0L
                || event.getMatchMode() != MatchMode.MATCH_MODE_JIANGHU_DUEL_VALUE
                || !event.hasJianghuDuelContext()) {
            return false;
        }
        JianghuDuelBattleContext ctx = event.getJianghuDuelContext();
        RuleSnapshot rule = RuleSnapshot.from(ruleSupplier.get());
        if (event.getOutcome() == eBattleOutcome.BATTLE_OUTCOME_VOID || event.getTotalRounds() == 0) {
            // 单通道防刷银两（批 X / jianghu_duel_logic.go）：银两退还唯一由 scene JianghuService.applyDuelSettlement 执行，match 侧严禁再发退款邮件
            return false;
        }
        long finishedMs = event.getFinishedAtMs() != 0L ? event.getFinishedAtMs() : clockMs.getAsLong();
        GrudgeApplyResult res;
        try {
            res = store.applyBattleResult(event, ownerRevs, finishedMs);
        } catch (SQLException e) {
            throw new IllegalStateException("江湖生死状恩怨录入账失败 battle=" + Long.toUnsignedString(event.getBattleId()), e);
        }
        if (!res.applied()) {
            return false;
        }
        if (res.isDraw()) {
            ports.publishWorldNotice(PublishSystemWorldNoticeRequest.newBuilder()
                    .setNoticeId("jh_duel:" + Long.toUnsignedString(event.getBattleId()) + ":end")
                    .setTemplateId(SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_DRAW)
                    .setBattleId(event.getBattleId())
                    .setActorAName(ctx.getChallengerCaptainName())
                    .setActorBName(ctx.getTargetCaptainName())
                    .setTotalRounds(event.getTotalRounds())
                    .setTeamSize(ctx.getTeamSize())
                    .build());
            return true;
        }
        SystemWorldNoticeTemplate endTmpl = ctx.getWritTier() == JianghuWritTier.JIANGHU_WRIT_TIER_GOLD_ITEM_VALUE
                ? SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_WIN_GOLD
                : SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_WIN_SILVER;
        ports.publishWorldNotice(PublishSystemWorldNoticeRequest.newBuilder()
                .setNoticeId("jh_duel:" + Long.toUnsignedString(event.getBattleId()) + ":end")
                .setTemplateId(endTmpl)
                .setBattleId(event.getBattleId())
                .setActorAName(res.winnerName())
                .setActorBName(res.loserName())
                .setTotalRounds(event.getTotalRounds())
                .setTeamSize(ctx.getTeamSize())
                .build());
        if (res.winnerNewWinStreak() >= rule.streakHighlightThreshold()) {
            ports.publishWorldNotice(PublishSystemWorldNoticeRequest.newBuilder()
                    .setNoticeId("jh_duel:" + Long.toUnsignedString(event.getBattleId()) + ":streak")
                    .setTemplateId(SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_STREAK_MILESTONE)
                    .setBattleId(event.getBattleId())
                    .setActorAName(res.winnerName())
                    .setActorBName(res.loserName())
                    .setStreakCount(res.winnerNewWinStreak())
                    .setTeamSize(ctx.getTeamSize())
                    .build());
        }
        if (res.loserPrevWinStreak() >= rule.streakHighlightThreshold()) {
            ports.publishWorldNotice(PublishSystemWorldNoticeRequest.newBuilder()
                    .setNoticeId("jh_duel:" + Long.toUnsignedString(event.getBattleId()) + ":streak_break")
                    .setTemplateId(SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_STREAK_BROKEN)
                    .setBattleId(event.getBattleId())
                    .setActorAName(res.winnerName())
                    .setActorBName(res.loserName())
                    .setStreakCount(res.loserPrevWinStreak())
                    .setTeamSize(ctx.getTeamSize())
                    .build());
        }
        return true;
    }

    /** 构造 7 个注册到 {@link com.game.match.dispatch.MatchDispatcher} 的客户端/推送占位处理器。 */
    public List<MatchMethodHandler> clientHandlers() {
        return List.of(
                handler(MatchMethods.CREATE_JIANGHU_DUEL_INVITE,
                        (s, b) -> createInvite(s, CreateJianghuDuelInviteRequest.parseFrom(b)),
                        () -> CreateJianghuDuelInviteResponse.newBuilder()
                                .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE)).build()),
                handler(MatchMethods.CONFIRM_JIANGHU_DUEL_MEMBER,
                        (s, b) -> confirmMember(s, ConfirmJianghuDuelMemberRequest.parseFrom(b)),
                        () -> ConfirmJianghuDuelMemberResponse.newBuilder()
                                .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE)).build()),
                handler(MatchMethods.RESPOND_JIANGHU_DUEL_INVITE,
                        (s, b) -> respondInvite(s, RespondJianghuDuelInviteRequest.parseFrom(b)),
                        () -> RespondJianghuDuelInviteResponse.newBuilder()
                                .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE)).build()),
                handler(MatchMethods.LIST_JIANGHU_GRUDGES,
                        (s, b) -> {
                            ListJianghuGrudgesRequest.parseFrom(b);
                            return listGrudges(s);
                        },
                        () -> ListJianghuGrudgesResponse.newBuilder()
                                .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE)).build()),
                handler(MatchMethods.DISMISS_JIANGHU_GRUDGE,
                        (s, b) -> dismissGrudge(s, DismissJianghuGrudgeRequest.parseFrom(b)),
                        () -> DismissJianghuGrudgeResponse.newBuilder()
                                .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE)).build()),
                inlineNoopHandler(MatchMethods.NOTIFY_JIANGHU_DUEL_INVITE),
                inlineNoopHandler(MatchMethods.NOTIFY_JIANGHU_DUEL_STATUS));
    }

    /**
     * 先在 SQL FOR UPDATE 行锁内原子抢占 {@code MATCHED} 终态并释放锁，再在锁外调用 {@link Ports#launchBattle}，
     * 杜绝持锁做跨服务网络 I/O 及并发拒战/超时与已发房竞态（对齐 Go {@code finalizeMatchFromInvite}）。
     */
    private ConfirmJianghuDuelMemberResponse finalizeMatch(
            InviteRecord rec, JianghuDuelInviteState expectedState, RuleSnapshot rule, long nowMs) {
        AtomicBoolean claimed = new AtomicBoolean(false);
        InviteRecord claimedRec;
        try {
            claimedRec = store.mutateInvite(rec.duelInviteId, (cur, ignored) -> {
                if (cur.state != expectedState) {
                    return false;
                }
                if (cur.confirmDeadlineMs > 0 && nowMs > cur.confirmDeadlineMs) {
                    return false;
                }
                if (cur.expiresAtMs > 0 && nowMs > cur.expiresAtMs) {
                    return false;
                }
                cur.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_MATCHED;
                cur.confirmDeadlineMs = 0L;
                claimed.set(true);
                return true;
            }, nowMs);
        } catch (SQLException e) {
            log.warn("[jianghu] finalizeMatch claim sql failed invite={}: {}",
                    Long.toUnsignedString(rec.duelInviteId), e.getMessage());
            return ConfirmJianghuDuelMemberResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE)).build();
        }
        if (claimedRec == null || !claimed.get()) {
            return ConfirmJianghuDuelMemberResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE)).build();
        }

        JianghuDuelInviteView preView = claimedRec.toView(nowMs);
        JianghuDuelBattleContext duelCtx = JianghuDuelBattleContext.newBuilder()
                .setDuelInviteId(claimedRec.duelInviteId)
                .setWritTier(claimedRec.writTier.getNumber())
                .setChallengerCaptainId(claimedRec.challengerCaptainId)
                .setChallengerCaptainName(preView.getChallengerCaptainName())
                .setTargetCaptainId(claimedRec.targetCaptainId)
                .setTargetCaptainName(preView.getTargetCaptainName())
                .setSideAGuildId(claimedRec.sideAGuildId)
                .setSideAGuildName(claimedRec.sideAGuildName == null ? "" : claimedRec.sideAGuildName)
                .setSideBGuildId(claimedRec.sideBGuildId)
                .setSideBGuildName(claimedRec.sideBGuildName == null ? "" : claimedRec.sideBGuildName)
                .setRoundLimitOverride(rule.duelRoundLimit())
                .setTeamSize(claimedRec.teamSize)
                .build();
        long battleId = ports.launchBattle(preView, duelCtx);
        if (battleId == 0L) {
            claimedRec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED;
            claimedRec.confirmDeadlineMs = 0L;
            try {
                store.abortMatchedInvite(claimedRec.duelInviteId, nowMs);
            } catch (SQLException e) {
                log.warn("[jianghu] abortMatchedInvite sql failed invite={}: {}",
                        Long.toUnsignedString(claimedRec.duelInviteId), e.getMessage());
            }
            return ConfirmJianghuDuelMemberResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE))
                    .setInvite(claimedRec.toView(nowMs)).build();
        }
        claimedRec.battleId = battleId;
        try {
            store.setInviteBattleId(claimedRec.duelInviteId, battleId, nowMs);
            store.decrementDailyUnmatchedOnMatch(claimedRec.challengerCaptainId, nowMs);
        } catch (SQLException e) {
            log.warn("[jianghu] post-launch sql update failed invite={} battle={}: {}",
                    Long.toUnsignedString(claimedRec.duelInviteId), Long.toUnsignedString(battleId), e.getMessage());
        }
        return ConfirmJianghuDuelMemberResponse.newBuilder().setInvite(claimedRec.toView(nowMs)).build();
    }

    private List<Long> resolveSide(long captainId, List<Long> requested) {
        Optional<List<Long>> authTeam = ports.authoritativeTeamOf(captainId);
        if (authTeam.isEmpty()) {
            if (requested.size() > 1 || (requested.size() == 1 && requested.get(0) != captainId)) {
                return null;
            }
            return List.of(captainId);
        }
        List<Long> members = authTeam.get();
        if (members.isEmpty() || members.get(0) != captainId) {
            return null;
        }
        LinkedHashSet<Long> normalized = new LinkedHashSet<>();
        normalized.add(captainId);
        normalized.addAll(members);
        if (!requested.isEmpty()) {
            Set<Long> reqSet = new HashSet<>(requested);
            reqSet.add(captainId);
            if (!reqSet.equals(normalized)) {
                return null;
            }
        }
        return new ArrayList<>(normalized);
    }

    private static TipInfoMessage tip(int tipId) {
        return TipInfoMessage.newBuilder().setId(tipId).build();
    }

    @FunctionalInterface
    private interface ProtoAction {
        com.google.protobuf.MessageLite run(SessionContext session, ByteString body) throws InvalidProtocolBufferException;
    }

    private static MatchMethodHandler handler(String method, ProtoAction action,
                                              Supplier<com.google.protobuf.MessageLite> overloadReply) {
        return new MatchMethodHandler() {
            @Override
            public String method() {
                return method;
            }

            @Override
            public Reply handle(SessionContext session, ByteString body, Deadline deadline) throws InvalidProtocolBufferException {
                return Reply.body(action.run(session, body));
            }

            @Override
            public Reply onOverload() {
                return Reply.body(overloadReply.get());
            }
        };
    }

    private static MatchMethodHandler inlineNoopHandler(String method) {
        return new MatchMethodHandler() {
            @Override
            public String method() {
                return method;
            }

            @Override
            public boolean inline() {
                return true;
            }

            @Override
            public Reply handle(SessionContext session, ByteString body, Deadline deadline) {
                return Reply.empty();
            }

            @Override
            public Reply onOverload() {
                return Reply.empty();
            }
        };
    }
}
