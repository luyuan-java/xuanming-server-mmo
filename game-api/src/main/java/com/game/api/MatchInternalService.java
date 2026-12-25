package com.game.api;

import com.game.proto.match.StartActivityBattleRequest;
import com.game.proto.match.StartActivityBattleResponse;
import com.game.proto.match.StartGuildWarBattleRequest;
import com.game.proto.match.StartGuildWarBattleResponse;
import com.game.proto.match.CancelActivityBattleRequest;
import com.game.proto.match.CancelActivityBattleResponse;
import java.util.concurrent.CompletableFuture;

/**
 * 帮会活动开战（基线 gRPC {@code MatchInternal.StartActivityBattle}，{@code proto/match/match_internal.proto:52-54}；match-spec §7.1、§7.2）。
 * Dubbo Triple，group {@link DubboGroups#MATCH}，由 game-match 提供。活动方法调用方是game-guild；终局提交调用方是固定原实例的game-battle。参数与返回值直接用同步来的
 * 契约类（{@code com.game.proto.match.*}，先例 {@link AccountLoginService}）。
 *
 * <p><b>隔离</b>：{@code match_internal.proto} 没有标客户端服务、不在消息号白名单，gate 只调 {@link ClientMessageService#handle}，客户端够不到这里；
 * 调用方鉴权靠 Dubbo 调用方 MAC（{@code GAME_DUBBO_SECRET}）；Cancel额外对完整protobuf正文签guild，并核绑定原摘要的match回包，
 * 独立密钥为{@code MMORPG_MATCH_INTERNAL_SECRET_GUILD}。Battle终局另用{@code MMORPG_MATCH_OUTCOME_SECRET_BATTLE}，
 * 回执绑定原方法和完整请求摘要；COMPLETE/ABORT在原formation锁下互斥，缺装配或UNKNOWN不授予个人副作用或取消完成。
 *
 * <p>契约（调用方必须知道的全部）：
 * <ul>
 *   <li><b>业务拒绝放在 {@code reject} 里</b>，Dubbo 层恒成功：{@code INVALID_ARGUMENT}（名单 1..5 人、不含 0、不重复；{@code battle_config_id ≠ 0}；
 *       上下文非空、kind 是已知值且不是 NONE、四个 id / 期键都不为 0、{@code initiator == members[0]}）；{@code MEMBER_OFFLINE} /
 *       {@code MEMBER_IN_BATTLE} / {@code MEMBER_NOT_READY} 带 {@code offender_player_id}（名单序第一个不满足的人）；其余故障（读 Redis 出错——
 *       <b>含读战斗锁出错</b>、发号失败、预算过期、过载）一律 {@code INTERNAL}、offender = 0。</li>
 *   <li><b>成功</b>（{@code reject = NONE}）：{@code battle_id ≠ 0}，全员的 matched 票已原子建好，gather 已异步启动；gather 之后失败时全员删票、
 *       不回队列。新版是否可终结须由永久终局原件决定，不能因gather异常或期限已过推断不会产生奖励。</li>
 *   <li><b>future 异常完成 = 传输失败</b>：调用方按 {@code INTERNAL} 映射，并负责「战斗可能已开始」的补登记（归 4.6）。引用必须 {@code retries = 0}。</li>
 *   <li><b>预算</b>：调用方把剩余预算（毫秒）经附件 {@code game-budget-ms} 带上（{@link com.game.api.match.MatchRpcAttachments}）；提供方在读票据之前、
 *       建票之后各检查一次，已过期 → 回滚票据、回 {@code INTERNAL}。缺附件按 {@link com.game.api.match.MatchBudgets#DEFAULT_REQUEST_BUDGET_MS}。</li>
 * </ul>
 */
public interface MatchInternalService {

    String OUTCOME_METHOD = "/match.MatchInternal/CommitBattleOutcome";
    String OUTCOME_SECRET_ENV = "MMORPG_MATCH_OUTCOME_SECRET_BATTLE";
    String LIST_PENDING_SCRIPTS_METHOD = "/match.MatchInternal/ListPendingBattleScripts";
    String REVIEW_SCRIPT_METHOD = "/match.MatchInternal/ReviewBattleScript";
    String OPS_SECRET_ENV = "MMORPG_MATCH_OPS_SECRET";
    String OPS_CALLER = "ops";
    /** 人工处置滞留成局：能替一局写下终局，用自己的调用方与密钥，不和审剧本、设精选共用。 */
    String LIST_STRANDED_METHOD = "/match.MatchInternal/ListStrandedFormations";
    String RESOLVE_STRANDED_METHOD = "/match.MatchInternal/ResolveStrandedFormation";
    String STRANDED_SECRET_ENV = "MMORPG_MATCH_MANUAL_RESOLUTION_SECRET";
    String STRANDED_CALLER = "ops-formation";
    /** 调用方 scene，与 Inbox 同一把场景密钥（{@link com.game.api.inbox.InboxCallContract#SECRET_ENV}）；回包由 match 以「方法 + /reply」签。 */
    String TERMINAL_DECISION_METHOD = "/match.MatchInternal/GetBattleTerminalDecision";

