package com.game.match.challenge;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.common.token.NetworkProbes;
import com.game.discovery.presence.PlayerPushes;
import com.game.discovery.proto.PlayerPresence;
import com.game.match.global.GlobalMatchService;
import com.game.match.global.GlobalMatchStore;
import com.game.match.global.pb.GlobalChallengeRow;
import com.game.match.id.MatchIds;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MatchMetrics.ChallengeResult;
import com.game.match.metrics.MatchMetrics.ChallengeStage;
import com.game.match.metrics.MatchMetrics.PushKind;
import com.game.match.port.PlayerPusher;
import com.game.match.port.PlayerStatusReader;
import com.game.match.ranked.PlayModeCatalog;
import com.game.match.ranked.RankedStore;
import com.game.match.ranked.RankedTables;
import com.game.match.support.MatchModes;
import com.game.match.support.MatchTip;
import com.game.match.support.MatchTips;
import com.game.proto.CustomDuelRules;
import com.game.proto.MessageContent;
import com.game.proto.RankedMatchContext;
import com.game.proto.RankedMemberLoadout;
import com.game.proto.RankedPresetSelection;
import com.game.proto.match.ChallengeInviteS2C;
import com.game.proto.match.ChallengePlayerRequest;
import com.game.proto.match.ChallengePlayerResponse;
import com.game.proto.match.ChallengeResultS2C;
import com.game.proto.match.RespondChallengeRequest;
import com.game.proto.match.RespondChallengeResponse;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 切磋（场景发起 PK）：152 ChallengePlayer 与 151 RespondChallenge（match-spec §6；基线 {@code go/match/internal/logic/global_challenge.go}）。
 * <ul>
 *   <li>以落库的邀请原件、双方原归属和原请求的决定为准；接受与全员成局在同一事务里。</li>
 *   <li>{@code expires_at_ms} 与过期判定取数据库时钟，不用实例墙钟。</li>
 *   <li>身份保留{@code SessionContext}原账号与修订，请求体里的{@code player_id}忽略；通知的{@code challenger_name}只取公开角色名，缺失留空。</li>
 * </ul>
 *
 * <p><b>发起时只做咨询性检查，不冻结任何人</b>；应战时对双方的战斗锁再查一遍，冻结发生在接受的那个事务（占住双方）与随后的备战。
 * 读战斗锁失败回 16004。切磋不检查双方的排队票据，也不计分。154 只在作出决定时推；开局失败不补推，客户端按成局状态收口。
 *
 * <p><b>线程</b>：两个入口在 {@code match-worker} 上调用，阻塞等数据库与 Redis（至多到请求截止）。推送是异步的：156 的结果要决定应答，所以在工作
 * 线程上等它（截止内）；154 的结果只计数。计数在 {@code match-push} 执行器上做（推送的 stage 在 Redis 客户端线程上完成，不许在上面阻塞）。
 * 线程安全，无可变状态。
 */
public final class ChallengeService {

    private static final Logger log = LoggerFactory.getLogger(ChallengeService.class);
    /** 论剑 V7「不服再战」发起时效窗口：仅允许在原 1V1 论剑终局后 10 分钟内发起（对齐 Go rankedRematchMaxWindowMs）。 */
    static final long RANKED_REMATCH_MAX_WINDOW_MS = 10L * 60L * 1000L;

    private final PlayModeCatalog playModes;
    private final PlayerStatusReader players;
    private final GlobalMatchService global;
    private final MatchIds ids;
    private final PlayerPusher pusher;
    private final MatchMetrics metrics;
    private final Executor pushExecutor;
    private final long challengeTtlMs;
    private final int inviteMessageId;
    private final int resultMessageId;
    private RankedStore rankedStore;
    private RankedTables rankedTables;
    private java.util.function.BiFunction<Long,Deadline,String> publicNames=(player,deadline)->"";
    public ChallengeService withRanked(RankedStore rankedStore, RankedTables rankedTables) {
        this.rankedStore = rankedStore;
        this.rankedTables = rankedTables != null ? rankedTables : (rankedStore != null ? rankedStore.tables() : null);
        return this;
    }
    public ChallengeService withPublicNames(java.util.function.BiFunction<Long,Deadline,String> names){this.publicNames=Objects.requireNonNull(names);return this;}

