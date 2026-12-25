package com.game.match.jianghu;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.match.dispatch.MatchMethodHandler;
import com.game.match.dispatch.MatchMethods;
import com.game.match.jianghu.JianghuDuelStore.CreateResult;
import com.game.match.jianghu.JianghuDuelStore.GrudgeApplyResult;
import com.game.match.jianghu.JianghuDuelStore.InviteRecord;
import com.game.match.jianghu.JianghuDuelStore.InviteTx;
import com.game.match.jianghu.JianghuDuelStore.TeamRoster;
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
import com.game.proto.match.JianghuDuelInviteS2C;
import com.game.proto.match.JianghuDuelInviteState;
import com.game.proto.match.JianghuDuelInviteView;
import com.game.proto.match.JianghuDuelMemberView;
import com.game.proto.match.JianghuDuelStatusS2C;
import com.game.proto.match.JianghuGrudgeEntry;
import com.game.proto.match.JianghuWritTier;
import com.game.proto.match.ListJianghuGrudgesRequest;
import com.game.proto.match.ListJianghuGrudgesResponse;
import com.game.proto.match.MatchMode;
import com.game.proto.match.RespondJianghuDuelInviteRequest;
import com.game.proto.match.RespondJianghuDuelInviteResponse;
import com.game.table.JianghuErrorTip;
import com.game.table.JianghuRuleTable;
import com.game.table.MatchErrorTip;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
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
 *   <li>1V1 单人直发目标确认；2-5V2-5 两阶段全员 30 秒确认，任意队员拒绝/超时/变动整单 0 扣费作废；队伍变没变每次确认、应战都在战书行锁内按权威队伍重核；</li>
 *   <li>战书到了谁手里、为什么作废、有没有开战都推给当事人（{@code expired / member_declined / team_changed / member_confirmed / sent_to_target
 *       / awaiting_target_team / declined / aborted / matched}）；拒绝时回包也带着战书的现状；</li>
 *   <li>跨服务的读读不到就回「繁忙」，不当成「没拉黑」「不在战斗」放行；</li>
 *   <li>严守拉黑拦截、闭关免战开关（全员互为好友可绕过）、同目标 5 分钟冷却与单日 20 次未成局上限（成局返还次数）；</li>
 *   <li>全部战书、冷却、每日计数与个人恩怨录经 {@link JianghuDuelStore} 落 SQL，开战 RPC 严守在锁/事务外执行；</li>
 *   <li>战果不触碰任何排位 Elo，按成局时冻结的 {@code (player_id, owner_revision, peer_player_id)} 隔离个人恩怨录（至多 50 宿敌 × 20 战报），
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
                                   boolean payerSufficientFee, boolean payerSilverFeePending, boolean anyOffline) {
        /** 有人此刻不在任何场景上（离线、重连等待、传送途中），问不到他的开关与资费。 */
        public static final EligibilityCheck OFFLINE = new EligibilityCheck(false, false, true, false, true);

        public EligibilityCheck(boolean selfRefusesStrangers, boolean targetRefusesStrangers, boolean payerSufficientFee) {
            this(selfRefusesStrangers, targetRefusesStrangers, payerSufficientFee, false);
        }

        public EligibilityCheck(boolean selfRefusesStrangers, boolean targetRefusesStrangers,
                                boolean payerSufficientFee, boolean payerSilverFeePending) {
            this(selfRefusesStrangers, targetRefusesStrangers, payerSufficientFee, payerSilverFeePending, false);
        }
    }

    public record GuildSummary(long guildId, String guildName) {
        public static final GuildSummary NONE = new GuildSummary(0L, "");
    }

    /** 跨服务只读与副作用港口（遵循 Actor/边界隔离，绝不共享可变状态）。读不到一律抛运行时异常，由服务回「繁忙」。 */
    public interface Ports {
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

        /** 批量取名；查不到的不在结果里，名字留空下发，客户端按玩家号显示占位。 */
        default Map<Long, String> displayNames(List<Long> playerIds) {
            return Map.of();
        }

        default GuildSummary pureGuildOf(List<Long> members) {
            return GuildSummary.NONE;
        }

        /** @return 战斗号；0 = 没开成 */
        default long launchBattle(JianghuDuelInviteView invite, JianghuDuelBattleContext duelContext) {
            return 0L;
        }

        /** 推给一名玩家，{@code method} 是 {@code NOTIFY_JIANGHU_DUEL_INVITE / _STATUS}；尽力而为，他不在线就不推。 */
        default void push(long playerId, String method, MessageLite body) {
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

    /** 下战书一方队长备战时一并付的费用；普通战书扣银两、金帖扣道具，由场景按 {@code writ_tier} 决定扣哪一样。没配规则行用缺省价。 */
    public static com.game.proto.JianghuDuelPrepareFee prepareFee(JianghuRuleTable row, com.game.proto.JianghuDuelBattleContext duel) {
        RuleSnapshot rule = RuleSnapshot.from(row);
        return com.game.proto.JianghuDuelPrepareFee.newBuilder().setDuelInviteId(duel.getDuelInviteId()).setWritTier(duel.getWritTier())
                .setItemConfigId(rule.goldWritItemId()).setSilverCost(rule.silverWritCost()).build();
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
            return createRefused(JianghuErrorTip.jianghu_error.kJianghuDuelDisabled_VALUE);
        }
        long callerId = session != null ? session.getPlayerId() : 0L;
        if (callerId == 0L) {
            return createRefused(MatchErrorTip.match_error.kMatchInternal_VALUE);
        }
        long targetId = req.getTargetPlayerId();
        if (targetId == 0L || targetId == callerId) {
            return createRefused(MatchErrorTip.match_error.kMatchChallengeSelf_VALUE);
        }
        JianghuWritTier tier = req.getWritTier();
        if (tier != JianghuWritTier.JIANGHU_WRIT_TIER_SILVER && tier != JianghuWritTier.JIANGHU_WRIT_TIER_GOLD_ITEM) {
            return createRefused(JianghuErrorTip.jianghu_error.kJianghuInsufficientWritOrSilver_VALUE);
        }
        try {
            return openInvite(session, req, tier, rule);
        } catch (SQLException | RuntimeException e) {
            log.warn("[jianghu] Creating a duel invite failed caller={} target={}",
                    Long.toUnsignedString(callerId), Long.toUnsignedString(targetId), e);
            return createRefused(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE);
        }
    }

    private CreateJianghuDuelInviteResponse openInvite(SessionContext session, CreateJianghuDuelInviteRequest req,
                                                       JianghuWritTier tier, RuleSnapshot rule) throws SQLException {
        long callerId = session.getPlayerId();
        long targetId = req.getTargetPlayerId();
        List<Long> sideA = new ArrayList<>();
        List<Long> sideB = new ArrayList<>();
        int refused = resolveSide(callerId, req.getChallengerMemberIdsList(), sideA);
        if (refused == 0) {
            refused = resolveSide(targetId, req.getTargetMemberIdsList(), sideB);
        }
        if (refused != 0) {
            return createRefused(refused);
        }
        List<Long> everyone = new ArrayList<>(sideA);
        everyone.addAll(sideB);
        if (sideA.size() != sideB.size() || new HashSet<>(everyone).size() != everyone.size()) {
            return createRefused(JianghuErrorTip.jianghu_error.kJianghuTeamSizeMismatch_VALUE);
        }
        refused = availability(everyone);
        if (refused != 0) {
            return createRefused(refused);
        }
        SocialRelationCheck relation = ports.checkSocialRelations(sideA, sideB);
        if (relation.hasAnyBlock()) {
            return createRefused(JianghuErrorTip.jianghu_error.kJianghuBlockedByPeer_VALUE);
        }
        refused = eligibility(ports.checkSceneEligibility(sideA, sideB, callerId, tier), relation.allAreFriends());
        if (refused != 0) {
            return createRefused(refused);
        }
        GuildSummary guildA = ports.pureGuildOf(sideA);
        GuildSummary guildB = ports.pureGuildOf(sideB);
        Map<Long, String> names = ports.displayNames(everyone);
        long inviteId = idGenerator.getAsLong();
        if (inviteId == 0L) {
            log.warn("[jianghu] No duel invite id is available caller={}", Long.toUnsignedString(callerId));
            return createRefused(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE);
        }
        long nowMs = clockMs.getAsLong();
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
                    .setPlayerId(pid).setName(names.getOrDefault(pid, "")).setConfirmed(pid == callerId));
        }
        for (long pid : sideB) {
            rec.targets.add(JianghuDuelMemberView.newBuilder().setPlayerId(pid).setName(names.getOrDefault(pid, "")));
        }
        if (rec.teamSize == 1) {
            rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_PENDING_TARGET;
            rec.expiresAtMs = nowMs + rule.inviteTtlMs();
        } else {
            rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_CHALLENGER_TEAM;
            rec.confirmDeadlineMs = nowMs + rule.teamConfirmMs();
            rec.expiresAtMs = rec.confirmDeadlineMs + rule.inviteTtlMs();
        }

        CreateResult created = store.createInvite(rec, rule.sameTargetCooldownMs(), rule.dailyUnmatchedLimit(), nowMs);
        switch (created.status()) {
            case SAME_TARGET_COOLDOWN -> {
                return createRefused(JianghuErrorTip.jianghu_error.kJianghuSameTargetCooldown_VALUE);
            }
            case DAILY_LIMIT_REACHED -> {
                return createRefused(JianghuErrorTip.jianghu_error.kJianghuDailyInviteLimitReached_VALUE);
            }
            case TARGET_BUSY -> {
                return createRefused(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE);
            }
            case OK -> {
            }
        }
        JianghuDuelInviteView view = created.invite().toView(nowMs);
        pushInvite(rec.teamSize == 1 ? List.of(targetId) : except(sideA, callerId), view);
        return CreateJianghuDuelInviteResponse.newBuilder().setInvite(view).build();
    }

    public ConfirmJianghuDuelMemberResponse confirmMember(SessionContext session, ConfirmJianghuDuelMemberRequest req) {
        RuleSnapshot rule = RuleSnapshot.from(ruleSupplier.get());
        long callerId = session != null ? session.getPlayerId() : 0L;
        long nowMs = clockMs.getAsLong();
        Outcome out = !rule.enabled() ? new Outcome(JianghuErrorTip.jianghu_error.kJianghuDuelDisabled_VALUE, null)
                : callerId == 0L ? new Outcome(MatchErrorTip.match_error.kMatchInternal_VALUE, null)
                : decide(req.getDuelInviteId(), JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_TARGET_TEAM, rule, nowMs,
                        (rec, tx, decision) -> confirmStep(rec, tx, decision, callerId, req.getAgree(), rule, nowMs));
        ConfirmJianghuDuelMemberResponse.Builder reply = ConfirmJianghuDuelMemberResponse.newBuilder();
        if (out.tipId() != 0) {
            reply.setErrorMessage(tip(out.tipId()));
        }
        if (out.invite() != null) {
            reply.setInvite(out.invite());
        }
        return reply.build();
    }

    public RespondJianghuDuelInviteResponse respondInvite(SessionContext session, RespondJianghuDuelInviteRequest req) {
        RuleSnapshot rule = RuleSnapshot.from(ruleSupplier.get());
        long nowMs = clockMs.getAsLong();
        Outcome out = !rule.enabled() ? new Outcome(JianghuErrorTip.jianghu_error.kJianghuDuelDisabled_VALUE, null)
                : session == null || session.getPlayerId() == 0L ? new Outcome(MatchErrorTip.match_error.kMatchInternal_VALUE, null)
                : decide(req.getDuelInviteId(), JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_PENDING_TARGET, rule, nowMs,
                        (rec, tx, decision) -> respondStep(rec, tx, decision, session, req.getAccept(), rule, nowMs));
        RespondJianghuDuelInviteResponse.Builder reply = RespondJianghuDuelInviteResponse.newBuilder();
        if (out.tipId() != 0) {
            reply.setErrorMessage(tip(out.tipId()));
        }
        if (out.invite() != null) {
            reply.setInvite(out.invite());
        }
        return reply.build();
    }

    /** 队员在自己这一侧点「同意 / 拒绝」；在战书行锁内执行，只读库、不碰网络。 */
    private static boolean confirmStep(InviteRecord rec, InviteTx tx, Decision out, long callerId, boolean agree,
                                       RuleSnapshot rule, long nowMs) throws SQLException {
        boolean challengerSide = rec.state == JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_CHALLENGER_TEAM;
        if (!challengerSide && rec.state != JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_TARGET_TEAM) {
            return out.refuse(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE);
        }
        if (rec.confirmDeadlineMs > 0 && nowMs > rec.confirmDeadlineMs) {
            return out.abort(rec, JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE, "expired");
        }
        List<JianghuDuelMemberView.Builder> side = challengerSide ? rec.challengers : rec.targets;
        JianghuDuelMemberView.Builder member = side.stream().filter(m -> m.getPlayerId() == callerId).findFirst().orElse(null);
        if (member == null) {
            return out.refuse(JianghuErrorTip.jianghu_error.kJianghuNotInviteParticipant_VALUE);
        }
        if (!agree) {
            return out.abort(rec, 0, "member_declined");
        }
        if (rosterChanged(tx, challengerSide ? rec.challengerCaptainId : rec.targetCaptainId, side)) {
            return out.abort(rec, JianghuErrorTip.jianghu_error.kJianghuTeamChangedAborted_VALUE, "team_changed");
        }
        member.setConfirmed(true);
        if (!side.stream().allMatch(JianghuDuelMemberView.Builder::getConfirmed)) {
            return out.status(ids(side), "member_confirmed");
        }
        if (challengerSide) {
            if (tx.targetBusy(rec.targetCaptainId, nowMs)) {
                return out.abort(rec, JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE, "aborted");
            }
            rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_PENDING_TARGET;
            rec.confirmDeadlineMs = 0L;
            rec.expiresAtMs = nowMs + rule.inviteTtlMs();
            out.inviteTo = List.of(rec.targetCaptainId);
            return out.status(ids(side), "sent_to_target");
        }
        // 目标方也齐了：下战书的那一队在等待期间可能换过人，开战前再核一次
        if (rosterChanged(tx, rec.challengerCaptainId, rec.challengers)) {
            return out.abort(rec, JianghuErrorTip.jianghu_error.kJianghuTeamChangedAborted_VALUE, "team_changed");
        }
        out.finalizeNow = true;
        return true;
    }

    /** 目标队长应战 / 谢绝；同样在战书行锁内执行。 */
    private static boolean respondStep(InviteRecord rec, InviteTx tx, Decision out, SessionContext session, boolean accept,
                                       RuleSnapshot rule, long nowMs) throws SQLException {
        long callerId = session.getPlayerId();
        if (rec.targetCaptainId != callerId) {
            return out.refuse(JianghuErrorTip.jianghu_error.kJianghuNotInviteParticipant_VALUE);
        }
        if (rec.state != JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_PENDING_TARGET) {
            return out.refuse(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE);
        }
        if (rec.expiresAtMs > 0 && nowMs > rec.expiresAtMs) {
            return out.abort(rec, JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE, "expired");
        }
        if (!accept) {
            rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_DECLINED;
            return out.status(everyone(rec), "declined");
        }
        if (rosterChanged(tx, rec.challengerCaptainId, rec.challengers) || rosterChanged(tx, rec.targetCaptainId, rec.targets)) {
            return out.abort(rec, JianghuErrorTip.jianghu_error.kJianghuTeamChangedAborted_VALUE, "team_changed");
        }
        rec.targetAccount = session.getAccount();
        rec.targetRevision = session.getOwnerRevision();
        rec.targets.stream().filter(m -> m.getPlayerId() == callerId).forEach(m -> m.setConfirmed(true));
        if (rec.teamSize > 1) {
            rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_TARGET_TEAM;
            rec.confirmDeadlineMs = nowMs + rule.teamConfirmMs();
            rec.expiresAtMs = rec.confirmDeadlineMs;
            out.inviteTo = except(ids(rec.targets), callerId);
            return out.status(ids(rec.challengers), "awaiting_target_team");
        }
        out.finalizeNow = true;
        return true;
    }

    public ListJianghuGrudgesResponse listGrudges(SessionContext session) {
        long playerId = session != null ? session.getPlayerId() : 0L;
        long ownerRev = session != null ? session.getOwnerRevision() : 0L;
        long nowMs = clockMs.getAsLong();
        ListJianghuGrudgesResponse.Builder out = ListJianghuGrudgesResponse.newBuilder().setServerTimeMs(nowMs);
        if (playerId == 0L || ownerRev == 0L) {
            return out.setErrorMessage(tip(MatchErrorTip.match_error.kMatchInternal_VALUE)).build();
        }
        try {
            for (JianghuGrudgeEntry entry : store.listGrudges(playerId, ownerRev)) {
                out.addGrudges(entry.toBuilder().setPeerOnline(shownOnline(entry.getPeerPlayerId())));
            }
            LinkedHashSet<Long> captains = new LinkedHashSet<>(List.of(playerId));
            captains.addAll(store.loadTeam(playerId).members());
            for (InviteRecord r : store.listActiveInvitesForCaptains(new ArrayList<>(captains), nowMs)) {
                if (r.containsPlayer(playerId)) {
                    out.addActiveInvites(r.toView(nowMs));
                }
            }
            return out.build();
        } catch (SQLException | RuntimeException e) {
            log.warn("[jianghu] Listing grudges failed player={}", Long.toUnsignedString(playerId), e);
            return ListJianghuGrudgesResponse.newBuilder()
                    .setErrorMessage(tip(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE))
                    .setServerTimeMs(nowMs).build();
        }
    }

    /** 恩怨录里的在线标记只是展示，读不到按不在线。 */
    private boolean shownOnline(long playerId) {
        try {
            return ports.isPlayerOnline(playerId);
        } catch (RuntimeException e) {
            log.warn("[jianghu] Reading the presence of a rival failed player={}: {}", Long.toUnsignedString(playerId), e.toString());
            return false;
        }
    }

    public DismissJianghuGrudgeResponse dismissGrudge(SessionContext session, DismissJianghuGrudgeRequest req) {
        long playerId = session != null ? session.getPlayerId() : 0L;
        long ownerRev = session != null ? session.getOwnerRevision() : 0L;
        int refused = 0;
        if (playerId == 0L) {
            refused = MatchErrorTip.match_error.kMatchInternal_VALUE;
        } else if (req.getPeerPlayerId() == 0L) {
            refused = JianghuErrorTip.jianghu_error.kJianghuGrudgeNotFound_VALUE;
        } else if (ownerRev == 0L) {
            refused = MatchErrorTip.match_error.kMatchInternal_VALUE;
        } else {
            try {
                if (!store.dismissGrudge(playerId, ownerRev, req.getPeerPlayerId())) {
                    refused = JianghuErrorTip.jianghu_error.kJianghuGrudgeNotFound_VALUE;
                }
            } catch (SQLException | RuntimeException e) {
                log.warn("[jianghu] Dismissing a grudge failed player={} peer={}",
                        Long.toUnsignedString(playerId), Long.toUnsignedString(req.getPeerPlayerId()), e);
                refused = JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE;
            }
        }
        return refused == 0 ? DismissJianghuGrudgeResponse.getDefaultInstance()
                : DismissJianghuGrudgeResponse.newBuilder().setErrorMessage(tip(refused)).build();
    }

    /** 一条结果事件对恩怨录的结论。 */
    public enum ResultOutcome {
        APPLIED,
        /** 这一局已经记过。 */
        DUPLICATE,
        /** 不是生死状、作废、零回合，或没有冻结归属：不入账。 */
        IGNORED
    }

    /**
     * 消费生死状终局事件：双方队长的恩怨录各记一笔（一局只记一次），再按阈值播报。不碰论剑分，也不在这里退银两——作废退费只由场景按自己的扣费记录做。
     *
     * <p>归属修订号只认成局时冻结在对局里的那两个：打完再查会把战绩记到过户之后的新主人名下。没冻结就不入账、报错，不猜一个。
     */
    public ResultOutcome applyBattleResult(BattleResultEvent event) throws SQLException {
        if (event == null || event.getBattleId() == 0L
                || event.getMatchMode() != MatchMode.MATCH_MODE_JIANGHU_DUEL_VALUE
                || !event.hasJianghuDuelContext()
                || event.getOutcome() == eBattleOutcome.BATTLE_OUTCOME_VOID || event.getTotalRounds() == 0) {
            return ResultOutcome.IGNORED;
        }
        JianghuDuelBattleContext ctx = event.getJianghuDuelContext();
        if (ctx.getChallengerCaptainOwnerRevision() == 0L || ctx.getTargetCaptainOwnerRevision() == 0L) {
            log.error("[jianghu] Duel result carries no frozen captain owner revision; personal grudge book skipped battle={} invite={}",
                    Long.toUnsignedString(event.getBattleId()), Long.toUnsignedString(ctx.getDuelInviteId()));
            return ResultOutcome.IGNORED;
        }
        GrudgeApplyResult res = store.applyBattleResult(event);
        if (!res.applied()) {
            return ResultOutcome.DUPLICATE;
        }
        String noticeId = "jh_duel:" + Long.toUnsignedString(event.getBattleId());
        PublishSystemWorldNoticeRequest.Builder notice = PublishSystemWorldNoticeRequest.newBuilder()
                .setBattleId(event.getBattleId()).setTeamSize(ctx.getTeamSize());
        if (res.isDraw()) {
            notice(notice.setNoticeId(noticeId + ":end").setTemplateId(SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_DRAW)
                    .setActorAName(ctx.getChallengerCaptainName()).setActorBName(ctx.getTargetCaptainName())
                    .setTotalRounds(event.getTotalRounds()).build());
            return ResultOutcome.APPLIED;
        }
        notice.setActorAName(res.winnerName()).setActorBName(res.loserName());
        notice(notice.clone().setNoticeId(noticeId + ":end")
                .setTemplateId(ctx.getWritTier() == JianghuWritTier.JIANGHU_WRIT_TIER_GOLD_ITEM_VALUE
                        ? SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_WIN_GOLD
                        : SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_WIN_SILVER)
                .setTotalRounds(event.getTotalRounds()).build());
        int threshold = RuleSnapshot.from(ruleSupplier.get()).streakHighlightThreshold();
        if (res.winnerNewWinStreak() >= threshold) {
            notice(notice.clone().setNoticeId(noticeId + ":streak")
                    .setTemplateId(SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_STREAK_MILESTONE)
                    .setStreakCount(res.winnerNewWinStreak()).build());
        }
        if (res.loserPrevWinStreak() >= threshold) {
            notice(notice.clone().setNoticeId(noticeId + ":streak_break")
                    .setTemplateId(SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_STREAK_BROKEN)
                    .setStreakCount(res.loserPrevWinStreak()).build());
        }
        return ResultOutcome.APPLIED;
    }

    /** 生死擂开打的全服播报（建房成功之后调一次）。 */
    public void publishDuelStarted(long battleId, JianghuDuelBattleContext ctx) {
        notice(PublishSystemWorldNoticeRequest.newBuilder()
                .setNoticeId("jh_duel:" + Long.toUnsignedString(battleId) + ":start")
                .setTemplateId(ctx.getWritTier() == JianghuWritTier.JIANGHU_WRIT_TIER_GOLD_ITEM_VALUE
                        ? SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_START_GOLD
                        : SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_START_SILVER)
                .setBattleId(battleId)
                .setActorAName(ctx.getChallengerCaptainName()).setActorBName(ctx.getTargetCaptainName())
                .setTeamSize(ctx.getTeamSize()).build());
    }

    /** 缺任何一方的名字就不播：公告模板拼不出一句完整的话。 */
    private void notice(PublishSystemWorldNoticeRequest request) {
        if (request.getActorAName().isEmpty() || request.getActorBName().isEmpty()) {
            log.info("[jianghu] World notice skipped because a captain name is unknown notice={}", request.getNoticeId());
            return;
        }
        ports.publishWorldNotice(request);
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

    /** 一次应战 / 确认的回包内容；{@code invite} 为 null = 不带战书。 */
    private record Outcome(int tipId, JianghuDuelInviteView invite) {
    }

    @FunctionalInterface
    private interface InviteStep {
        boolean apply(InviteRecord rec, InviteTx tx, Decision out) throws SQLException;
    }

    /** 行锁里定下来的结论：提交之后回什么、推给谁、要不要接着开战。 */
    private static final class Decision {
        private int tipId;
        private boolean finalizeNow;
        private List<Long> inviteTo = List.of();
        private List<Long> statusTo = List.of();
        private String reason = "";

        /** 不改战书，只回提示。 */
        boolean refuse(int tip) {
            tipId = tip;
            return false;
        }

        boolean status(List<Long> players, String why) {
            statusTo = players;
            reason = why;
            return true;
        }

        /** 整张战书作废，双方全员都告诉到。 */
        boolean abort(InviteRecord rec, int tip, String why) {
            rec.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED;
            tipId = tip;
            return status(everyone(rec), why);
        }
    }

    /** 在战书行锁内定结论，提交之后再推送、开战；读库或依赖失败回「繁忙」，战书保持原样。 */
    private Outcome decide(long duelInviteId, JianghuDuelInviteState claimFrom, RuleSnapshot rule, long nowMs, InviteStep step) {
        Decision[] latest = new Decision[1];
        try {
            // 撞死锁会从头再跑，每次用一份新的结论
            InviteRecord rec = store.mutateInvite(duelInviteId, (current, tx) -> step.apply(current, tx, latest[0] = new Decision()), nowMs);
            if (rec == null) {
                return new Outcome(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE, null);
            }
            Decision decision = latest[0];
            if (decision.finalizeNow) {
                return finalizeMatch(rec, claimFrom, rule, nowMs);
            }
            JianghuDuelInviteView view = rec.toView(nowMs);
            pushInvite(decision.inviteTo, view);
            pushStatus(decision.statusTo, view, decision.reason);
            return new Outcome(decision.tipId, view);
        } catch (SQLException | RuntimeException e) {
            log.warn("[jianghu] Deciding a duel invite failed invite={}", Long.toUnsignedString(duelInviteId), e);
            return new Outcome(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE, null);
        }
    }

    /**
     * 开战：先核全员此刻能打、没有新的拉黑，再在行锁内抢占 {@code MATCHED} 并放锁，最后才在锁外调 {@link Ports#launchBattle}——
     * 不持锁做网络调用，也不会和并发的谢绝、超时同时生效（对齐 Go {@code finalizeMatchFromInvite}）。
     */
    private Outcome finalizeMatch(InviteRecord rec, JianghuDuelInviteState claimFrom, RuleSnapshot rule, long nowMs) throws SQLException {
        int refused = availability(everyone(rec));
        if (refused == 0 && ports.checkSocialRelations(ids(rec.challengers), ids(rec.targets)).hasAnyBlock()) {
            refused = JianghuErrorTip.jianghu_error.kJianghuBlockedByPeer_VALUE;
        }
        if (refused != 0) {
            return new Outcome(refused, null);
        }
        boolean[] claimed = new boolean[1];
        InviteRecord won = store.mutateInvite(rec.duelInviteId, (cur, tx) -> {
            claimed[0] = false; // 撞死锁会从头再跑
            if (cur.state != claimFrom || (cur.confirmDeadlineMs > 0 && nowMs > cur.confirmDeadlineMs)
                    || (cur.expiresAtMs > 0 && nowMs > cur.expiresAtMs)) {
                return false;
            }
            cur.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_MATCHED;
            cur.confirmDeadlineMs = 0L;
            claimed[0] = true;
            return true;
        }, nowMs);
        if (won == null || !claimed[0]) {
            return new Outcome(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE, null);
        }

        JianghuDuelInviteView preView = won.toView(nowMs);
        JianghuDuelBattleContext duelCtx = JianghuDuelBattleContext.newBuilder()
                .setDuelInviteId(won.duelInviteId)
                .setWritTier(won.writTier.getNumber())
                .setChallengerCaptainId(won.challengerCaptainId)
                .setChallengerCaptainName(preView.getChallengerCaptainName())
                .setChallengerCaptainOwnerRevision(won.challengerRevision)
                .setTargetCaptainId(won.targetCaptainId)
                .setTargetCaptainName(preView.getTargetCaptainName())
                .setTargetCaptainOwnerRevision(won.targetRevision)
                .setSideAGuildId(won.sideAGuildId)
                .setSideAGuildName(preView.getSideAGuildName())
                .setSideBGuildId(won.sideBGuildId)
                .setSideBGuildName(preView.getSideBGuildName())
                .setRoundLimitOverride(rule.duelRoundLimit())
                .setTeamSize(won.teamSize)
                .build();
        long battleId = 0L;
        try {
            battleId = ports.launchBattle(preView, duelCtx);
        } catch (RuntimeException e) {
            log.error("[jianghu] Launching a duel failed invite={}", Long.toUnsignedString(won.duelInviteId), e);
        }
        if (battleId == 0L) {
            try {
                store.abortMatchedInvite(won.duelInviteId, nowMs);
            } catch (SQLException e) {
                log.error("[jianghu] Closing invite={} failed, it stays matched without a battle", Long.toUnsignedString(won.duelInviteId), e);
            }
            won.state = JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED;
            JianghuDuelInviteView view = won.toView(nowMs);
            pushStatus(everyone(won), view, "aborted");
            return new Outcome(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE, view);
        }
        won.battleId = battleId;
        // 局已经开了，下面两笔没写成只记日志：战书上少一个局号，或当天少还一次下帖次数
        try {
            store.setInviteBattleId(won.duelInviteId, battleId, nowMs);
        } catch (SQLException e) {
            log.error("[jianghu] Recording battle={} on invite={} failed", Long.toUnsignedString(battleId), Long.toUnsignedString(won.duelInviteId), e);
        }
        try {
            store.decrementDailyUnmatchedOnMatch(won.challengerCaptainId, nowMs);
        } catch (SQLException e) {
            log.error("[jianghu] Giving back the daily invite count failed captain={} invite={}",
                    Long.toUnsignedString(won.challengerCaptainId), Long.toUnsignedString(won.duelInviteId), e);
        }
        JianghuDuelInviteView view = won.toView(nowMs);
        pushStatus(everyone(won), view, "matched");
        return new Outcome(0, view);
    }

    /** 全员此刻都在线、都不在战斗里才返回 0；读不到由调用方回「繁忙」。 */
    private int availability(List<Long> players) {
        for (long playerId : players) {
            if (ports.isPlayerInBattle(playerId)) {
                return MatchErrorTip.match_error.kMatchChallengeTargetBusy_VALUE;
            }
            if (!ports.isPlayerOnline(playerId)) {
                return MatchErrorTip.match_error.kMatchChallengeTargetOffline_VALUE;
            }
        }
        return 0;
    }

    private static int eligibility(EligibilityCheck check, boolean allAreFriends) {
        if (check.payerSilverFeePending()) {
            return JianghuErrorTip.jianghu_error.kJianghuDuelSilverFeePending_VALUE;
        }
        if (!check.payerSufficientFee()) {
            return JianghuErrorTip.jianghu_error.kJianghuInsufficientWritOrSilver_VALUE;
        }
        if (check.anyOffline()) {
            return MatchErrorTip.match_error.kMatchChallengeTargetOffline_VALUE;
        }
        if (check.selfRefusesStrangers() && !allAreFriends) {
            return JianghuErrorTip.jianghu_error.kJianghuSelfRefusesStrangers_VALUE;
        }
        if (check.targetRefusesStrangers() && !allAreFriends) {
            return JianghuErrorTip.jianghu_error.kJianghuTargetRefusesStrangers_VALUE;
        }
        return 0;
    }

    /**
     * 一方参战名单以权威队伍为准：没有队伍就他一个，有队伍必须由队长出面、全队都来。
     *
     * @param requested 客户端报的名单，只用来发现它看到的队伍已经过时；空 = 不核
     * @return 0 = 名单写进 {@code side}（队长在前）；否则是要回的 tip
     */
    private int resolveSide(long captainId, List<Long> requested, List<Long> side) throws SQLException {
        TeamRoster team = store.loadTeam(captainId);
        if (team.leaderId() != captainId) {
            return JianghuErrorTip.jianghu_error.kJianghuNotInviteParticipant_VALUE;
        }
        if (team.members().size() > MAX_TEAM_SIZE || !team.members().contains(captainId)) {
            return JianghuErrorTip.jianghu_error.kJianghuTeamSizeMismatch_VALUE;
        }
        if (team.teamId() == 0L && requested.stream().anyMatch(id -> id != captainId)) {
            return JianghuErrorTip.jianghu_error.kJianghuTeamSizeMismatch_VALUE;
        }
        if (!requested.isEmpty()) {
            HashSet<Long> seen = new HashSet<>(requested);
            seen.add(captainId);
            if (!seen.equals(new HashSet<>(team.members()))) {
                return JianghuErrorTip.jianghu_error.kJianghuTeamChangedAborted_VALUE;
            }
        }
        side.add(captainId);
        side.addAll(except(team.members(), captainId));
        return 0;
    }

    /** 队长还是他、人还是下战书时那几个；没有队伍的人就是他自己一个。 */
    private static boolean rosterChanged(InviteTx tx, long captainId, List<JianghuDuelMemberView.Builder> side) throws SQLException {
        TeamRoster team = tx.team(captainId);
        return team.leaderId() != captainId || !new HashSet<>(team.members()).equals(new HashSet<>(ids(side)));
    }

    private static List<Long> ids(List<JianghuDuelMemberView.Builder> side) {
        return side.stream().map(JianghuDuelMemberView.Builder::getPlayerId).toList();
    }

    private static List<Long> everyone(InviteRecord rec) {
        List<Long> all = new ArrayList<>(ids(rec.challengers));
        all.addAll(ids(rec.targets));
        return all;
    }

    private static List<Long> except(List<Long> players, long playerId) {
        return players.stream().filter(id -> id != playerId).toList();
    }

    private void pushInvite(List<Long> players, JianghuDuelInviteView view) {
        push(players, MatchMethods.NOTIFY_JIANGHU_DUEL_INVITE, JianghuDuelInviteS2C.newBuilder().setInvite(view).build(), view);
    }

    private void pushStatus(List<Long> players, JianghuDuelInviteView view, String reason) {
        push(players, MatchMethods.NOTIFY_JIANGHU_DUEL_STATUS,
                JianghuDuelStatusS2C.newBuilder().setInvite(view).setReasonCode(reason).build(), view);
    }

    /** 推送只是通知，失败不改变战书的结局。 */
    private void push(List<Long> players, String method, MessageLite body, JianghuDuelInviteView view) {
        for (long playerId : players) {
            try {
                ports.push(playerId, method, body);
            } catch (RuntimeException e) {
                log.warn("[jianghu] Pushing {} failed player={} invite={}", method, Long.toUnsignedString(playerId),
                        Long.toUnsignedString(view.getDuelInviteId()), e);
            }
        }
    }

    private static CreateJianghuDuelInviteResponse createRefused(int tipId) {
        return CreateJianghuDuelInviteResponse.newBuilder().setErrorMessage(tip(tipId)).build();
    }

    private static TipInfoMessage tip(int tipId) {
        return TipInfoMessage.newBuilder().setId(tipId).build();
    }

    @FunctionalInterface
    private interface ProtoAction {
        MessageLite run(SessionContext session, ByteString body) throws InvalidProtocolBufferException;
    }

    private static MatchMethodHandler handler(String method, ProtoAction action,
                                              Supplier<MessageLite> overloadReply) {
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