    /** Battle固定原operation/instance提交冻结的完整终局；未知提交只能重放原字节。 */
    default CompletableFuture<com.game.proto.match.CommitBattleOutcomeResponse> commitBattleOutcome(
            com.game.proto.match.CommitBattleOutcomeRequest request) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("权威终局提交尚未装配"));
    }

    CompletableFuture<StartActivityBattleResponse> startActivityBattle(StartActivityBattleRequest request);

    /** 帮会全天帮战 V2 零匹配池直打开局（支持真人 PVP 与守旗阵 AI 托管，目标刚入战时带回 offender_battle_id 供一键观战）。 */
    default CompletableFuture<StartGuildWarBattleResponse> startGuildWarBattle(StartGuildWarBattleRequest request) {
        return CompletableFuture.completedFuture(StartGuildWarBattleResponse.newBuilder()
                .setReject(com.game.proto.match.ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL).build());
    }

    /** 取消绑定完整原Start；零battle墓碑或签名的持久ABORT可确认安全取消，COMPLETE恢复原结果投递，UNKNOWN继续等待。 */
    default CompletableFuture<CancelActivityBattleResponse> cancelActivityBattle(CancelActivityBattleRequest request) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("活动取消尚未装配，原请求仍须恢复"));
    }

    /**
     * 场景在冻结到期、道具预留与战书银两复核时只读查一局的 SQL 终局。读失败带内 {@code retry}；没配密钥、签名不符、{@code battle_id} 为 0 异常完成。
     * 调用方核不过回包签名或 {@code request_digest} 时一律按「没问到」处理。
     */
    default CompletableFuture<com.game.proto.match.GetBattleTerminalDecisionResponse> getBattleTerminalDecision(
            com.game.proto.match.GetBattleTerminalDecisionRequest request) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("battle terminal query is not implemented by this provider"));
    }

    /** 运营拉取待审玩家战斗剧本列表（387，调用方 ops，带内拒绝）。 */
    default CompletableFuture<com.game.proto.match.ListPendingBattleScriptsResponse> listPendingBattleScripts(
            com.game.proto.match.ListPendingBattleScriptsRequest request) {
        return CompletableFuture.completedFuture(com.game.proto.match.ListPendingBattleScriptsResponse.newBuilder()
                .setReject(com.game.proto.match.BattleScriptReviewReject.BATTLE_SCRIPT_REVIEW_REJECT_DENIED).build());
    }

    /** 运营审核一版待审玩家战斗剧本（388，调用方 ops，按 revision CAS，带内拒绝）。 */
    default CompletableFuture<com.game.proto.match.ReviewBattleScriptResponse> reviewBattleScript(
            com.game.proto.match.ReviewBattleScriptRequest request) {
        return CompletableFuture.completedFuture(com.game.proto.match.ReviewBattleScriptResponse.newBuilder()
                .setReject(com.game.proto.match.BattleScriptReviewReject.BATTLE_SCRIPT_REVIEW_REJECT_DENIED).build());
    }

    /**
     * 列出过了截止加宽限仍没有终局的成局（{@code docs/ops/match-stranded-formation-runbook.md}），只读，按局号翻页。没读成带内 {@code retry}；
     * 入口没开、签名不符是 {@link SecurityException}，参数不合法是 {@link IllegalArgumentException}。
     */
    default CompletableFuture<com.game.proto.match.ListStrandedFormationsResponse> listStrandedFormations(
            com.game.proto.match.ListStrandedFormationsRequest request) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("stranded formations are not implemented by this provider"));
    }

    /**
     * 查一局（SHOW）、锁内演练（DRY_RUN）或作废（ABORT，必带双人复核批准记录）。没写库的结论都在回包里；作废以
     * {@link SecurityException}、{@link IllegalArgumentException} 之外的异常完成 = 结果未知，先 SHOW 再说。
     */
    default CompletableFuture<com.game.proto.match.ResolveStrandedFormationResponse> resolveStrandedFormation(
            com.game.proto.match.ResolveStrandedFormationRequest request) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("stranded formations are not implemented by this provider"));
    }

    /**
     * 账号注销删角后的匹配域收尾清理（幂等）：删评分并写入待摘榜发件箱（异步向 rank 摘除并立墓碑）、删战斗剧本与选用（保留审核流水）、
     * 删论剑个人与战报列表。可以分批，一批一个事务。
     *
     * @return true 已经没有剩；false 这一批提交了、还有剩，调用方接着调。清不下去以异常完成，调用方下一轮再来
     */
    default CompletableFuture<Boolean> purgeRemovedRole(long playerId) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("match role purge is not implemented by this provider"));
    }
}
