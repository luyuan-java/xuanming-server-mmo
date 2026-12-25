package com.game.match.activity;

import com.game.common.deadline.Deadline;
import com.game.match.global.DirectIntentKinds;
import com.game.match.global.GlobalMatchService;
import com.game.match.global.GlobalMatchStore;
import com.game.match.global.pb.GlobalFormationRow;
import com.game.match.id.MatchIds;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MatchMetrics.ActivityResult;
import com.game.match.precheck.MemberPrecheck;
import com.game.match.precheck.OfflineHostedRules;
import com.game.match.ranked.RankedTables;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.eBattleActivityKind;
import com.game.proto.match.ActivityBattleReject;
import com.game.proto.match.MatchMode;
import com.game.proto.match.StartActivityBattleRequest;
import com.game.proto.match.StartActivityBattleResponse;
import com.game.proto.match.StartGuildWarBattleRequest;
import com.game.proto.match.StartGuildWarBattleResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 帮会活动、瑞兽与帮战的点名开战（match-spec §7.1、§7.2）。Dubbo 提供方（{@link MatchInternalServiceImpl}）与 dev 管理口走的是这同一个实现：
 * <ol>
 *   <li>参数校验 → {@code INVALID_ARGUMENT}；</li>
 *   <li>同一请求号已有落库的意图 → 不再预检，内容不同 {@code INVALID_ARGUMENT}、已取消 {@code INTERNAL}、否则接着办并回同一局；</li>
 *   <li>逐成员只读预检（{@link MemberPrecheck}，名单顺序，第一个不满足的人即为结论）；</li>
 *   <li>一次事务占住全员并成局（{@code GlobalMatchService.reserveDirect}），异步推进开局，同步回 {@code battle_id}。</li>
 * </ol>
 *
 * <p><b>预检的翻译（活动入口的口径，与整队入口不同，别抄混）</b>：不在线 → {@code MEMBER_OFFLINE}；有战斗锁 → {@code MEMBER_IN_BATTLE}；
 * 没有可用位置 / 有在途票据 → {@code MEMBER_NOT_READY}；一切读失败——<b>含读战斗锁出错</b>——与预算用完 → {@code INTERNAL}、offender = 0。
 * {@code INTERNAL} 可能是「已经写了但没得到确认」：调用方凭同一请求号再问。成局之后开不成的由匹配发取消结果，调用方仍须有过期兜底（§12.1 第 7 条）。
 *
 * <p>阻塞（在 {@code match-worker} 或管理口的 Tomcat 线程上调）；业务拒绝都在应答的 {@code reject} 里，永不抛依赖异常。线程安全，无可变状态。
 */
public final class ActivityBattleService {

    private static final Logger log = LoggerFactory.getLogger(ActivityBattleService.class);

    private final MemberPrecheck precheck;
    private final GlobalMatchService global;
    private final MatchIds ids;
    private final MatchMetrics metrics;
    private RankedTables rankedTables;
    private boolean offlineHostedPvp;
    public ActivityBattleService withRankedTables(RankedTables rankedTables){this.rankedTables=rankedTables;return this;}
    public ActivityBattleService withOfflineHostedPvp(boolean enabled){this.offlineHostedPvp=enabled;return this;}

    public ActivityBattleService(MemberPrecheck precheck, GlobalMatchService global, MatchIds ids, MatchMetrics metrics) {
        this.precheck = Objects.requireNonNull(precheck, "precheck");
        this.global = Objects.requireNonNull(global, "global");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
    }