    /** 校验道友切磋坊 / 论剑 V7 自定义切磋规则（对齐 Go {@code validateCustomDuelRules}）。 */
    public static boolean isValidCustomDuelRules(CustomDuelRules rules) {
        if (rules == null) {
            return true;
        }
        int roundLimit = rules.getRoundLimitOverride();
        if (roundLimit != 0 && roundLimit != 8 && roundLimit != 12 && roundLimit != 20) {
            return false;
        }
        int banSlots = rules.getSkillBanSlotsPerTeam();
        if (banSlots != 0 && banSlots != 3) {
            return false;
        }
        if (rules.getUseFreePreset() && banSlots > 0) {
            return false;
        }
        // 论剑 V7「不服再战」固定为正式自养 1V1 复仇切磋，不允许混用免费 3×3 预设。
        if (rules.getRematchSourceBattleId() != 0L && rules.getUseFreePreset()) {
            return false;
        }
        com.game.proto.SkillCloneRuleKind cloneRule = rules.getSkillCloneRule();
        if (cloneRule == com.game.proto.SkillCloneRuleKind.UNRECOGNIZED) {
            return false;
        }
        if (cloneRule != com.game.proto.SkillCloneRuleKind.SKILL_CLONE_NONE
                && (!rules.getUseFreePreset() || banSlots > 0 || rules.getRematchSourceBattleId() != 0L)) {
            return false;
        }
        return true;
    }

    /**
     * 为道友切磋坊公平 3×3 免费模板构建非计分上下文（season_id=0, use_free_preset=true）；模板搭配非法返回 null。技能克隆切磋双方同一套缺省角色、
     * 不带宠物，各自选的预设不算；其余每侧只有一人，要三人成队才开放的支援预设（{@code RankedPreset.min_pvp_team_size}）不提供，场景快照还会再拦一次。
     */
    public static RankedMatchContext buildCustomDuelFreePresetContext(
            RankedTables tables, long challengerId, long responderId,
            CustomDuelRules rules, int responderCharPresetId, int responderPetPresetId) {
        int ruleVersion = 0;
        String fingerprint = "";
        int defChar = 101;
        int defPet = 201;
        if (tables != null) {
            ruleVersion = tables.ruleVersion();
            fingerprint = tables.configFingerprint();
            defChar = tables.rule().getDefaultCharacterPresetId();
            defPet = tables.rule().getDefaultPetPresetId();
        }
        var cloneRule = rules == null ? com.game.proto.SkillCloneRuleKind.SKILL_CLONE_NONE : rules.getSkillCloneRule();
        boolean clone = cloneRule != com.game.proto.SkillCloneRuleKind.SKILL_CLONE_NONE;
        int chChar = clone || rules == null || rules.getChallengerCharacterPresetId() == 0 ? defChar : rules.getChallengerCharacterPresetId();
        int respChar = clone || responderCharPresetId == 0 ? defChar : responderCharPresetId;
        int chPet = clone ? 0 : rules == null || rules.getChallengerPetPresetId() == 0 ? defPet : rules.getChallengerPetPresetId();
        int respPet = clone ? 0 : responderPetPresetId == 0 ? defPet : responderPetPresetId;
        if (!clone && tables != null && (!tables.isValidPair(chChar, chPet) || !tables.isValidPair(respChar, respPet)
                || !java.util.stream.IntStream.of(chChar, chPet, respChar, respPet).allMatch(preset -> tables.isAvailableForPvpTeamSize(preset, 1)))) {
            return null;
        }
        RankedMatchContext.Builder ctx = RankedMatchContext.newBuilder()
                .setSeasonId(0)
                .setRuleVersion(ruleVersion)
                .setTeamSize(1)
                .setConfigFingerprint(fingerprint)
                .setUseFreePreset(true)
                .setSkillCloneRule(cloneRule);
        return ctx
                .addMembers(RankedMemberLoadout.newBuilder()
                        .setPlayerId(challengerId)
                        .setPresets(RankedPresetSelection.newBuilder()
                                .setCharacterPresetId(chChar).setPetPresetId(chPet)))
                .addMembers(RankedMemberLoadout.newBuilder()
                        .setPlayerId(responderId)
                        .setPresets(RankedPresetSelection.newBuilder()
                                .setCharacterPresetId(respChar).setPetPresetId(respPet)))
                .build();
    }

    /**
     * @param pushExecutor    {@code match-push}（测试可传 {@code Runnable::run}）
     * @param challengeTtlMs  邀请的寿命（{@code game.match.challenge-ttl}，缺省 60 s；客户端可见：156 的 {@code expires_at_ms}）
     * @param inviteMessageId 156（{@code MatchService.NotifyChallengeInvite} 的消息号，经 {@code MessageIdRegistry} 取）
     * @param resultMessageId 154（{@code MatchService.NotifyChallengeResult}）
     */
    public ChallengeService(PlayModeCatalog playModes, PlayerStatusReader players, GlobalMatchService global, MatchIds ids, PlayerPusher pusher,
                            MatchMetrics metrics, Executor pushExecutor, long challengeTtlMs, int inviteMessageId, int resultMessageId) {
        this.playModes = Objects.requireNonNull(playModes, "playModes");
        this.players = Objects.requireNonNull(players, "players");
        this.global = Objects.requireNonNull(global, "global");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.pusher = Objects.requireNonNull(pusher, "pusher");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.pushExecutor = Objects.requireNonNull(pushExecutor, "pushExecutor");
        if (challengeTtlMs < 1) {
            throw new IllegalArgumentException("切磋邀请的 TTL 必须 ≥ 1 ms: " + challengeTtlMs);
        }
        this.challengeTtlMs = challengeTtlMs;
        this.inviteMessageId = inviteMessageId;
        this.resultMessageId = resultMessageId;
        global.challengeNotifications(this::pushDecision); // 接受的那一局提交成局时回调，恢复扫描补完的也一样
    }

    /** 决定已经落库：接受推双方（先发起者），拒绝只推发起者。 */
    private void pushDecision(GlobalChallengeRow decided) {
        if (decided.getState() != 2 && decided.getState() != 3) {
            return;
        }
        boolean accepted = decided.getState() == 2;
        pushResult(decided.getChallengerId(), decided.getChallengeId(), accepted, decided.getTargetId());
        if (accepted) {
            pushResult(decided.getTargetId(), decided.getChallengeId(), true, decided.getTargetId());
        }
    }

    // ================================================================ 152 ChallengePlayer