    /**
     * 开一场活动战斗。
     *
     * @param deadline 预检的截止（调用方的剩余预算）
     * @return {@code reject = NONE} 时 {@code battle_id ≠ 0}、成局已落库、开局在后台推进
     */
    public StartActivityBattleResponse start(StartActivityBattleRequest request,Deadline deadline) {
        int kind=request.getActivityContext().getKindValue(); // 没有上下文时是 0（NONE）
        String invalid=ActivityRequestValidator.invalidReason(request);
        if(invalid!=null){
            log.warn("[match] invalid activity battle request: {} config={} members={}",invalid,Integer.toUnsignedString(request.getBattleConfigId()),
                    request.getMemberPlayerIdsList().stream().map(Long::toUnsignedString).toList());
            return rejected(kind,ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INVALID_ARGUMENT,0);
        }
        if(request.getActivityContext().getKind()==eBattleActivityKind.BATTLE_ACTIVITY_KIND_FESTIVAL_BEAST)return startFestivalBeast(request,kind,deadline);
        if(request.getRequestId()==0||request.getActivityContext().getLaunchRequestId()!=request.getRequestId())
            return rejected(kind,ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INVALID_ARGUMENT,0);
        try{
            var key=com.game.match.global.pb.GlobalDirectIntentRow.newBuilder().setKind(DirectIntentKinds.GUILD_ACTIVITY).setOwnerId(request.getActivityContext().getGuildId()).setRequestLow(request.getRequestId()).build();
            var old=global.store().direct(key);
            if(old!=null){if(old.getCancelled())return rejected(kind,ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL,0);
                if(!old.getPayload().equals(request.toByteString()))return rejected(kind,ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INVALID_ARGUMENT,0);
                return started(kind,old.getBattleId()!=0?global.store().formation(old.getBattleId()):reserve(key,request,MatchMode.MATCH_MODE_PVE_TEAM));}
            int bossTrialKind = rankedTables == null ? 0 : rankedTables.bossTrialKind(request.getBattleConfigId());
            boolean allowHosted = OfflineHostedRules.allowed(MatchMode.MATCH_MODE_PVE_TEAM, bossTrialKind, offlineHostedPvp);
            var checked = precheck.check(request.getMemberPlayerIdsList(), deadline, request.getMemberPlayerIds(0), allowHosted);
            if(!checked.passed())return rejectedPrecheck(kind,checked);
            return started(kind,reserve(key,request,MatchMode.MATCH_MODE_PVE_TEAM));
        }catch(RuntimeException e){log.warn("[match] activity battle intent not confirmed",e);return rejected(kind,ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL,0);}
    }
    private GlobalFormationRow reserve(com.game.match.global.pb.GlobalDirectIntentRow key,StartActivityBattleRequest request,MatchMode mode) {
        return global.reserveDirect(key,request.toByteString(),mode.getNumber(),request.getBattleConfigId(),request.getMemberPlayerIdsList(),Map.of(),0,request.getActivityContext());
    }
    /** 成局已落库：推进开局、计一次受理、回原局。 */
    private StartActivityBattleResponse started(int kind,GlobalFormationRow formation) {
        if(formation==null||formation.getBattleId()==0||formation.getState()<1||formation.getState()>5)
            throw new IllegalStateException("the activity formation is missing or in an unknown state");
        global.launchCommitted(formation);
        metrics.activityBattle(kind,ActivityResult.STARTED);
        return StartActivityBattleResponse.newBuilder().setBattleId(formation.getBattleId()).setFormationState(formation.getState())
                .setAdmittedAtMs(formation.getCreatedMs()).build();
    }

    private StartActivityBattleResponse startFestivalBeast(StartActivityBattleRequest request, int kind, Deadline deadline) {
        if (rankedTables != null && rankedTables.bossTrialKind(request.getBattleConfigId())
                != RankedTables.BOSS_TRIAL_KIND_FESTIVAL_BEAST) {
            return rejected(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INVALID_ARGUMENT, 0);
        }
        try {
            long playerId = request.getMemberPlayerIds(0);
            var key = com.game.match.global.pb.GlobalDirectIntentRow.newBuilder()
                    .setKind(DirectIntentKinds.FESTIVAL_BEAST)
                    .setOwnerId(playerId)
                    .setRequestHigh(request.getRequestHigh())
                    .setRequestLow(request.getRequestLow())
                    .build();
            var old = global.store().direct(key);
            if (old != null) {
                if (old.getCancelled()) return rejected(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL, 0);
                if (!old.getPayload().equals(request.toByteString())) {
                    return rejected(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INVALID_ARGUMENT, 0);
                }
                return started(kind, old.getBattleId() != 0 ? global.store().formation(old.getBattleId()) : reserve(key, request, MatchMode.MATCH_MODE_PVE_SOLO));
            }
            var checked = precheck.check(request.getMemberPlayerIdsList(), deadline);
            if (!checked.passed()) return rejectedPrecheck(kind, checked);
            return started(kind, reserve(key, request, MatchMode.MATCH_MODE_PVE_SOLO));
        } catch (GlobalMatchStore.OutsideActivityWindowException outside) {
            return rejected(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_OUTSIDE_WINDOW, 0);
        } catch (RuntimeException e) {
            log.warn("[match] festival beast battle intent not confirmed", e);
            return rejected(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL, 0);
        }
    }