    /**
     * 发起切磋（§6.1 的 11 行，顺序即语义）。成功时目标收到 156，应答只带 {@code challenge_id}；任何拒绝都只带 {@code error_message}。
     * 永不抛依赖异常（故障都落在 16004 里）。
     */
    public ChallengePlayerResponse challenge(SessionContext session, ChallengePlayerRequest request, Deadline d) {
        long challengerId = session.getPlayerId();
        if (challengerId == 0) {
            return inviteRejected(ChallengeResult.INTERNAL, MatchTip.NO_IDENTITY);
        }
        long targetId = request.getTargetPlayerId();
        if (targetId == 0 || targetId == challengerId) {
            return inviteRejected(ChallengeResult.SELF, MatchTip.CHALLENGE_SELF);
        }
        // 切磋只能用玩法表里开放的模板，客户端任填的 battle_config_id 一律拒绝
        if (!playModes.open(MatchModes.PVP_CHALLENGE, request.getBattleConfigId())) {
            return inviteRejected(ChallengeResult.TEMPLATE_NOT_OPEN, MatchTip.JOIN_MODE_NOT_OPEN);
        }
        CustomDuelRules customRules = request.hasCustomRules() ? request.getCustomRules() : null;
        if (!isValidCustomDuelRules(customRules)) {
            return inviteRejected(ChallengeResult.INVALID_RULES, MatchTip.CHALLENGE_INVALID_RULES);
        }
        if (customRules != null && customRules.getRematchSourceBattleId() != 0L) {
            if (rankedStore == null) {
                return inviteRejected(ChallengeResult.EXPIRED, MatchTip.CHALLENGE_EXPIRED);
            }
            try {
                if (!rankedStore.validateRankedRematchSource(
                        customRules.getRematchSourceBattleId(), challengerId, targetId, RANKED_REMATCH_MAX_WINDOW_MS)) {
                    return inviteRejected(ChallengeResult.EXPIRED, MatchTip.CHALLENGE_EXPIRED);
                }
            } catch (SQLException e) {
                log.error("[challenge] 校验论剑再战原对局失败 battle={} challenger={} target={}",
                        id(customRules.getRematchSourceBattleId()), id(challengerId), id(targetId), e);
                return inviteRejected(ChallengeResult.INTERNAL, MatchTip.BUSY);
            }
        }
        // 咨询性检查双方的战斗锁（权威复查在应战时做），再看目标在不在线（邀请弹窗要经 gate 推到目标客户端）：在线目录有条目 = 在游戏里
        Optional<PlayerPresence> presence;
        try {
            if (players.inBattle(challengerId, d)) {
                return inviteRejected(ChallengeResult.SELF_BUSY, MatchTip.CHALLENGE_SELF_BUSY);
            }
            if (players.inBattle(targetId, d)) {
                return inviteRejected(ChallengeResult.TARGET_BUSY, MatchTip.CHALLENGE_TARGET_BUSY);
            }
            presence = players.presence(targetId, d);
        } catch (Deadline.DependencyException e) {
            log.error("[challenge] failed to read player state challenger={} target={}", id(challengerId), id(targetId), e);
            return inviteRejected(ChallengeResult.INTERNAL, MatchTip.BUSY);
        }
        if (presence.isEmpty()) {
            return inviteRejected(ChallengeResult.TARGET_OFFLINE, MatchTip.CHALLENGE_TARGET_OFFLINE);
        }
        // challenge_id 与 battle_id 同源；发不出（租约无效 / 已丢失、时钟回拨）绝不拿别的号顶替
        OptionalLong issued = ids.nextChallengeId();
        if (issued.isEmpty()) {
            log.error("[challenge] challenge_id 发号失败（发号租约无效或时钟回拨） challenger={}", id(challengerId));
            return inviteRejected(ChallengeResult.INTERNAL, MatchTip.BUSY);
        }
        long challengeId = issued.getAsLong();
        int configId = request.getBattleConfigId();
        long effectiveTtlMs = (customRules != null && customRules.getRematchSourceBattleId() != 0L)
                ? Math.min(challengeTtlMs, 15_000L)
                : challengeTtlMs;
        ByteString rulesPayload = customRules != null
                ? ByteString.copyFrom(NetworkProbes.bytes(customRules))
                : ByteString.EMPTY;

        GlobalChallengeRow invited;
        try {
            invited = global.store().invite(session, challengeId, targetId, configId, effectiveTtlMs, rulesPayload);
        } catch (Deadline.DependencyException e) {
            if (GlobalMatchStore.ChallengeRefusedException.in(e) != null) {
                // 双方之一的归属已变或角色冻结：事务已回滚，邀请确定没写
                return inviteRejected(ChallengeResult.EXPIRED, MatchTip.CHALLENGE_EXPIRED);
            }
            // 结局不明：可能已经写了。原件留着，同正文重试会回原编号
            log.error("[challenge] invitation not confirmed challenge={} target={}", id(challengeId), id(targetId), e);
            return inviteRejected(ChallengeResult.INTERNAL, MatchTip.BUSY);
        }
        if (invited == null) {
            return inviteRejected(ChallengeResult.PENDING, MatchTip.CHALLENGE_PENDING);
        }
        challengeId = invited.getChallengeId();

        ChallengeInviteS2C.Builder inviteBuilder = ChallengeInviteS2C.newBuilder()
                .setChallengeId(challengeId)
                .setChallengerId(challengerId)
                .setChallengerName(publicName(challengerId,d))
                .setBattleConfigId(configId)
                .setExpiresAtMs(invited.getExpiresMs());
        if (request.hasCustomRules()) {
            inviteBuilder.setCustomRules(request.getCustomRules());
        }
        ChallengeInviteS2C invite = inviteBuilder.build();
        PlayerPushes.Outcome pushed;
        try {
            pushed = d.await(push(PushKind.INVITE, targetId, inviteMessageId, invite, challengeId), "推切磋邀请");
        } catch (Deadline.DependencyException e) {
            pushed = null; // 推送异常完成 / 截止内没有结果：与目标刚好下线走同一个出口（原因已在推送回调里记过日志）
        }
        if (pushed != PlayerPushes.Outcome.SENT) {
            log.warn("[challenge] invitation was not delivered challenge={} target={} outcome={}", id(challengeId), id(targetId),
                    pushed == null ? "error" : pushed);
            // 邀请已经提交，推送失败不撤销：带上编号，同正文重试会重推原编号且不刷新有效期
            return inviteRejected(ChallengeResult.PUSH_FAILED, MatchTip.CHALLENGE_INVITE_PUSH_FAILED).toBuilder().setChallengeId(challengeId).build();
        }

        log.info("[challenge] 挑战已发起 challenge={} challenger={} target={} config={}", id(challengeId), id(challengerId), id(targetId),
                Integer.toUnsignedString(configId));
        metrics.challenge(ChallengeStage.INVITE, ChallengeResult.OK);
        return MatchTips.challengeSent(challengeId);
    }

    // ================================================================ 151 RespondChallenge

    /**
     * 应战 / 拒战。拒绝邀请、或接受并已成局时应答是空消息；其余带 {@code error_message}。同正文重放回原决定、不重复推。
     * 应战者换过归属、不是被邀请的人、邀请已过期都以落库的邀请原件为准。永不抛依赖异常。
     */
    public RespondChallengeResponse respond(SessionContext session, RespondChallengeRequest request, Deadline d) {
        long responderId = session.getPlayerId();
        if (responderId == 0) {
            return respondRejected(ChallengeResult.INTERNAL, MatchTip.NO_IDENTITY);
        }
        long challengeId = request.getChallengeId();
        if (d.expired() || challengeId == 0) {
            return respondRejected(ChallengeResult.EXPIRED, MatchTip.CHALLENGE_EXPIRED);
        }
        try {
            GlobalChallengeRow original = global.store().invitation(session, challengeId);
            // 只有这次应答真的作出决定才计决定
            boolean pending = original.getState() == 1;
            if (pending && request.getAccept()) {
                if (players.inBattle(original.getChallengerId(), d)) {
                    return respondRejected(ChallengeResult.CHALLENGER_BUSY, MatchTip.CHALLENGE_RESPONDER_BUSY);
                }
                if (players.inBattle(responderId, d)) {
                    return respondRejected(ChallengeResult.RESPONDER_BUSY, MatchTip.CHALLENGE_RESPONDER_BUSY);
                }
                CustomDuelRules rules = decodeCustomDuelRules(original.getCustomRulesPayload());
                if (rules != null && rules.getUseFreePreset() && buildCustomDuelFreePresetContext(rankedTables, original.getChallengerId(),
                        original.getTargetId(), rules, request.getResponderCharacterPresetId(), request.getResponderPetPresetId()) == null) {
                    return respondRejected(ChallengeResult.PRESET_INVALID, MatchTip.CHALLENGE_PRESET_INVALID);
                }
            }
            GlobalChallengeRow decided = global.decideChallenge(session, request, d);
            if (decided.getState() == 4) {
                return respondRejected(ChallengeResult.INTERNAL, MatchTip.BUSY);
            }
            boolean accepted = decided.getState() == 2;
            if (pending) {
                metrics.challenge(ChallengeStage.RESPOND, accepted ? ChallengeResult.ACCEPTED : ChallengeResult.DECLINED);
            }
            if (accepted) {
                global.launchCommitted(global.store().formation(decided.getBattleId())); // 双方的 154 在成局提交时已由 pushDecision 推过
            } else if (pending) {
                pushDecision(decided);
            }
            return RespondChallengeResponse.getDefaultInstance();
        } catch (RuntimeException e) {
            var refused = GlobalMatchStore.ChallengeRefusedException.in(e);
            if (refused != null) {
                return refused.notTarget() ? respondRejected(ChallengeResult.NOT_TARGET, MatchTip.CHALLENGE_NOT_TARGET)
                        : respondRejected(ChallengeResult.EXPIRED, MatchTip.CHALLENGE_EXPIRED);
            }
            log.warn("[challenge] decision is not confirmed challenge={}", id(challengeId), e);
            return respondRejected(ChallengeResult.INTERNAL, MatchTip.BUSY);
        }
    }