    public com.game.proto.match.CancelActivityBattleResponse cancel(com.game.proto.match.CancelActivityBattleRequest request,Deadline d) {
        if(d.expired()||Thread.currentThread().isInterrupted())throw new IllegalStateException("活动取消预算结束");
        var original=request.getOriginal();
        if(!request.hasOriginal()||original.getRequestId()==0||original.getActivityContext().getLaunchRequestId()!=original.getRequestId()
            ||ActivityRequestValidator.invalidReason(original)!=null)
            throw new IllegalArgumentException("活动取消缺少完整有效原请求");
        var key=com.game.match.global.pb.GlobalDirectIntentRow.newBuilder().setKind(DirectIntentKinds.GUILD_ACTIVITY)
            .setOwnerId(original.getActivityContext().getGuildId()).setRequestLow(original.getRequestId()).build();
        var decision=global.store().cancelActivity(key,original.toByteString());
        var response=com.game.proto.match.CancelActivityBattleResponse.newBuilder().setBattleId(decision.getBattleId())
            .setRequestCancelled(decision.getCancelled()).setRequestDigest(com.game.discovery.serviceauth.ServiceCallSignatures.digest(request));
        if(decision.getBattleId()!=0) {
            var formation=global.store().formation(decision.getBattleId());
            if(formation==null||formation.getState()<1||formation.getState()>5)throw new IllegalStateException("原活动成局状态未知，保留待恢复");
            response.setFormationState(formation.getState());
        } else if(!decision.getCancelled())throw new IllegalStateException("活动取消未取得持久墓碑");
        return response.build();
    }

    private StartActivityBattleResponse rejectedPrecheck(int kind,MemberPrecheck.Result checked){
        return switch(checked.reason()){
            case OFFLINE -> rejected(kind,ActivityBattleReject.ACTIVITY_BATTLE_REJECT_MEMBER_OFFLINE,checked.offender());
            case IN_BATTLE -> rejected(kind,ActivityBattleReject.ACTIVITY_BATTLE_REJECT_MEMBER_IN_BATTLE,checked.offender());
            case NO_LOCATION,TICKET_IN_FLIGHT -> rejected(kind,ActivityBattleReject.ACTIVITY_BATTLE_REJECT_MEMBER_NOT_READY,checked.offender());
            default -> rejected(kind,ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL,0);
        };
    }

    /** 帮会全天帮战 V2 零匹配池直打开局（支持真人 PVP 与守旗阵 AI 托管，目标刚入战时带回 offender_battle_id 供一键观战）。 */
    public StartGuildWarBattleResponse startGuildWar(StartGuildWarBattleRequest request, Deadline d) {
        int kind = eBattleActivityKind.BATTLE_ACTIVITY_KIND_GUILD_WAR_VALUE;
        if (request == null || !request.hasActivityContext()
                || request.getActivityContext().getKind() != eBattleActivityKind.BATTLE_ACTIVITY_KIND_GUILD_WAR
                || !request.getActivityContext().hasGuildWar()) {
            return rejectedWar(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INVALID_ARGUMENT, 0L, 0L);
        }
        MatchMode mode = MatchMode.forNumber(request.getMatchMode());
        if (mode != MatchMode.MATCH_MODE_GUILD_WAR_PVP && mode != MatchMode.MATCH_MODE_GUILD_WAR_SIEGE) {
            return rejectedWar(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INVALID_ARGUMENT, 0L, 0L);
        }
        String invalid = invalidGuildWar(request, mode);
        if (invalid != null) {
            log.warn("[match] invalid guild war battle request: {} config={} mode={}", invalid,
                    Integer.toUnsignedString(request.getBattleConfigId()), mode);
            return rejectedWar(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INVALID_ARGUMENT, 0L, 0L);
        }
        List<BattlePlayerSnapshot> aiDefenders = request.getAiDefenderSnapshotsList();
        List<Long> humans = new ArrayList<>(request.getAttackerPlayerIdsList());
        humans.addAll(request.getDefenderPlayerIdsList());
        Map<Long, Integer> memberTeams = new LinkedHashMap<>();
        request.getAttackerPlayerIdsList().forEach(pid -> memberTeams.put(pid, 0));
        request.getDefenderPlayerIdsList().forEach(pid -> memberTeams.put(pid, 1));
        return reserveGuildWar(request, kind, mode, humans, memberTeams, aiDefenders, d);
    }

    /** 约战两边都是真人；攻旗局只有进攻方是真人，守旗快照可以没有（守方由副本模板出镇守使怪物）。回 null 表示合法。 */
    private static String invalidGuildWar(StartGuildWarBattleRequest request, MatchMode mode) {
        if (request.getActivityContext().getGuildWar().getAttackerGuildId() == 0) {
            return "attacker_guild_id is 0";
        }
        if (request.getAttackerPlayerIdsCount() < 1 || request.getAttackerPlayerIdsCount() > 5) {
            return "attacker count out of range";
        }
        int defenders = request.getDefenderPlayerIdsCount();
        int guards = request.getAiDefenderSnapshotsCount();
        if (mode == MatchMode.MATCH_MODE_GUILD_WAR_PVP) {
            if (defenders < 1 || defenders > 5) {
                return "defender count out of range for live pvp";
            }
            if (guards != 0) {
                return "live pvp must not carry ai_defender_snapshots";
            }
        } else if (defenders != 0) {
            return "siege mode must not carry human defender_player_ids";
        } else if (guards > 5) {
            return "siege mode allows at most 5 ai_defender_snapshots";
        }
        List<Long> everyone = new ArrayList<>(request.getAttackerPlayerIdsList());
        everyone.addAll(request.getDefenderPlayerIdsList());
        request.getAiDefenderSnapshotsList().forEach(guard -> everyone.add(guard.getPlayerId()));
        if (everyone.contains(0L) || everyone.stream().distinct().count() != everyone.size()) {
            return "player id is 0 or duplicated";
        }
        return null;
    }

    /** 同一场帮战只开一局；攻守阵营与守旗阵 AI 守卫快照随成局行冻结。 */
    private StartGuildWarBattleResponse reserveGuildWar(StartGuildWarBattleRequest request, int kind, MatchMode mode,
                                                        List<Long> humans, Map<Long, Integer> memberTeams,
                                                        List<BattlePlayerSnapshot> aiDefenders, Deadline d) {
        long requestId = request.getRequestId();
        if (requestId == 0L) {
            OptionalLong issued = ids.nextBattleId();
            if (issued.isEmpty()) {
                return rejectedWar(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL, 0L, 0L);
            }
            requestId = issued.getAsLong();
        }
        long ownerGuildId = request.getActivityContext().getGuildWar().getAttackerGuildId();
        com.google.protobuf.ByteString stablePayload = request.toBuilder().clearAuth().build().toByteString();
        try {
            var key = com.game.match.global.pb.GlobalDirectIntentRow.newBuilder()
                    .setKind(DirectIntentKinds.GUILD_WAR)
                    .setOwnerId(ownerGuildId)
                    .setRequestLow(requestId)
                    .build();
            var old = global.store().direct(key);
            if (old != null) {
                if (old.getCancelled()) {
                    return rejectedWar(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL, 0L, 0L);
                }
                if (!old.getPayload().equals(stablePayload)) {
                    return rejectedWar(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INVALID_ARGUMENT, 0L, 0L);
                }
                var f = old.getBattleId() != 0L
                        ? global.store().formation(old.getBattleId())
                        : global.reserveDirectGuildWar(key, stablePayload, mode.getNumber(), request.getBattleConfigId(),
                                humans, memberTeams, request.getActivityContext(), aiDefenders);
                return startedWar(kind, f);
            }
            int bossTrialKind = rankedTables == null ? 0 : rankedTables.bossTrialKind(request.getBattleConfigId());
            boolean allowHosted = OfflineHostedRules.allowed(mode, bossTrialKind, offlineHostedPvp);
            MemberPrecheck.Result checked = precheck.check(humans, d, humans.getFirst(), allowHosted);
            if (!checked.passed()) {
                return switch (checked.reason()) {
                    case OFFLINE -> rejectedWar(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_MEMBER_OFFLINE, checked.offender(), 0L);
                    case IN_BATTLE -> rejectedWar(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_MEMBER_IN_BATTLE,
                            checked.offender(), checked.offenderBattleId());
                    case NO_LOCATION, TICKET_IN_FLIGHT -> rejectedWar(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_MEMBER_NOT_READY,
                            checked.offender(), 0L);
                    default -> rejectedWar(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL, 0L, 0L);
                };
            }
            var f = global.reserveDirectGuildWar(key, stablePayload, mode.getNumber(), request.getBattleConfigId(),
                    humans, memberTeams, request.getActivityContext(), aiDefenders);
            return startedWar(kind, f);
        } catch (RuntimeException e) {
            // 并发抢点落败：点名刚被别人抢进战斗的那位，客户端可以一键观战
            if (com.game.common.player.MatchEntryAuthority.OccupiedException.in(e) != null) {
                MemberPrecheck.Result now = precheck.check(humans, d);
                if (!now.passed() && now.reason() == MemberPrecheck.Reason.IN_BATTLE) {
                    return rejectedWar(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_MEMBER_IN_BATTLE, now.offender(), now.offenderBattleId());
                }
            }
            log.warn("[match] guild war battle intent not confirmed", e);
            return rejectedWar(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL, 0L, 0L);
        }
    }