    // ================================================================ 内部

    /** 推一条 154（尽力而为：结果只计数，不影响应答）。 */
    private void pushResult(long toPlayerId, long challengeId, boolean accepted, long responderId) {
        push(PushKind.RESULT, toPlayerId, resultMessageId,
                ChallengeResultS2C.newBuilder().setChallengeId(challengeId).setAccepted(accepted).setResponderId(responderId).build(), challengeId);
    }

    /**
     * 推一条消息并给结果计数（计数与日志在 {@code match-push} 上）。返回的 future 在计数之后以推送的原结果完成；推送异常时异常完成。
     */
    private CompletableFuture<PlayerPushes.Outcome> push(PushKind kind, long toPlayerId, int messageId, MessageLite body, long challengeId) {
        CompletionStage<PlayerPushes.Outcome> stage;
        try {
            stage = pusher.push(toPlayerId, MessageContent.newBuilder().setMessageId(messageId).setSerializedMessage(body.toByteString()).build());
            if (stage == null) {
                stage = CompletableFuture.failedFuture(new IllegalStateException("the pusher returned no stage"));
            }
        } catch (RuntimeException e) {
            stage = CompletableFuture.failedFuture(e);
        }
        return stage.whenCompleteAsync((outcome, error) -> {
            if (error != null || outcome == null) {
                metrics.pushError(kind);
                log.error("[challenge] 推送失败 message_id={} player={} challenge={}", messageId, id(toPlayerId), id(challengeId), error);
                return;
            }
            metrics.push(kind, outcome);
            if (outcome == PlayerPushes.Outcome.OFFLINE) {
                log.info("[challenge] 推送目标不在线，放弃 message_id={} player={} challenge={}", messageId, id(toPlayerId), id(challengeId));
            } else if (outcome != PlayerPushes.Outcome.SENT) {
                log.error("[challenge] 推送没人收（gate 不可达） message_id={} player={} challenge={}", messageId, id(toPlayerId), id(challengeId));
            }
        }, pushExecutor).toCompletableFuture();
    }

    private ChallengePlayerResponse inviteRejected(ChallengeResult result, MatchTip tip) {
        metrics.challenge(ChallengeStage.INVITE, result);
        return MatchTips.challengeRejected(tip);
    }

    private RespondChallengeResponse respondRejected(ChallengeResult result, MatchTip tip) {
        metrics.challenge(ChallengeStage.RESPOND, result);
        return MatchTips.respondRejected(tip);
    }

    private static CustomDuelRules decodeCustomDuelRules(ByteString payload) {
        if (payload == null || payload.isEmpty()) {
            return null;
        }
        try {
            return CustomDuelRules.parseFrom(payload);
        } catch (InvalidProtocolBufferException e) {
            log.warn("[challenge] 自定义切磋规则载荷损坏，按无自定义规则处理", e);
            return null;
        }
    }

    private static String id(long value) {
        return Long.toUnsignedString(value);
    }
    private String publicName(long player,Deadline deadline) {
        if(deadline.expired())return "";
        try{return Objects.requireNonNullElse(publicNames.apply(player,Deadline.after(Math.max(1,Math.min(1000,deadline.remainingMillis())))),"");}
        catch(RuntimeException unavailable){log.debug("切磋公开角色名暂缺");return "";}
    }
}