    private StartGuildWarBattleResponse startedWar(int kind, GlobalFormationRow formation) {
        if (formation == null || formation.getBattleId() == 0L || formation.getState() == 5) {
            return rejectedWar(kind, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL, 0L, 0L);
        }
        global.launchCommitted(formation);
        metrics.activityBattle(kind, ActivityResult.STARTED);
        return StartGuildWarBattleResponse.newBuilder().setBattleId(formation.getBattleId()).setFormationState(formation.getState()).build();
    }

    public StartGuildWarBattleResponse unavailableGuildWar(StartGuildWarBattleRequest request) {
        return rejectedWar(eBattleActivityKind.BATTLE_ACTIVITY_KIND_GUILD_WAR_VALUE,
                ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL, 0L, 0L);
    }

    private StartGuildWarBattleResponse rejectedWar(int kind, ActivityBattleReject reject, long offender, long offenderBattleId) {
        metrics.activityBattle(kind, switch (reject) {
            case ACTIVITY_BATTLE_REJECT_INVALID_ARGUMENT -> ActivityResult.INVALID;
            case ACTIVITY_BATTLE_REJECT_MEMBER_OFFLINE -> ActivityResult.OFFLINE;
            case ACTIVITY_BATTLE_REJECT_MEMBER_IN_BATTLE -> ActivityResult.IN_BATTLE;
            case ACTIVITY_BATTLE_REJECT_MEMBER_NOT_READY -> ActivityResult.NOT_READY;
            default -> ActivityResult.INTERNAL;
        });
        return StartGuildWarBattleResponse.newBuilder()
                .setReject(reject)
                .setOffenderPlayerId(offender)
                .setOffenderBattleId(offenderBattleId)
                .build();
    }

    /** 请求没能执行（工作池满 / 排队超预算 / 处理中出了未分类的异常）时的应答：{@code INTERNAL}、offender = 0，计入 internal。 */
    public StartActivityBattleResponse unavailable(StartActivityBattleRequest request) {
        return rejected(request.getActivityContext().getKindValue(), ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL, 0);
    }

    private StartActivityBattleResponse rejected(int kind, ActivityBattleReject reject, long offender) {
        metrics.activityBattle(kind, switch (reject) {
            case ACTIVITY_BATTLE_REJECT_INVALID_ARGUMENT -> ActivityResult.INVALID;
            case ACTIVITY_BATTLE_REJECT_MEMBER_OFFLINE -> ActivityResult.OFFLINE;
            case ACTIVITY_BATTLE_REJECT_MEMBER_IN_BATTLE -> ActivityResult.IN_BATTLE;
            case ACTIVITY_BATTLE_REJECT_MEMBER_NOT_READY -> ActivityResult.NOT_READY;
            default -> ActivityResult.INTERNAL;
        });
        return StartActivityBattleResponse.newBuilder().setReject(reject).setOffenderPlayerId(offender).build();
    }
}
