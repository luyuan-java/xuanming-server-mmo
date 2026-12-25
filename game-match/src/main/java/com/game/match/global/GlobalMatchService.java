package com.game.match.global;

import com.game.api.BattleNodeService;
import com.game.api.proto.*;
import com.game.api.rpc.NodeRpcClients;
import com.game.common.deadline.Deadline;
import com.game.common.release.ReleaseTrack;
import com.game.common.token.NetworkProbes;
import com.game.common.zone.MergedZoneResolver;
import com.game.discovery.NodeDirectory;
import com.game.match.MatchProperties;
import com.game.match.gather.*;
import com.game.match.global.pb.*;
import com.game.match.id.MatchIds;
import com.game.match.metrics.MatchMetrics.MatcherRound;
import com.game.match.metrics.MatchMetrics.PoolClaim;
import com.game.match.metrics.MatchMetrics.ReissueResult;
import com.game.match.metrics.MatchMetrics.ZoneMix;
import com.game.match.port.NodeCalls;
import com.game.match.port.PlayerStatusReader;
import com.game.match.proto.BattlePlacement;
import com.game.match.rating.RatingReader;
import com.game.match.support.*;
import com.game.proto.*;
import com.game.proto.match.*;
import com.google.protobuf.ByteString;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 全球匹配完整提交边界：SQL 成局后只对固定节点固定操作备战/建房，UNKNOWN 永不释放玩家。 */
public final class GlobalMatchService implements AutoCloseable {
    private static final Logger log=LoggerFactory.getLogger(GlobalMatchService.class);
    private final GlobalMatchStore store;
    private final GlobalMatchProperties config;
    private final MatchProperties props;
    private final NodeDirectory<BattleNodeInfo> directory;
    private final MatchIds ids;
    private final RatingReader ratings;
    private final ScenePreparer scenes;
    private final NodeCalls<BattleNodeService> calls;
    private final PlayerStatusReader players;
    private final GatherHooks hooks;
    private com.game.match.metrics.MatchMetrics metrics;
    public GlobalMatchService withMetrics(com.game.match.metrics.MatchMetrics metrics) {
        this.metrics = Objects.requireNonNull(metrics);
        metrics.bindInflightGathers(() -> config.gatherSlots() - slots.availablePermits());
        return this;
    }
    private com.game.match.spectate.SqlSpectateStore spectators;
    public GlobalMatchService withSpectators(com.game.match.spectate.SqlSpectateStore spectators){this.spectators=spectators;return this;}
    private volatile com.game.common.workshard.WorkShard.Membership workShard;
    private volatile com.game.common.workshard.LoopLiveness liveness;
    /** 挂载全服 64 片 HRW 后台分工（成局按 battle_id、已建房票与准入恢复按 player_id / owner_id；空成员表全做保活）。 */
    public GlobalMatchService withWorkShard(com.game.common.workshard.WorkShard.Membership membership){this.workShard=membership;return this;}
    /** 挂载后台循环活性探针与每轮 Throwable 兜底。 */
    public GlobalMatchService withLiveness(com.game.common.workshard.LoopLiveness liveness){this.liveness=liveness;return this;}
    private com.game.common.workshard.WorkShard.SqlFilter shardFilter(String namespace, String column) {
        var m = this.workShard;
        return m == null ? com.game.common.workshard.WorkShard.SqlFilter.ALL : m.sqlFilter(namespace, column);
    }
    private void exitSpectators(List<ObserverExitOriginal> originals,Deadline deadline){
        if(originals.isEmpty())return;
        if(spectators==null)throw new IllegalStateException("原观战退出SQL端口未装配");
        for(var original:originals)spectators.releaseExit(original,deadline);
    }
    private final java.security.SecureRandom seeds=new java.security.SecureRandom();
    private final ExecutorService workers=Executors.newVirtualThreadPerTaskExecutor();
    /** 本副本同时备战的成局数：提交之前先占，占不到的组留到下一轮。 */
    private final Semaphore slots;
    /** 本副本的战斗节点选点熔断：只影响选谁，能不能建房仍由战斗服的准入闸判定。 */
    private final BattleNodeFuse fuse=new BattleNodeFuse(GlobalMatchService::monotonicMs);
    private static long monotonicMs(){return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());}
    /** 稳定轨道上登记的战斗节点。测速目标、机房集合都只看它：金丝雀节点只在 {@link #pick} 里给全员金丝雀的一局用。 */
    private List<BattleNodeInfo> stableNodes(){return ReleaseTrack.filterCandidates(ReleaseTrack.STABLE,directory.list(0),BattleNodeInfo::getReleaseTrack,null);}
    private List<BattleNodeInfo> battleNodes(){return fuse.selectable(stableNodes());}
    /** 玩法入口白名单；没装配就是都不开放。 */
    private com.game.match.ranked.PlayModeCatalog playModes=com.game.match.ranked.PlayModeCatalog.of(List.of(),List.of());
    public GlobalMatchService withPlayModes(com.game.match.ranked.PlayModeCatalog catalog){this.playModes=Objects.requireNonNull(catalog);return this;}
    /** 生死状的资费：由规则表算出，随付费人的备战请求交给他的场景扣。 */
    private Function<JianghuDuelBattleContext,JianghuDuelPrepareFee> duelFees;
    public GlobalMatchService withDuelFees(Function<JianghuDuelBattleContext,JianghuDuelPrepareFee> fees){this.duelFees=Objects.requireNonNull(fees);return this;}
    /** 生死状建房成功之后调一次（发开战公告）。 */
    private java.util.function.BiConsumer<Long,JianghuDuelBattleContext> duelStarted=(battle,duel)->{};
    public GlobalMatchService withDuelStarted(java.util.function.BiConsumer<Long,JianghuDuelBattleContext> notice){this.duelStarted=Objects.requireNonNull(notice);return this;}
    /** 战斗服的地址上还有没有活着的 Pod；没装配（不在 K8s 里）就不提供这类证据。 */
    private java.util.function.Predicate<String> podGone=host->false;
    public GlobalMatchService withPodLookup(java.util.function.Predicate<String> lookup){this.podGone=Objects.requireNonNull(lookup);return this;}
    private final Set<Long> running=ConcurrentHashMap.newKeySet();
    // 翻页位置只影响从哪里接着扫，丢了就从队首重来，不参与权威状态。
    private long readyMs,readyPlayer;
    /** 各撮合段上一页的最后一个；只在撮合线程上用。 */
    private final Map<String,GlobalQueueUnitRow> cursors=new HashMap<>();
    private final PoolSegmentPlanner.Rotation rotation=new PoolSegmentPlanner.Rotation();
    private MatchScope scope=MatchScope.OPEN;
    private Supplier<MergedZoneResolver> mergedZones=()->MergedZoneResolver.of(Map.of());
    /** 撮合的范围树与合服映射；与存储层提交点复核用的必须是同一份。 */
    GlobalMatchService withScope(MatchScope scope,Supplier<MergedZoneResolver> mergedZones){this.scope=Objects.requireNonNull(scope);this.mergedZones=Objects.requireNonNull(mergedZones);return this;}
    /** 本副本正在往各战斗实例上备战的局数：目录里的房间数靠心跳更新，刚选中的还没算进去。 */
    private final Map<String,Integer> preparing=new ConcurrentHashMap<>();
    private volatile java.util.function.Consumer<GlobalChallengeRow> challengeNotifications=row->{};
    public void challengeNotifications(java.util.function.Consumer<GlobalChallengeRow> notifications){challengeNotifications=Objects.requireNonNull(notifications);}

    public GlobalMatchService(GlobalMatchStore store,GlobalMatchProperties config,MatchProperties props,
            NodeDirectory<BattleNodeInfo> directory,MatchIds ids,RatingReader ratings,ScenePreparer scenes,
            NodeCalls<BattleNodeService> calls,PlayerStatusReader players,GatherHooks hooks) {
        this.store=store;this.config=config;this.props=props;this.directory=directory;this.ids=ids;this.ratings=ratings;
        this.scenes=scenes;this.calls=calls;this.players=players;this.hooks=hooks;
        this.slots=new Semaphore(config.gatherSlots());
    }
    private final ScheduledExecutorService admissionTimer=Executors.newScheduledThreadPool(2,Thread.ofPlatform().name("match-admission-recovery-",0).factory());
    private final Semaphore joinRecoverySlots=new Semaphore(2),directRecoverySlots=new Semaphore(2);
    private final Set<String> admissions=ConcurrentHashMap.newKeySet();
    private GlobalJoinIntentRow joinUpper;
    private GlobalDirectIntentRow directUpper;
    private long joinPlayer,joinHigh,joinLow,directOwner,directHigh,directLow;
    private int directKind;
    /** 两条独立有界恢复循环，只沿永久原件推进；游标是可丢缓存，不授予业务权限。 */
    public void closeRoots(String run){store.closeRoots(run);}
    /** 停机排空：先停后台轮次，再等手上的活收尾。没办完的原件都在库里，留给下次启动的恢复循环接着办（同 Go {@code StopAndReport}）。 */
    public boolean stopAndReport(long timeoutNanos)throws InterruptedException{
        if(!store.rootsClosed())return false;
        long until=System.nanoTime()+Math.max(0,timeoutNanos);admissionTimer.shutdown();
        if(!admissionTimer.awaitTermination(Math.max(0,until-System.nanoTime()),TimeUnit.NANOSECONDS))return false;
        workers.shutdown();return workers.awaitTermination(Math.max(0,until-System.nanoTime()),TimeUnit.NANOSECONDS)
                &&running.isEmpty()&&admissions.isEmpty();
    }
    public void start(){
        for(var row:config.subPools())if(playModes.pools().stream().noneMatch(pool->pool.mode()==row.mode()&&pool.configId()==row.configId()&&pool.players()>1))
            log.error("[match] game.match.global.sub-pools entry mode={} config={} matches no open multi-player queue and has no effect",row.mode(),Integer.toUnsignedString(row.configId()));
        admissionTimer.scheduleWithFixedDelay(()->{try{watchSuspects();}catch(Throwable failure){log.warn("[match] suspect battle sweep failed",failure);}},1000,1000,TimeUnit.MILLISECONDS);
        admissionTimer.scheduleWithFixedDelay(()->{try{recoverJoins();}catch(Throwable failure){log.warn("原Join恢复扫描待重读，类别={}",failure.getClass().getSimpleName());}},500,500,TimeUnit.MILLISECONDS);
        admissionTimer.scheduleWithFixedDelay(()->{try{recoverDirects();}catch(Throwable failure){log.warn("原direct恢复扫描待重读，类别={}",failure.getClass().getSimpleName());}},500,500,TimeUnit.MILLISECONDS);
    }
    private void recoverJoins(){
        var filter=shardFilter("match_join_intent","player_id");
        if(filter.isNone()){joinUpper=null;return;}
        if(joinUpper==null){joinUpper=store.pendingJoinUpper(filter);joinPlayer=joinHigh=joinLow=0;if(joinUpper==null)return;}
        var rows=store.pendingJoins(joinPlayer,joinHigh,joinLow,joinUpper,filter);if(rows.isEmpty()){joinUpper=null;return;}
        for(var row:rows){String key="j:"+Long.toUnsignedString(row.getPlayerId())+":"+row.getRequestId();
            if(admissions.contains(key)){advanceJoin(row);continue;}if(!joinRecoverySlots.tryAcquire())return;
            if(!admissions.add(key)){joinRecoverySlots.release();advanceJoin(row);continue;}
            try{workers.execute(()->{try{resumeJoin(row,Deadline.after(3000));}catch(RuntimeException unknown){log.debug("原Join未确认，保留原票待恢复");}finally{admissions.remove(key);joinRecoverySlots.release();}});advanceJoin(row);}
            catch(RejectedExecutionException closing){admissions.remove(key);joinRecoverySlots.release();return;}
        }
    }
    private void advanceJoin(GlobalJoinIntentRow row){joinPlayer=row.getPlayerId();joinHigh=row.getRequestHigh();joinLow=row.getRequestLow();}
    private void recoverDirects(){
        var filter=shardFilter("match_direct_intent","owner_id");
        if(filter.isNone()){directUpper=null;return;}
        if(directUpper==null){directUpper=store.pendingDirectUpper(filter);directKind=0;directOwner=directHigh=directLow=0;if(directUpper==null)return;}
        var rows=store.pendingDirects(directKind,directOwner,directHigh,directLow,directUpper,filter);if(rows.isEmpty()){directUpper=null;return;}
        for(var row:rows){String key="d:"+row.getKind()+":"+Long.toUnsignedString(row.getOwnerId())+":"+Long.toUnsignedString(row.getRequestHigh())+":"+Long.toUnsignedString(row.getRequestLow());
            if(admissions.contains(key)){advanceDirect(row);continue;}if(!directRecoverySlots.tryAcquire())return;
            if(!admissions.add(key)){directRecoverySlots.release();advanceDirect(row);continue;}
            try{workers.execute(()->{try{var formation=resumeDirect(row,Deadline.after(3000));if(formation.getBattleId()!=0&&formation.getState()<4)launchCommitted(formation);}catch(Exception unknown){log.debug("原direct未确认，保留全员原票待恢复");}finally{admissions.remove(key);directRecoverySlots.release();}});advanceDirect(row);}
            catch(RejectedExecutionException closing){admissions.remove(key);directRecoverySlots.release();return;}
        }
    }
    private void advanceDirect(GlobalDirectIntentRow row){directKind=row.getKind();directOwner=row.getOwnerId();directHigh=row.getRequestHigh();directLow=row.getRequestLow();}
    public GlobalMatchStore store(){return store;}
    private String binding(SessionContext session) {
        try {
            var original=SessionContext.newBuilder().setPlayerId(session.getPlayerId()).setAccount(session.getAccount()).setOwnerRevision(session.getOwnerRevision())
                    .setGateInstanceId(session.getGateInstanceId()).setSessionId(session.getSessionId()).build();
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(NetworkProbes.bytes(original)));
        }catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    private void current(SessionContext session,Deadline deadline) {
        if(session.getPlayerId()==0||session.getSessionId()==0||session.getAccount().isEmpty()||session.getOwnerRevision()<=0||session.getGateInstanceId().isEmpty())
            throw new IllegalArgumentException("缺少原账号/修订会话身份或超出Java修订范围");
        var presence=players.presence(session.getPlayerId(),deadline);
        if(presence.isEmpty()||!presence.get().getGateInstanceId().equals(session.getGateInstanceId())
                ||presence.get().getSessionId()!=session.getSessionId())throw new IllegalArgumentException("会话已被替换或尚未登记");
    }
    public GetNetworkProbePlanResponse plan(SessionContext session,Deadline deadline) {
        current(session,deadline);
        long stamp=store.now(),expiry=stamp+config.profileTtlSeconds()*1000L;
        String id=UUID.randomUUID().toString(),binding=binding(session);
        List<BattleNodeInfo> selected = selectProbeTargets(session.getPlayerId(), battleNodes());
        if (selected.isEmpty()) {
            return GetNetworkProbePlanResponse.newBuilder()
                    .setErrorMessage(TipInfoMessage.newBuilder()
                            .setId(com.game.table.MatchErrorTip.match_error.kMatchNoRegionWithinLatency_VALUE))
                    .build();
        }
        var response=GetNetworkProbePlanResponse.newBuilder().setRequired(true).setPlanId(id).setExpiresAtMs(expiry);
        for(var n : selected) {
            var grant=NetworkProbeGrant.newBuilder().setPlanId(id).setPlayerId(session.getPlayerId()).setSessionBinding(binding)
                    .setPhysicalRegion(n.getPhysicalRegion()).setTargetNodeId(n.getNodeId()).setTargetInstanceId(n.getInstanceId()).setExpiresAtMs(expiry).build();
            NetworkProbeTarget.Builder target = NetworkProbeTarget.newBuilder()
                    .setPhysicalRegion(n.getPhysicalRegion()).setHost(n.getClientHost())
                    .setPort(n.getClientPort()).setGrant(NetworkProbes.sign(config.probeSecret(), NetworkProbes.GRANT, grant));
            if (!n.getClientWsUrl().isEmpty()) {
                target.setWsUrl(n.getClientWsUrl());
            }
            response.addTargets(target);
        }
        store.plan(session.getPlayerId(),GlobalProbeProfile.newBuilder().setPlanId(id).setSessionBinding(binding)
                .setOwnerAccount(session.getAccount()).setOwnerRevision(session.getOwnerRevision())
                .setCanary(ReleaseTrack.parse(session.getReleaseTrack()).isCanary()).build(),expiry);
        return response.build();
    }

    /**
     * 按物理机房分组（按每机房最小 node_id 排序、上限 16 个机房），机房内按 {@code (player_id, instance_id)}
     * 做最高随机权重哈希（Rendezvous/HRW）选出单台可接纳战斗节点，避免全服探测集中打到单机。
     */
    static List<BattleNodeInfo> selectProbeTargets(long playerId, List<BattleNodeInfo> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return List.of();
        }
        Map<Integer, List<BattleNodeInfo>> byRegion = new LinkedHashMap<>();
        List<BattleNodeInfo> sorted = nodes.stream()
                .filter(n -> n.getAccepting() && n.getPhysicalRegion() != 0 && !n.getInstanceId().isBlank()
                        && !n.getClientHost().isBlank() && n.getClientPort() != 0)
                .sorted(Comparator.comparingInt(BattleNodeInfo::getNodeId)
                        .thenComparing(BattleNodeInfo::getInstanceId))
                .toList();
        for (BattleNodeInfo n : sorted) {
            List<BattleNodeInfo> bucket = byRegion.get(n.getPhysicalRegion());
            if (bucket == null) {
                if (byRegion.size() >= 16) {
                    continue;
                }
                bucket = new ArrayList<>();
                byRegion.put(n.getPhysicalRegion(), bucket);
            }
            bucket.add(n);
        }
        List<BattleNodeInfo> chosen = new ArrayList<>(byRegion.size());
        for (List<BattleNodeInfo> candidates : byRegion.values()) {
            BattleNodeInfo winner = candidates.getFirst();
            long bestScore = hrwScore(playerId, winner.getInstanceId());
            for (int i = 1; i < candidates.size(); i++) {
                BattleNodeInfo cand = candidates.get(i);
                long score = hrwScore(playerId, cand.getInstanceId());
                if (Long.compareUnsigned(score, bestScore) > 0) {
                    winner = cand;
                    bestScore = score;
                }
            }
            chosen.add(winner);
        }
        return chosen;
    }

    private static long hrwScore(long playerId, String instanceId) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] idBytes = new byte[8];
            for (int i = 7; i >= 0; i--) {
                idBytes[i] = (byte) (playerId >>> ((7 - i) * 8));
            }
            md.update(idBytes);
            md.update(instanceId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] h = md.digest();
            long v = 0;
            for (int i = 0; i < 8; i++) {
                v = (v << 8) | (h[i] & 0xFFL);
            }
            return v;
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
    public CommitNetworkProbeResponse commit(SessionContext session,CommitNetworkProbeRequest request,Deadline deadline) throws Exception {
        current(session,deadline);
        if(request.getReceiptsCount()<1||request.getReceiptsCount()>16)throw new IllegalArgumentException("回执数量无效");
        long stamp=store.now(),expiry=Long.MAX_VALUE;
        var profile=GlobalProbeProfile.newBuilder().setPlanId(request.getPlanId()).setSessionBinding(binding(session))
                .setOwnerAccount(session.getAccount()).setOwnerRevision(session.getOwnerRevision());
        Set<Integer> regions=new HashSet<>();
        for(var signed:request.getReceiptsList()) {
            if(!NetworkProbes.verify(config.probeSecret(),NetworkProbes.RECEIPT,signed))throw new IllegalArgumentException("回执签名无效");
            var r=NetworkProbeReceipt.parseFrom(signed.getPayload());var g=r.getGrant();
            if(g.getPlayerId()!=session.getPlayerId()||!g.getPlanId().equals(request.getPlanId())||!g.getSessionBinding().equals(binding(session))
                    ||g.getPhysicalRegion()==0||!regions.add(g.getPhysicalRegion())||r.getSampleCount()!=3||r.getRttMs()<1
                    ||r.getMeasuredAtMs()>stamp||r.getMeasuredAtMs()>g.getExpiresAtMs()||r.getExpiresAtMs()>g.getExpiresAtMs()
                    ||r.getExpiresAtMs()<=stamp)throw new IllegalArgumentException("回执身份或期限无效");
            expiry=Math.min(expiry,r.getExpiresAtMs());profile.addReceiptPayloads(signed.getPayload());
        }
        if(GlobalRegionPolicy.latencies(profile.build(),stamp,config.hardLatencyMs()).isEmpty())throw new IllegalArgumentException("所有机房超过硬延迟上限");
        store.commitProfile(session.getPlayerId(),profile.build(),expiry,deadline);
        return CommitNetworkProbeResponse.newBuilder().setExpiresAtMs(expiry).build();
    }
    public JoinQueueResponse join(SessionContext session,JoinQueueRequest request,Deadline deadline) {
        var response = joinOriginal(session, request, deadline);
        if (metrics != null) {
            int mode = request.getModeValue(), config = request.getBattleConfigId(), maximum = playModes.maxTeamSize(mode, config);
            boolean overLimit = response.getErrorCode() == MatchTips.MODE_NOT_OPEN && maximum > 0 && request.getTeamSize() != 0
                    && !playModes.isAllowedTeamSize(mode, config, request.getTeamSize());
            var outcome = overLimit ? com.game.match.metrics.MatchMetrics.JoinOutcome.TEAM_SIZE_OVER_LIMIT
                    : switch (response.getErrorCode()) {
                        case MatchTips.IN_BATTLE -> com.game.match.metrics.MatchMetrics.JoinOutcome.IN_BATTLE;
                        case MatchTips.ALREADY_QUEUED -> com.game.match.metrics.MatchMetrics.JoinOutcome.ALREADY_QUEUED;
                        case MatchTips.MODE_NOT_OPEN -> com.game.match.metrics.MatchMetrics.JoinOutcome.MODE_NOT_OPEN;
                        case MatchTips.TEAM_SIZE_NOT_CONFIGURED -> com.game.match.metrics.MatchMetrics.JoinOutcome.NO_TEAM_SIZE;
                        case MatchTips.NOT_IN_SCENE -> com.game.match.metrics.MatchMetrics.JoinOutcome.NOT_IN_SCENE;
                        case 0 -> com.game.match.metrics.MatchMetrics.JoinOutcome.OK;
                        default -> com.game.match.metrics.MatchMetrics.JoinOutcome.INTERNAL;
                    };
            metrics.joinQueue(mode, request.getTeamSize() == 0 ? maximum : request.getTeamSize(), outcome);
        }
        return response;
    }

    /** 准入失败里玩家自己能处理的那几种对应的 tip：在战斗里、已在排队、没测过延迟、没有合格机房。0 = 都不是，按内部错误回。 */
    public static int refusalTip(Throwable failure) {
        var occupied=com.game.common.player.MatchEntryAuthority.OccupiedException.in(failure);
        if(occupied!=null)return occupied.inBattle()?MatchTips.IN_BATTLE:MatchTips.ALREADY_QUEUED;
        var probe=GlobalMatchStore.ProbeRejectedException.in(failure);
        return probe==null?0:probe.tipId();
    }
    /** 拒绝入队：两处错误码同填（client 只看其中一处也不会当成功）。 */
    private static JoinQueueResponse rejected(int tip) {
        return JoinQueueResponse.newBuilder().setErrorCode(tip).setErrorMessage(TipInfoMessage.newBuilder().setId(tip)).build();
    }

    private JoinQueueResponse joinOriginal(SessionContext session,JoinQueueRequest request,Deadline deadline) {
        try {GlobalMatchStore.validateRequestId(request.getRequestId());}
        catch(IllegalArgumentException e){return rejected(MatchTips.INVALID_PARAMETER);}
        try {
            current(session,deadline);
            var replay=store.existingJoin(session,request);
            if(replay!=null)return replay.getResponsePayload().isEmpty()?resumeJoin(replay,deadline):storedReply(replay);
            int mode=request.getModeValue(),config=request.getBattleConfigId(),maximum=playModes.maxTeamSize(mode,config);
            int size=MatchModes.requestedPlayers(mode,maximum,request.getTeamSize());
            if(mode==MatchModes.PVE_TEAM&&maximum==0)return MatchTips.joinRejected(MatchTip.JOIN_TEAM_SIZE_NOT_CONFIGURED);
            if(size<1) return MatchTips.joinRejected(mode==MatchModes.PVE_TEAM
                    ? MatchTip.JOIN_TEAM_SIZE_OVER_LIMIT : MatchTip.JOIN_MODE_NOT_OPEN);
            boolean sided=mode==MatchModes.PVP_TEAM||mode==MatchModes.SKILL_CLONE;
            if((sided||mode==MatchModes.PVE_TEAM)&&!playModes.isAllowedTeamSize(mode,config,sided?size/2:size))
                return MatchTips.joinRejected(MatchTip.JOIN_MODE_NOT_OPEN);
            if(request.getIsWuxingTower()&&mode!=MatchModes.PVE_SOLO){
                return MatchTips.joinRejected(MatchTip.JOIN_MODE_NOT_OPEN);
            }
            int vowMask=request.getTrialVowMask();
            if(vowMask!=0){
                boolean isSoloDirect=mode==MatchModes.PVE_SOLO||(mode==MatchModes.PVE_TEAM&&size==1);
                if(!com.game.match.ranked.RankedTables.isValidTrialVowMask(vowMask)
                        ||request.getIsWuxingTower()
                        ||!isSoloDirect
                        ||rankedTables==null
                        ||!rankedTables.supportsTrialVows(config)){
                    return MatchTips.joinRejected(MatchTip.JOIN_MODE_NOT_OPEN);
                }
            }
            if(!playModes.open(mode,config))return MatchTips.joinRejected(MatchTip.JOIN_MODE_NOT_OPEN);
            if(mode==MatchModes.PVP_TEAM&&rankedStore!=null&&rankedTables!=null){
                if(config!=rankedTables.rule().getBattleConfigId()){
                    return MatchTips.joinRejected(MatchTip.JOIN_MODE_NOT_OPEN);
                }
                var season=rankedStore.ensureActiveSeason();
                if(season.getState()!=RankedSeasonState.RANKED_SEASON_STATE_ACTIVE_VALUE
                        ||(season.getEndMs()>0L&&Long.compareUnsigned(store.now(),season.getEndMs())>=0)){
                    return rejected(com.game.table.MatchErrorTip.match_error.kMatchRankedSeasonSettling_VALUE);
                }
                if(request.getRankedRuleVersion()!=0&&request.getRankedRuleVersion()!=rankedTables.ruleVersion()){
                    return rejected(com.game.table.MatchErrorTip.match_error.kMatchRankedRuleVersionMismatch_VALUE);
                }
            }
            if(players.inBattle(session.getPlayerId(),deadline))return MatchTips.joinRejected(MatchTip.JOIN_IN_BATTLE);
            var location=players.location(session.getPlayerId(),deadline);
            if(location.location()==null||location.status()!=com.game.discovery.location.PlayerLocationDirectory.LocationStatus.ONLINE)
                return MatchTips.joinRejected(MatchTip.JOIN_NOT_IN_SCENE);
            if(mode!=MatchModes.PVP_TEAM&&rankedStore!=null&&rankedTables!=null&&(rankedTables.usesFreePreset(mode,config)
                    ||(rankedTables.allowsOptionalFreePreset(config)
                        &&(request.getCharacterPresetId()!=0||request.getPetPresetId()!=0)))){
                if(request.getRankedRuleVersion()!=0&&request.getRankedRuleVersion()!=rankedTables.ruleVersion()){
                    return rejected(com.game.table.MatchErrorTip.match_error.kMatchRankedRuleVersionMismatch_VALUE);
                }
                if(request.getCharacterPresetId()!=0||request.getPetPresetId()!=0){
                    var write=rankedStore.savePreset(session.getPlayerId(),request.getCharacterPresetId(),
                            request.getPetPresetId(),request.getRankedRuleVersion());
                    if(write.status()==com.game.match.ranked.RankedStore.WriteStatus.RULE_VERSION_MISMATCH){
                        return rejected(com.game.table.MatchErrorTip.match_error.kMatchRankedRuleVersionMismatch_VALUE);
                    }
                    if(write.status()==com.game.match.ranked.RankedStore.WriteStatus.PRESET_INVALID){
                        return rejected(com.game.table.MatchErrorTip.match_error.kMatchRankedPresetInvalid_VALUE);
                    }
                }
            }
            store.releaseFinished(store.ticket(session),deadline);
            // 评分读不到就不入队：拿缺省分顶替会把高分玩家放进低分池
            long playerRating=MatchModes.rated(mode)?ratings.loadAllCenti(mode,List.of(session.getPlayerId())).get(session.getPlayerId()):RatingReader.DEFAULT_CENTI;
            var prepared=store.prepareJoin(session,request,size,location.location().getZoneId(),playerRating,binding(session),deadline);
            return prepared.getResponsePayload().isEmpty()?resumeJoin(prepared,deadline):storedReply(prepared);
        } catch(Exception e) {
            int refusal=refusalTip(e);
            if(refusal!=0)return rejected(refusal);
            log.warn("[match] join refused or dependency failed player={}",Long.toUnsignedString(session.getPlayerId()),e);
            return MatchTips.joinRejected(MatchTip.BUSY);
        }
    }
    private static JoinQueueResponse storedReply(GlobalJoinIntentRow original) {
        try{return JoinQueueResponse.parseFrom(original.getResponsePayload());}
        catch(com.google.protobuf.InvalidProtocolBufferException bad){throw new IllegalStateException("persisted join reply is corrupt",bad);}
    }
    private JoinQueueResponse resumeJoin(GlobalJoinIntentRow original,Deadline deadline){
        try {
            var actor=SessionContext.newBuilder().setPlayerId(original.getPlayerId()).setAccount(original.getOwnerAccount()).setOwnerRevision(original.getOwnerRevision()).build();
            if(!original.getTicketRecord().isEmpty()){
                var row=GlobalTicketRow.parseFrom(original.getTicketRecord());return store.completeJoin(actor,original.getRequestId(),row.getRequestId().equals(original.getRequestId())?MatchTips.joinAccepted(row.getTicket()):MatchTips.joinAlreadyQueued(row.getTicket()),deadline);
            }
            var request=JoinQueueRequest.parseFrom(original.getRequestPayload());var pending=GlobalTicketRow.parseFrom(original.getAdmissionTicket());
            List<ObserverExitOriginal> exits=new ArrayList<>();for(var bytes:original.getObserverExitsList())exits.add(ObserverExitOriginal.parseFrom(bytes));exitSpectators(exits,deadline);
            if(deadline.expired())throw new Deadline.DependencyException("原Join退出观战预算到期");
            if(store.closeObsoleteJoin(original,deadline))return MatchTips.joinRejected(MatchTip.BUSY);
            var row=store.join(actor,original.getRequestId(),request.getNetworkPlanId(),original.getSessionBinding(),pending.getMode(),pending.getConfigId(),pending.getTeamSize(),pending.getZoneId(),pending.getRatingCenti(),deadline);
            var reply=store.completeJoin(actor,original.getRequestId(),row.getRequestId().equals(original.getRequestId())?MatchTips.joinAccepted(row.getTicket()):MatchTips.joinAlreadyQueued(row.getTicket()),deadline);
            if(row.getTeamSize()==1&&row.getState()==1&&!deadline.expired())tryImmediate(row);
            return reply;
        }catch(com.google.protobuf.InvalidProtocolBufferException bad){throw new IllegalStateException("原Join持久原件损坏",bad);}
    }
    private int vowMaskForSoloTicket(GlobalTicketRow ticket){
        if(ticket.getTeamSize()!=1)return 0;
        return store.joinRequestForTicket(ticket.getPlayerId(),ticket.getTicket())
                .map(JoinQueueRequest::getTrialVowMask).orElse(0);
    }
    private boolean isWuxingTowerForSoloTicket(GlobalTicketRow ticket){
        if(ticket.getTeamSize()!=1||ticket.getMode()!=MatchModes.PVE_SOLO)return false;
        return store.joinRequestForTicket(ticket.getPlayerId(),ticket.getTicket())
                .map(JoinQueueRequest::getIsWuxingTower).orElse(false);
    }
    /** 一人档入队之后当场成局，不耽误入队应答；没成的票留给撮合轮。 */
    private void tryImmediate(GlobalTicketRow ticket){
        try{workers.execute(()->{
            var outcome=PoolClaim.CONFLICT;
            try{
                var row=GlobalQueueUnits.solo(ticket);long stamp=store.now();var unit=candidate(row,mergedZones.get(),stamp);
                var groups=unit==null?List.<PoolGrouping.Group>of():PoolGrouping.form(List.of(unit),GlobalRegionPolicy.nodes(battleNodes()).keySet(),stamp,policy(ticket.getMode(),1,PoolGrouping.Passes.BOTH));
                outcome=groups.isEmpty()?PoolClaim.NO_NODE:slots.tryAcquire()?claim(List.of(row),groups.getFirst(),Deadline.after(ROUND_BUDGET_MS)):PoolClaim.NO_SLOT;
            }catch(RuntimeException unread){log.debug("[match] immediate claim left to the matching round",unread);}
            if(metrics!=null)metrics.immediateClaim(ticket.getMode(),outcome);
        });}catch(RejectedExecutionException closing){log.debug("[match] immediate claim skipped, the service is stopping");}
    }
    /** 单人票凑出来的局；一人档还带着他入队时选的誓约与五行塔标记。 */
    private GlobalFormationRow.Builder soloFormation(long battle,BattleNodeInfo node,GlobalTicketRow anchor){
        return formation(battle,node,anchor.getMode(),anchor.getConfigId()).setRequeueOnFailure(true)
                .setTrialVowMask(vowMaskForSoloTicket(anchor)).setIsWuxingTower(isWuxingTowerForSoloTicket(anchor));
    }
    public GetQueueStatusResponse status(SessionContext session,String request) {
        long player=session.getPlayerId();
        if(!request.isEmpty())GlobalMatchStore.validateRequestId(request);
        var row=store.ticket(session);
        if(store.releaseFinished(row,Deadline.after(2*GlobalMatchStore.FINISHED_TICKET_RELEASE_BUDGET_MS)))row=store.ticket(session);
        var response=GetQueueStatusResponse.newBuilder().setRequestCancelled(store.requestCancelled(session, request));
        if(row.getState()<0||row.getState()>3||row.getTicket().isEmpty())return response.setState(QueueState.QUEUE_STATE_NOT_QUEUED).build();
        int queuedSec=(int)Math.min(Integer.MAX_VALUE,Math.max(0,store.now()-row.getEnqueuedMs())/1000);
        response.setState(row.getState()<=1?QueueState.QUEUE_STATE_QUEUED:row.getState()==2?QueueState.QUEUE_STATE_MATCHED:QueueState.QUEUE_STATE_READY)
                .setQueueTicket(row.getTicket()).setBattleId(row.getFormationId()).setSelectedRegion(row.getSelectedRegion())
                .setQueuedSeconds(queuedSec).setRetryAfterMs(1000);
        if(row.getMode()==MatchModes.PVP_TEAM||row.getMode()==MatchModes.SKILL_CLONE){
            int perSide=row.getTeamSize()/2;
            response.setTeamSize(perSide>0?perSide:1)
                    .setWaitPromptSeconds(rankedTables!=null?rankedTables.rule().getWaitPromptSeconds():120);
            if(row.getMode()==MatchModes.PVP_TEAM){
                response.setCurrentRatingSpread(rankedTables!=null?rankedTables.spreadPoints(queuedSec):(int)(com.game.match.matcher.Tolerance.rankedHardCapCenti(queuedSec)/100L));
                if(rankedStore!=null){
                    try{response.setSeasonId(rankedStore.ensureActiveSeason().getSeasonId());}catch(java.sql.SQLException ignored){}
                }
            }
        }
        return response.build();
    }
    public boolean releaseIfEnded(GlobalTicketRow ticket) {
        if(ticket.getState()!=3)return false;
        var f=store.formation(ticket.getFormationId());if(f==null)return false;
        if(f.getMembersList().stream().noneMatch(m->m.getPlayerId()==ticket.getPlayerId()&&m.getTicket().equals(ticket.getTicket())))return false;
        if(store.terminal(f.getBattleId())!=null) {
            try {
                // releaseReady在同P锁内核此人的永久Inbox APPLIED，不能因房间消失释放全员。
                store.releaseReady(ticket.getPlayerId(),ticket.getTicket(),f.getBattleId());return true;
            } catch(RuntimeException pending) { return false; }
        }
        try {var state=query(f,CALL_TIMEOUT_MS).getState();
            if(state==BattleCreationState.BATTLE_CREATION_ABSENT) {
                // 单次ABSENT不能排除在途Create；先给同原operation落取消墓碑，再只认ABORTED正证明。
                seal(f,CALL_TIMEOUT_MS);
                state=query(f,CALL_TIMEOUT_MS).getState();
            }
            if(state==BattleCreationState.BATTLE_CREATION_ABORTED) {
            for(var member:f.getMembersList())store.releaseReady(member.getPlayerId(),member.getTicket(),f.getBattleId());return true;
        }}catch(Exception e){log.debug("全球已建房票据仍待权威查询");}return false;
    }
    public synchronized MatcherRound round() {
        var result=new MatcherRound[]{MatcherRound.ERROR};
        Runnable step=()->result[0]=roundBody();
        var live=this.liveness;
        if(live!=null)live.runGuarded(step);
        else try{step.run();}catch(Throwable e){log.error("[match] matching round failed",e);}
        return result[0];
    }
    /** 一轮的总预算，以及其中读候选最多用多少：读把预算用光的话，已经切好的组一个都提交不了。 */
    private static final long ROUND_BUDGET_MS=3_000,READ_BUDGET_MS=2_000;
    /** 一轮里同时提交几局，给入队请求留出数据库连接。 */
    private static final int PARALLEL_CLAIMS=8;
    /** 一段一轮最多终止几个过期的单位。 */
    private static final int EXPIRED_PER_PAGE=64;
    /** 一段里选出来、等着提交的一局。 */
    private record Picked(PoolSegmentPlanner.Segment segment,List<GlobalQueueUnitRow> units,PoolGrouping.Group group,long waitedMs) { }
    private MatcherRound roundBody() {
        try {
            if(metrics!=null){
                var census=fuse.census(stableNodes());
                metrics.battleNodes(census.accepting(),census.notAccepting());metrics.battleNodesFused(census.cooldown(),census.gone());
            }
            for(var f:store.pending(shardFilter("match_formation","battle_id")))launch(f);
            sweepReady();
            return matchPools();
        }catch(Exception e){log.error("[match] matching round failed",e);return MatcherRound.ERROR;}
    }
    /** 按段读候选、成批挑组、并发提交，规则同 Go {@code logic/global_pool_matcher.go}。 */
    private MatcherRound matchPools() {
        if(!ids.leaseValid())return MatcherRound.PAUSED_NO_LEASE;
        long started=System.nanoTime();var round=Deadline.after(ROUND_BUDGET_MS);var reading=Deadline.after(READ_BUDGET_MS);
        var open=playModes.pools();
        // 机房按登记的枚举，不看此刻能不能选：各副本看到同一份名单，段的归属才一致
        var segments=new ArrayList<>(PoolSegmentPlanner.segments(open,stableNodes().stream().map(BattleNodeInfo::getPhysicalRegion).toList(),config::subPools));
        segments.removeIf(segment->!owns(segment));
        Map<List<Integer>,Integer> depth=new HashMap<>();for(var pool:open)depth.put(List.of(pool.mode(),pool.configId()),0);
        try {
            if(metrics!=null)for(var role:PoolSegmentPlanner.Role.values())metrics.poolSegmentsOwned(role.label(),segments.stream().filter(segment->segment.role()==role).count());
            var occupied=store.occupiedPools(reading).orElse(null);
            if(occupied!=null){
                segments.removeIf(segment->!occupied.contains(segment.pool()));
                // 入口已关、人还排着的队列：不再成局，只终止过期的票
                occupied.stream().filter(pool->!open.contains(pool)).map(pool->new PoolSegmentPlanner.Segment(pool,PoolSegmentPlanner.Role.POOL,0,1,0))
                        .filter(this::owns).forEach(segments::add);
            }
            cursors.keySet().retainAll(segments.stream().map(PoolSegmentPlanner.Segment::key).collect(Collectors.toSet()));
            if(segments.isEmpty())return MatcherRound.OK;
            long stamp=store.now();var zones=mergedZones.get();var regions=GlobalRegionPolicy.nodes(battleNodes()).keySet();
            Set<Long> taken=new HashSet<>();List<Picked> picked=new ArrayList<>();
            rotation.each(segments,reading::expired,segment->{
                try{picked.addAll(formSegment(segment,open.contains(segment.pool())?regions:Set.of(),zones,taken,depth,stamp,reading));}
                catch(RuntimeException unread){log.warn("[match] segment {} not matched this round",segment.key(),unread);}
            });
            claimAll(picked,round);
            return MatcherRound.OK;
        }finally {
            if(metrics!=null){depth.forEach((queue,units)->metrics.queueDepth(queue.get(0),queue.get(1),units));metrics.poolRound(Duration.ofNanos(System.nanoTime()-started));}
        }
    }
    private boolean owns(PoolSegmentPlanner.Segment segment) {
        var membership=workShard;return membership==null||membership.owns(segment.key());
    }
    /** 读一段的一页，终止过期的，切出能成的组；同一轮里前面的段已经选走的人不再参加。 */
    private List<Picked> formSegment(PoolSegmentPlanner.Segment segment,Set<Integer> regions,MergedZoneResolver zones,Set<Long> taken,
            Map<List<Integer>,Integer> depth,long stamp,Deadline reading) {
        var window=segment.window(stamp,config.subPoolMergeSeconds()*1000L,config.waitSeconds()*1000L);if(window==null)return List.of();
        var pool=segment.pool();var page=store.slice(segment,window,cursors.get(segment.key()),config.poolPageSize(),reading);
        expire(pool.mode(),page.stream().filter(row->row.getExpiresMs()<=stamp).limit(EXPIRED_PER_PAGE).toList(),reading);
        List<GlobalQueueUnitRow> rows=new ArrayList<>();List<PoolGrouping.Unit> units=new ArrayList<>();
        for(var row:page){
            if(row.getExpiresMs()<=stamp||row.getNotBeforeMs()>stamp||row.getOriginalTicketsList().stream().anyMatch(ticket->taken.contains(ticket.getPlayerId())))continue;
            var unit=candidate(row,zones,stamp);if(unit!=null){rows.add(row);units.add(unit);}
        }
        // 跨机房段读的是机房段里等得久的那些人，不重复计
        if(segment.role()!=PoolSegmentPlanner.Role.CROSS)depth.computeIfPresent(List.of(pool.mode(),pool.configId()),(queue,seen)->seen+units.size());
        List<Picked> picked=new ArrayList<>();
        for(var group:PoolGrouping.form(units,regions,stamp,policy(pool.mode(),pool.players(),segment.passes()))){
            var members=group.units().stream().map(rows::get).toList();
            var tickets=members.stream().flatMap(unit->unit.getOriginalTicketsList().stream()).toList();
            tickets.forEach(ticket->taken.add(ticket.getPlayerId()));
            picked.add(new Picked(segment,members,group,stamp-tickets.stream().mapToLong(GlobalTicketRow::getEnqueuedMs).min().orElse(stamp)));
        }
        // 整页一局都凑不出来就翻页，免得一页卡住的人挡住后面能成局的
        if(picked.isEmpty()&&page.size()==config.poolPageSize())cursors.put(segment.key(),page.getLast());else cursors.remove(segment.key());
        return picked;
    }
    /** 测速没有续上的不再等；终止不了只是留到下一轮。 */
    private void expire(int mode,List<GlobalQueueUnitRow> rows,Deadline budget) {
        if(rows.isEmpty())return;
        try{
            int expired=GlobalQueueUnits.used(mode)?store.closeDeadUnits(rows.stream().map(GlobalQueueUnitRow::getUnitId).toList(),budget)
                    :store.expireTickets(rows.stream().map(row->row.getOriginalTickets(0)).toList(),budget);
            if(metrics!=null)metrics.poolExpired(mode,expired);
        }catch(RuntimeException unread){log.warn("[match] expired units of mode {} not closed this round",mode,unread);}
    }
    /** 一个单位的撮合输入：机房取全员都在硬延迟之内的，首选机房取全员一致的；测速读不懂的单位不参加。 */
    private PoolGrouping.Unit candidate(GlobalQueueUnitRow row,MergedZoneResolver zones,long stamp) {
        List<MatchScope.Member> members=new ArrayList<>();Map<Integer,Integer> rtt=null;int preferred=0;
        try{
            for(var ticket:row.getOriginalTicketsList()){
                var profile=GlobalProbeProfile.parseFrom(ticket.getProfile());
                var own=GlobalRegionPolicy.latencies(profile,stamp,config.hardLatencyMs());int first=GlobalRegionPolicy.preferred(profile,stamp);
                if(rtt==null){rtt=new HashMap<>(own);preferred=first;}
                else{
                    rtt.keySet().retainAll(own.keySet());rtt.replaceAll((region,worst)->Math.max(worst,own.get(region)));
                    if(first!=preferred)preferred=0;
                }
                members.add(new MatchScope.Member(scope.node(zones.resolveFinalZone(ticket.getZoneId())),ticket.getEnqueuedMs()));
            }
        }catch(com.google.protobuf.InvalidProtocolBufferException bad){log.error("[match] queue unit {} carries an unreadable probe profile",row.getUnitId(),bad);return null;}
        return rtt==null?null:new PoolGrouping.Unit(GlobalQueueUnits.party(row),members,preferred,rtt);
    }
    private PoolGrouping.Policy policy(int mode,int players,PoolGrouping.Passes passes) {
        return new PoolGrouping.Policy(players,scope,config.waitSeconds()*1000L,GlobalRegionPolicy.rated(mode,props.rating()),
                com.game.common.team.TeamPolicyContract.isSidedMode(mode),waited->GlobalRegionPolicy.ratingTolerance(mode,waited,props.rating()),passes);
    }
    /** 全部提交都返回之后本轮才结束，下一轮读到的已是提交后的票。 */
    private void claimAll(List<Picked> picked,Deadline round) {
        if(picked.isEmpty())return;
        var waiting=new ConcurrentLinkedQueue<>(picked);
        Callable<Void> lane=()->{
            for(Picked next;!round.expired()&&(next=waiting.poll())!=null;)claimed(next,slots.tryAcquire()?claim(next.units(),next.group(),round):PoolClaim.NO_SLOT);
            return null;
        };
        try{workers.invokeAll(Collections.nCopies(Math.min(PARALLEL_CLAIMS,picked.size()),lane));}
        catch(InterruptedException stopping){Thread.currentThread().interrupt();}
    }
    private void claimed(Picked picked,PoolClaim outcome) {
        if(metrics==null)return;
        int mode=picked.segment().pool().mode();
        metrics.poolClaim(mode,picked.group().level().label(),picked.group().cross(),picked.segment().role().label(),outcome);
        if(outcome==PoolClaim.COMMITTED)metrics.matchWait(mode,picked.waitedMs()/1000);
    }
    /** 提交一局。备战名额由调用方占好：提交成功交给推进线程，其余出口在这里还。 */
    private PoolClaim claim(List<GlobalQueueUnitRow> units,PoolGrouping.Group group,Deadline budget) {
        var first=units.getFirst();GlobalFormationRow committed=null;
        try{
            for(var unit:units)if(!present(unit,budget))return PoolClaim.PARTY_GONE;
            var tickets=units.stream().flatMap(unit->unit.getOriginalTicketsList().stream()).toList();
            var node=pick(group.region(),GlobalRegionPolicy.track(tickets));if(node==null)return PoolClaim.NO_NODE;
            var battle=ids.nextBattleId();if(battle.isEmpty())return PoolClaim.ID_ERROR;
            var formation=tickets.size()==1?soloFormation(battle.getAsLong(),node,tickets.getFirst())
                    :formation(battle.getAsLong(),node,first.getMode(),first.getConfigId()).setRequeueOnFailure(true);
            committed=store.claim(tickets,formation.addAllMembers(GlobalQueueUnits.members(units,group.sides())).build(),false);
            return PoolClaim.COMMITTED;
        }catch(RuntimeException|com.google.protobuf.InvalidProtocolBufferException race){
            log.debug("[match] group claim lost a race, re-read next round",race);
            if(GlobalQueueUnits.used(first.getMode()))try{store.closeDeadUnits(units.stream().map(GlobalQueueUnitRow::getUnitId).toList(),budget);}
            catch(RuntimeException unread){log.debug("[match] units of the lost claim not checked",unread);}
            return PoolClaim.CONFLICT;
        }finally{if(committed==null)slots.release();else launchReserved(committed);}
    }
    /** 机房里挑一台战斗节点；都往目录里最闲的那台放的话，下一次心跳之前会全压到它身上。 */
    private BattleNodeInfo pick(int region,ReleaseTrack track) {
        return GlobalRegionPolicy.pick(fuse.selectable(directory.list(0)),region,track,node->Integer.toUnsignedLong(node.getRoomCount())+preparing.getOrDefault(node.getInstanceId(),0),ThreadLocalRandom.current());
    }
    /** 单位里的人此刻都在线。有人离线就让整个单位退出排队并记下是谁；断线重连中或读不到只跳过这一轮。散票不查，离线的在备战时点名。 */
    private boolean present(GlobalQueueUnitRow unit,Deadline budget){
        if(unit.getOriginalTickets(0).getQueueUnitId().isEmpty())return true;
        for(var member:unit.getOriginalTicketsList()){
            if(budget.expired())return false;
            var status=players.location(member.getPlayerId(),budget).status();
            if(status==com.game.discovery.location.PlayerLocationDirectory.LocationStatus.LOGGED_OUT||status==com.game.discovery.location.PlayerLocationDirectory.LocationStatus.MISSING){
                store.cancelUnit(null,unit.getUnitId(),com.game.common.player.TeamQueueAuthority.END_MEMBER_OFFLINE,member.getPlayerId());return false;
            }
            if(status==com.game.discovery.location.PlayerLocationDirectory.LocationStatus.RECONNECT_LEASE)return false;
        }
        return true;
    }
    private void sweepReady() {
        var filter=shardFilter("match_ready_ticket","player_id");
        if(filter.isNone())return;
        var rows=store.readyCandidates(readyMs,readyPlayer,filter);
        if(rows.isEmpty()){readyMs=0;readyPlayer=0;return;}
        int submitted=0;
        for(var ticket:rows) {
            if(submitted>=2||slots.availablePermits()<=4)return;
            readyMs=ticket.getEnqueuedMs();readyPlayer=ticket.getPlayerId();
            if(!running.add(ticket.getFormationId()))continue;
            if(!slots.tryAcquire()){running.remove(ticket.getFormationId());return;}
            submitted++;
            try{workers.execute(()->{try{releaseIfEnded(ticket);}finally{running.remove(ticket.getFormationId());slots.release();}});}
            catch(RejectedExecutionException closing){running.remove(ticket.getFormationId());slots.release();}
        }
    }
    private GlobalFormationRow.Builder formation(long battle,BattleNodeInfo n,int mode,int configId) {
        return GlobalFormationRow.newBuilder().setBattleId(battle).setOperationId(UUID.randomUUID().toString()).setRegion(n.getPhysicalRegion())
                .setCanary(ReleaseTrack.parseDiscoveryTag(n.getReleaseTrack()).filter(ReleaseTrack::isCanary).isPresent())
                .setNodeId(n.getNodeId()).setInstanceId(n.getInstanceId()).setHost(n.getRpcHost()).setPort(n.getRpcPort()).setMode(mode).setConfigId(configId);
    }
    /**
     * 整队开战：推进这支队已经预留好的那一局，有了结论才答复。后台恢复可能抢先领走了同一局，这时回失败也不要紧：
     * game-team 只以落库的终局为准，答复只让它早点收尾。future 永不异常完成。
     */
    public CompletableFuture<GatherResult> runTeam(int configId,List<Long> roster,Map<Long,String> tickets) {
        var reply=new CompletableFuture<GatherResult>();
        try{workers.execute(()->{
            var result=GatherResult.failed(GatherOutcome.INTERNAL,0);
            try{result=driveTeam(configId,roster,tickets);}
            catch(Throwable e){
                if(GlobalMatchStore.WorkUnavailableException.in(e))log.info("[match] team battle is being driven elsewhere roster={}",roster.stream().map(Long::toUnsignedString).toList());
                else log.warn("[match] team battle not finished here, left to recovery roster={}",roster.stream().map(Long::toUnsignedString).toList(),e);
            }
            finally{reply.complete(result);}
        });}
        catch(RejectedExecutionException closing){reply.complete(GatherResult.failed(GatherOutcome.INTERNAL,0));}
        return reply;
    }
    private GatherResult driveTeam(int configId,List<Long> roster,Map<Long,String> tickets)throws Exception {
        var f=roster.isEmpty()?null:store.formation(store.ticket(roster.getFirst()).getFormationId());
        if(f==null||f.getMode()!=MatchModes.PVE_TEAM||f.getConfigId()!=configId||tickets.size()!=roster.size()
                ||!f.getMembersList().stream().map(GlobalMember::getPlayerId).toList().equals(roster)
                ||!f.getMembersList().stream().allMatch(member->member.getTicket().equals(tickets.get(member.getPlayerId()))))
            throw new IllegalArgumentException("no reserved formation matches this roster and its tickets");
        long battle=f.getBattleId();
        if(f.getState()<4){
            slots.acquire();
            try{
                var work=store.acquireWork(battle);
                if(work.getState()==1)return execute(work);
                if(work.getCreateRequest().isEmpty())abort(work,0);else recover(work);
            }finally{slots.release();}
            f=store.formation(battle);
        }
        return switch(f.getState()){
            case 4->GatherResult.success(battle);
            case 5->GatherResult.failed(GatherOutcome.CREATE_REJECTED,battle);
            default->GatherResult.failed(GatherOutcome.CREATE_FAILED_ROOM_ALIVE,battle);
        };
    }
    /** 调用者成功回包前提交；稳定业务键、全员占用、固定地域成局一次 SQL 提交。 */
    public GlobalFormationRow reserveDirect(GlobalDirectIntentRow key,ByteString payload,int mode,int configId,List<Long> roster,
            Map<Long,String> tickets,long teamId,BattleActivityContext activity) {
        return reserveDirect(key, payload, mode, configId, roster, tickets, teamId, activity, null);
    }

    public GlobalFormationRow reserveDirect(GlobalDirectIntentRow key,ByteString payload,int mode,int configId,List<Long> roster,
            Map<Long,String> tickets,long teamId,BattleActivityContext activity,com.game.proto.TournamentBattleContext tournamentContext) {
        return reserve(key,payload,mode,configId,roster,tickets,teamId,(f,members)->{
            if(activity!=null)f.setActivityContext(activity.toByteString());
            if(tournamentContext!=null)f.setTournamentContext(tournamentContext.toByteString());
        });
    }

    /** 帮战直打（PVP/守旗阵踢馆）专用全球成局入口：持久化显式阵营号与守旗阵 AI 守卫快照。 */
    public GlobalFormationRow reserveDirectGuildWar(GlobalDirectIntentRow key,ByteString payload,int mode,int configId,List<Long> roster,
            Map<Long,Integer> memberTeams,BattleActivityContext activity,List<BattlePlayerSnapshot> aiDefenders) {
        return reserve(key,payload,mode,configId,roster,Map.of(),0L,(f,members)->{
            sides(f,roster,memberTeams==null?Map.of():memberTeams);
            for(var defender:aiDefenders)f.addAiDefenderSnapshots(defender.toByteString());
            if(activity!=null)f.setActivityContext(activity.toByteString());
        });
    }

    /** 残局试炼：同一请求号只开一局；题面与官方预设随成局行冻结。{@code request} 是客户端请求号，不合法时由调用方换成随机号。 */
    public GlobalFormationRow reserveDirectTacticalPuzzle(SessionContext actor,UUID request,int configId,
            TacticalPuzzleBattleContext puzzle,RankedMatchContext presets) {
        var key=GlobalDirectIntentRow.newBuilder().setKind(DirectIntentKinds.TACTICAL_PUZZLE).setOwnerId(actor.getPlayerId())
                .setRequestHigh(request.getMostSignificantBits()).setRequestLow(request.getLeastSignificantBits())
                .setOwnerAccount(actor.getAccount()).setOwnerRevision(actor.getOwnerRevision()).build();
        var payload=ByteString.copyFrom(NetworkProbes.bytes(puzzle));
        return reserve(key,payload,MatchModes.PVE_SOLO,configId,List.of(actor.getPlayerId()),Map.of(),0L,
                (f,members)->f.setTacticalPuzzleContext(payload).setRankedContext(ByteString.copyFrom(NetworkProbes.bytes(presets))));
    }

    /** 生死状：同一张战书只开一局；双方队长的归属修订随上下文冻结，结算据此认人。甲方 = 下战书的一方。 */
    public GlobalFormationRow reserveDirectJianghuDuel(JianghuDuelBattleContext duel,List<Long> sideA,List<Long> sideB) {
        Map<Long,Integer> teams=new HashMap<>();sideA.forEach(player->teams.put(player,0));sideB.forEach(player->teams.put(player,1));
        List<Long> roster=new ArrayList<>(sideA);roster.addAll(sideB);
        if(teams.size()!=roster.size()||teams.getOrDefault(duel.getChallengerCaptainId(),1)!=0||teams.getOrDefault(duel.getTargetCaptainId(),0)!=1)
            throw new IllegalArgumentException("duel sides overlap or miss a captain");
        var key=GlobalDirectIntentRow.newBuilder().setKind(DirectIntentKinds.JIANGHU_DUEL).setOwnerId(duel.getChallengerCaptainId())
                .setRequestHigh(duel.getDuelInviteId()).setRequestLow(1).build();
        return reserve(key,ByteString.copyFrom(NetworkProbes.bytes(duel)),MatchMode.MATCH_MODE_JIANGHU_DUEL_VALUE,0,roster,Map.of(),0L,(f,members)->{
            sides(f,roster,teams);
            var frozen=duel.toBuilder().setChallengerCaptainOwnerRevision(revision(members,duel.getChallengerCaptainId()))
                    .setTargetCaptainOwnerRevision(revision(members,duel.getTargetCaptainId())).build();
            f.setJianghuDuelContext(ByteString.copyFrom(NetworkProbes.bytes(frozen)));
        });
    }
    private static long revision(List<GlobalTicketRow> members,long player) {
        long revision=members.stream().filter(member->member.getPlayerId()==player).mapToLong(GlobalTicketRow::getOwnerRevision).findFirst().orElse(0);
        if(revision==0)throw new IllegalStateException("duel captain has no owner revision");
        return revision;
    }
    private static void sides(GlobalFormationRow.Builder f,List<Long> roster,Map<Long,Integer> teams) {
        for(long player:roster)f.addMembers(GlobalMember.newBuilder().setPlayerId(player).setTeamIndex(teams.getOrDefault(player,0)));
    }
    /** 把这种开局要冻结的上下文写进还没提交的成局行。 */
    @FunctionalInterface private interface FormationContext {void freeze(GlobalFormationRow.Builder formation,List<GlobalTicketRow> members)throws Exception;}
    private GlobalFormationRow reserve(GlobalDirectIntentRow key,ByteString payload,int mode,int configId,List<Long> roster,
            Map<Long,String> tickets,long teamId,FormationContext context) {
        try {
            var prior=store.direct(key);
            if(prior!=null){if(prior.getCancelled()||!prior.getPayload().equals(payload))throw new IllegalArgumentException("业务意图已经决定或参数不同");
                if(prior.getBattleId()!=0)return store.formation(prior.getBattleId());return resumeDirect(prior,Deadline.after(4000));}
            long stamp=store.now();
            var members=directMembers(mode,configId,roster,tickets,teamId,stamp);
            var f=directFormation(members,mode,configId,stamp);
            context.freeze(f,members);
            return resumeDirect(store.prepareDirect(key,payload,members,f.build()),Deadline.after(4000));
        }catch(Exception e){
            var outside=GlobalMatchStore.OutsideActivityWindowException.in(e);if(outside!=null)throw outside;
            throw new Deadline.DependencyException("全球原业务成局尚未确认",e);
        }
    }
    private GlobalFormationRow resumeDirect(GlobalDirectIntentRow original,Deadline deadline)throws Exception {
        List<ObserverExitOriginal> exits=new ArrayList<>();for(var bytes:original.getObserverExitsList())exits.add(ObserverExitOriginal.parseFrom(bytes));exitSpectators(exits,deadline);
        if(deadline.expired())throw new Deadline.DependencyException("原direct退出观战仍待恢复");
        var result=store.completeDirect(original);
        if(original.getKind()==DirectIntentKinds.CHALLENGE){var actor=SessionContext.newBuilder().setPlayerId(original.getOwnerId()).setAccount(original.getOwnerAccount()).setOwnerRevision(original.getOwnerRevision()).build();
            try{challengeNotifications.accept(store.invitation(actor,original.getRequestLow()));}catch(RuntimeException advisory){log.warn("原挑战结果推送留待客户端同请求查询");}}
        return result;
    }
    private List<GlobalTicketRow> directMembers(int mode,int configId,List<Long> roster,Map<Long,String> tickets,long teamId,long stamp)throws Exception {
        List<GlobalTicketRow> members=new ArrayList<>();
        for(long player:roster) {
            var p=store.profile(player);var original=GlobalProbeProfile.parseFrom(p.getPayload());
            members.add(GlobalTicketRow.newBuilder().setPlayerId(player).setMode(mode).setConfigId(configId).setTeamId(teamId)
                    .setTicket(tickets.getOrDefault(player,"")).setTeamSize(roster.size()).setState(1).setEnqueuedMs(stamp).setExpiresMs(p.getExpiresMs()).setProfile(p.getPayload())
                    .setOwnerAccount(original.getOwnerAccount()).setOwnerRevision(original.getOwnerRevision()).setPreferredRegion(GlobalRegionPolicy.preferred(original,stamp)).build());
        }
        return members;
    }
    /**
     * 整队开战的 match 一侧（team 的 createTeamTickets 一跳）。每个事务都受 {@code deadline} 约束（过了就不开、不提交）：team 在这一跳上
     * 只等「每跳超时」，过了就回客户端、gate 随即放行同一会话的下一条；之后再提交的准入 / 建票会与下一条交错（mmorpg client-request-ordering.md §6.1）。
     * 中途到期时已提交的前几步（首次准入的 prepared 意图）不回滚：它们按 request_id 幂等，同一 request_id 的重试（team 的
     * {@code resumeLaunch} → 再调 createTeamTickets）从 {@code teamReplay} / {@code prepareTeam} 续上。
     *
     * @param deadline 调用方带来的截止（{@code MatchRpcAttachments.deadlineFromCall}）
     */
    public GlobalFormationRow reserveTeam(TeamTicketsRequest request, Deadline deadline) {
        try {
            var original=GlobalTeamLaunchAuthority.original(request.getLaunchOriginal());
            var ordered=original.getMembersList().stream().sorted(Comparator.comparingInt(com.game.proto.team.TeamLaunchMember::getRosterOrder)).toList();
            var roster=ordered.stream().map(member->member.getOriginal().getPlayerId()).toList();Map<Long,String> tickets=new LinkedHashMap<>();
            ordered.forEach(member->tickets.put(member.getOriginal().getPlayerId(),member.getTicket()));
            if(request.getTeamId()!=original.getTeamId()||request.getInitiatorPlayerId()!=original.getActor().getPlayerId()
                    ||!request.getOwnerAccount().equals(original.getActor().getOwnerAccount())||request.getOwnerRevision()!=original.getActor().getOwnerRevision()
                    ||request.getBattleConfigId()!=original.getRequest().getBattleConfigId()||!request.getRequestId().equals(original.getRequest().getRequestId())
                    ||!request.getClientRequest().equals(original.getRequest().toByteString())||!request.getRosterList().equals(roster)
                    ||!request.getTicketIdsMap().equals(tickets)||!request.getZonesMap().equals(original.getZonesMap()))throw new SecurityException("整队RPC与完整持久launch原件不同");
            var key=GlobalMatchStore.directUuidKey(DirectIntentKinds.PLAYER_LAUNCH,request.getInitiatorPlayerId(),request.getRequestId()).toBuilder().setOwnerAccount(request.getOwnerAccount()).setOwnerRevision(request.getOwnerRevision()).build();
            var replay=store.teamReplay(key,request.getClientRequest(),request.getLaunchOriginal(),deadline);if(replay!=null)return replay;
            long stamp=store.now();
            int requestedMode=original.getRequest().getMatchModeValue();
            int mode=requestedMode==MatchModes.PVP_TEAM?MatchModes.PVP_TEAM
                    :(requestedMode==MatchModes.SKILL_CLONE?MatchModes.SKILL_CLONE:MatchMode.MATCH_MODE_PVE_TEAM_VALUE);
            int target=original.getRequest().getTargetTeamSize();
            if(com.game.common.team.TeamPolicyContract.isDisallowedPvpPartySize(requestedMode,roster.size(),target))
                throw new IllegalArgumentException("5v5 PVP 池不收 4 人队");
            if(mode==MatchModes.PVP_TEAM&&rankedTables!=null&&original.getRequest().getRankedRuleVersion()!=0
                    &&original.getRequest().getRankedRuleVersion()!=rankedTables.ruleVersion())
                throw new IllegalStateException("ranked rule version mismatch");
            // 组队副本按总人数、对战按每侧人数；不填目标就是队伍现有的人数
            int size=target==0?roster.size():target;
            if(size<roster.size()||!playModes.isAllowedTeamSize(mode,request.getBattleConfigId(),size))
                throw new IllegalArgumentException("team size is not open for this play mode");
            int vowMask=original.getRequest().getTrialVowMask();
            if(vowMask!=0){
                boolean fullPartyDirect=target==0||target==roster.size();
                if(mode!=MatchModes.PVE_TEAM||!com.game.match.ranked.RankedTables.isValidTrialVowMask(vowMask)||!fullPartyDirect
                        ||rankedTables==null||!rankedTables.supportsTrialVows(request.getBattleConfigId())){
                    throw new IllegalArgumentException("整队试炼誓约参数或副本不支持");
                }
            }
            // 对战整队一律进撮合池（哪怕一侧已满）；组队副本缺人才进
            boolean queued=com.game.common.player.TeamQueueAuthority.queues(original);
            var prior=store.direct(key);GlobalDirectIntentRow prepared;
            if(prior!=null&&prior.getAdmissionPrepared()&&prior.hasStartOriginal())prepared=store.prepareTeam(key,request.getLaunchOriginal(),prior.getStartOriginal().getTicketsList(),prior.getStartOriginal().getFormation(),deadline);
            else {
                // 评分读不到就不排：拿缺省分顶替会把高分队放进低分池
                Map<Long,Long> scores=MatchModes.rated(mode)?ratings.loadAllCenti(mode,roster):Map.of();
                var initial=directMembers(mode,request.getBattleConfigId(),roster,tickets,request.getTeamId(),stamp).stream().map(member->member.toBuilder().setZoneId(original.getZonesOrThrow(member.getPlayerId()))
                        .setRatingCenti(scores.getOrDefault(member.getPlayerId(),RatingReader.DEFAULT_CENTI)).build()).toList();
                prepared=store.prepareTeam(key,request.getLaunchOriginal(),initial,queued?GlobalFormationRow.getDefaultInstance():directFormation(initial,mode,request.getBattleConfigId(),stamp).setTrialVowMask(vowMask).build(),deadline);}
            var members=prepared.getStartOriginal().getTicketsList();exitSpectators(original.getObserverExitsList(),deadline);
            if(store.closeObsoleteTeam(prepared,deadline)){var closed=store.teamReplay(key,request.getClientRequest(),request.getLaunchOriginal(),deadline);if(closed==null)throw new IllegalStateException("Team终局证明尚未确认");return closed;}
            if(queued)return store.enqueueTeam(key,request.getLaunchOriginal(),members,deadline);
            return store.reserveTeam(key,request.getClientRequest(),request.getLaunchOriginal(),members,prepared.getStartOriginal().getFormation(),deadline);
        }catch(Exception e){throw new Deadline.DependencyException("整队SQL原launch仍待确认",e);}
    }
    /** 点名名单不等陌生人：全员硬延迟都合格的机房里挑最合适的一个。 */
    private GlobalFormationRow.Builder directFormation(List<GlobalTicketRow> members,int mode,int configId,long stamp)throws Exception {
        var placed=GlobalRegionPolicy.place(members,GlobalRegionPolicy.nodes(battleNodes()),stamp,config.hardLatencyMs());
        if(placed==null)throw new IllegalStateException("no region is within the hard latency limit for everyone");
        var node=pick(placed.getPhysicalRegion(),GlobalRegionPolicy.track(members));
        return formation(ids.nextBattleId().orElseThrow(),node==null?placed:node,mode,configId);
    }
    public GlobalChallengeRow decideChallenge(SessionContext session,RespondChallengeRequest request) {return decideChallenge(session,request,Deadline.after(4000));}
    public GlobalChallengeRow decideChallenge(SessionContext session,RespondChallengeRequest request,Deadline deadline) {
        try {
            var original=store.invitation(session,request.getChallengeId());
            var payload=request.toBuilder().setPlayerId(session.getPlayerId()).build().toByteString();
            GlobalChallengeRow result;
            if(original.getState()!=1||!request.getAccept())result=store.decideChallenge(session,request.getChallengeId(),payload,request.getAccept(),List.of(),null,deadline);
            else {long stamp=store.now();int mode=MatchMode.MATCH_MODE_PVP_CHALLENGE_VALUE;
                var members=directMembers(mode,original.getConfigId(),List.of(original.getChallengerId(),original.getTargetId()),Map.of(),0,stamp);
                var formBuilder=directFormation(members,mode,original.getConfigId(),stamp);
                if(!original.getCustomRulesPayload().isEmpty()){
                    var rules=com.game.proto.CustomDuelRules.parseFrom(original.getCustomRulesPayload());
                    formBuilder.setCustomDuelRules(original.getCustomRulesPayload());
                    if(rules.getUseFreePreset()){
                        var freeCtx=com.game.match.challenge.ChallengeService.buildCustomDuelFreePresetContext(
                                rankedTables,original.getChallengerId(),original.getTargetId(),rules,
                                request.getResponderCharacterPresetId(),request.getResponderPetPresetId());
                        if(freeCtx==null)throw new IllegalArgumentException("公平切磋 3x3 模板搭配无效");
                        formBuilder.setRankedContext(ByteString.copyFrom(NetworkProbes.bytes(freeCtx)));
                    }
                }
                result=store.decideChallenge(session,request.getChallengeId(),payload,true,members,formBuilder.build(),deadline);}
            if(result.getState()==4){var key=GlobalDirectIntentRow.newBuilder().setKind(DirectIntentKinds.CHALLENGE).setOwnerId(result.getTargetId()).setRequestLow(result.getChallengeId()).setOwnerAccount(result.getTargetAccount()).setOwnerRevision(result.getTargetRevision()).build();
                resumeDirect(store.direct(key),deadline);return store.invitation(session,result.getChallengeId());}
            return result;
        }catch(Exception e){throw new Deadline.DependencyException("切磋SQL原决定尚未确认",e);}
    }
    public void launchCommitted(GlobalFormationRow f){if(f.getState()<4)launch(f);}
    /** 名额满了就不推，留给撮合轮的恢复扫描。 */
    private void launch(GlobalFormationRow f){if(slots.tryAcquire())launchReserved(f);}
    /** 推进一局到开打或作废；名额由调用方占好，结束时在这里还。 */
    private void launchReserved(GlobalFormationRow f) {
        long id=f.getBattleId();String instance=f.getInstanceId();
        if(!running.add(id)){slots.release();return;}
        preparing.merge(instance,1,Integer::sum);
        Runnable done=()->{preparing.computeIfPresent(instance,(node,battles)->battles==1?null:battles-1);running.remove(id);slots.release();};
        try{workers.execute(()->{GlobalFormationRow work=null;
            try{work=store.acquireWork(id);if(work.getState()==1)execute(work);else if(work.getCreateRequest().isEmpty())abort(work,0);else recover(work);}
            catch(Exception e){
                if(work==null&&GlobalMatchStore.WorkUnavailableException.in(e))log.debug("[match] formation battle={} is driven elsewhere",Long.toUnsignedString(id));
                else{if(work!=null)try{store.unknown(work);}catch(RuntimeException stale){log.debug("[match] formation work lease already moved on");}
                    log.error("[match] formation battle={} not finished, left to recovery",Long.toUnsignedString(id),e);}
            }
            finally{done.run();}});}
        catch(RejectedExecutionException closing){done.run();}
    }
    private com.game.match.script.BattleScriptResolver scriptResolver;
    private com.game.match.ranked.RankedStore rankedStore;
    private com.game.match.ranked.RankedTables rankedTables;
    private com.game.match.tournament.TournamentStore tournamentStore;
    public GlobalMatchService withBattleScriptResolver(com.game.match.script.BattleScriptResolver resolver){this.scriptResolver=resolver;return this;}
    public GlobalMatchService withRanked(com.game.match.ranked.RankedStore store,com.game.match.ranked.RankedTables tables){
        this.rankedStore=store;this.rankedTables=tables;return this;
    }
    public GlobalMatchService withTournamentStore(com.game.match.tournament.TournamentStore store){
        this.tournamentStore=store;return this;
    }
    /** 成局时已经定好两侧的模式照抄成员行，其余按模式分边。 */
    private int[] teams(GlobalFormationRow f,List<Long> roster) {
        int mode=f.getMode();
        if(mode!=MatchMode.MATCH_MODE_GUILD_WAR_PVP_VALUE&&mode!=MatchMode.MATCH_MODE_GUILD_WAR_SIEGE_VALUE&&mode!=MatchMode.MATCH_MODE_JIANGHU_DUEL_VALUE
                &&!com.game.common.team.TeamPolicyContract.isSidedMode(mode))
            return TeamAssignment.assign(MatchMode.forNumber(mode),f.getBattleId(),roster,
                    mode==MatchModes.FIVE_V_FIVE?ratings.loadAllCentiOrDefault(mode,roster):Map.of());
        int[] teams=f.getMembersList().stream().mapToInt(GlobalMember::getTeamIndex).toArray();
        long a=Arrays.stream(teams).filter(team->team==0).count(),b=Arrays.stream(teams).filter(team->team==1).count();
        boolean valid=a+b==teams.length&&!roster.contains(0L)&&new HashSet<>(roster).size()==roster.size()&&a>=1&&a<=5&&switch(mode){
            case MatchMode.MATCH_MODE_GUILD_WAR_SIEGE_VALUE->b==0; // 守方是持久化的 AI 阵容
            case MatchMode.MATCH_MODE_GUILD_WAR_PVP_VALUE->b>=1&&b<=5;
            default->a==b;
        };
        if(!valid)throw new IllegalStateException("persisted sides are invalid");
        return teams;
    }
    /** 本局的赛季或娱乐场预设：成局时冻结过就照抄，娱乐场的现建。论剑一定在成局事务里冻结过，没有就回 null，这一局不开。 */
    private RankedMatchContext presets(GlobalFormationRow f,List<Long> roster)throws Exception {
        if(!f.getRankedContext().isEmpty())return RankedMatchContext.parseFrom(f.getRankedContext());
        if(rankedStore==null||rankedTables==null)return RankedMatchContext.getDefaultInstance();
        int mode=f.getMode();
        if(mode==MatchModes.PVP_TEAM)return null;
        boolean chosen=roster.size()==1&&rankedTables.allowsOptionalFreePreset(f.getConfigId())
                &&store.joinRequestForTicket(f.getMembers(0).getPlayerId(),f.getMembers(0).getTicket())
                        .map(request->request.getCharacterPresetId()!=0||request.getPetPresetId()!=0).orElse(false);
        if(!chosen&&!rankedTables.usesFreePreset(mode,f.getConfigId()))return RankedMatchContext.getDefaultInstance();
        int sideSize=mode==MatchModes.POLARITY_5V5||mode==MatchModes.SKILL_CLONE?Math.max(1,roster.size()/2):roster.size();
        return rankedStore.buildFreePresetContext(mode,f.getConfigId(),sideSize,roster);
    }
    private GatherResult execute(GlobalFormationRow initial) {
        long started=System.nanoTime();var result=prepareAndCreate(initial);
        if(metrics!=null)metrics.gatherCompleted(initial.getMode(),result.outcome(),Duration.ofNanos(System.nanoTime()-started));
        log.info("[match] formation finished battle={} outcome={} elapsed_ms={}",Long.toUnsignedString(initial.getBattleId()),result.outcome().label(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
        return result;
    }
    private GatherResult prepareAndCreate(GlobalFormationRow initial) {
        var f=initial;
        try {
            List<Long> roster=f.getMembersList().stream().map(GlobalMember::getPlayerId).toList();
            hooks.beforePrepare(roster);
            int[] teams=teams(f,roster);
            var presets=presets(f,roster);
            if(presets==null)return unstarted(f,GatherOutcome.PREPARE_FAILED,0);
            var rankedContext=presets.equals(RankedMatchContext.getDefaultInstance())?null:presets;
            var activityContext=f.getActivityContext().isEmpty()?null:BattleActivityContext.parseFrom(f.getActivityContext());
            var tournamentContext=f.getTournamentContext().isEmpty()?null:com.game.proto.TournamentBattleContext.parseFrom(f.getTournamentContext());
            var puzzleContext=f.getTacticalPuzzleContext().isEmpty()?null:TacticalPuzzleBattleContext.parseFrom(f.getTacticalPuzzleContext());
            var duelContext=f.getJianghuDuelContext().isEmpty()?null:JianghuDuelBattleContext.parseFrom(f.getJianghuDuelContext());
            var duelRules=f.getCustomDuelRules().isEmpty()?null:CustomDuelRules.parseFrom(f.getCustomDuelRules());
            // 认不出队长就不开：不带标记照样打得了，可战前禁选同票时队长说了不算，而谁都看不出来
            Set<Long> squadCaptains=tournamentContext==null||tournamentStore==null?Set.of()
                    :tournamentStore.loadSquadCaptains(tournamentContext.getSquadAId(),tournamentContext.getSquadBId());
            // 生死状由下战书的队长付钱：他最后备战，别人先失败就不会白扣
            int payer=duelContext==null?-1:roster.indexOf(duelContext.getChallengerCaptainId());
            if(f.getMode()==MatchMode.MATCH_MODE_JIANGHU_DUEL_VALUE&&(payer<0||duelFees==null))throw new IllegalStateException("duel payer or fee rule is missing");
            List<Integer> order=new ArrayList<>(roster.size());for(int i=0;i<roster.size();i++)if(i!=payer)order.add(i);if(payer>=0)order.add(payer);
            int bossTrialKind=rankedTables==null?0:rankedTables.bossTrialKind(f.getConfigId());
            var snapshots=new BattlePlayerSnapshot[roster.size()];var fingerprints=new FingerprintCheck.Member[roster.size()];
            for(int i:order) {
                long player=roster.get(i);
                var prepare=PrepareBattleRequest.newBuilder().setPlayerId(player).setBattleId(f.getBattleId()).setBattleNodeId(f.getNodeId())
                        .setDeadlineMs(f.getDeadlineMs()).setPrepareDeadlineMs(Math.min(f.getCreatedMs()+120_000,f.getRetryMs()-1000))
                        .setBattleConfigId(f.getConfigId()).setMatchMode(f.getMode()).setIsWuxingTower(f.getIsWuxingTower());
                if(rankedContext!=null)prepare.setRankedContext(rankedContext);
                if(activityContext!=null)prepare.setActivityContext(activityContext);
                if(duelRules!=null)prepare.setCustomDuelRules(duelRules);
                if(i==payer)prepare.setJianghuDuelFee(duelFees.apply(duelContext));
                var result=scenes.prepare(prepare.build(),endpoint->store.prepared(initial,GlobalPreparedEndpoint.newBuilder().setPlayerId(player).setZoneId(endpoint.zoneId())
                        .setNodeId(endpoint.nodeId()).setHost(endpoint.target().host()).setPort(endpoint.target().port()).setInstanceId(endpoint.target().instanceId()).build()));
                switch(result){
                    case ScenePreparer.Prepare.Failed failed->{return unstarted(f,failed.outcome(),failed.rejected()?player:0);}
                    case ScenePreparer.Prepare.Ok ok->{
                        var stamped=com.game.match.precheck.OfflineHostedRules.stamp(
                                ok.response().getSnapshot().toBuilder().setTeamIndex(teams[i]).setIsTeamCaptain(squadCaptains.contains(player)).build(),
                                f.getMode(),bossTrialKind,props.offlineHostedPvp(),players,Deadline.after(4_500));
                        if(stamped.isEmpty()){
                            log.info("[match] member is hosted offline and this battle does not allow it battle={} player={}",Long.toUnsignedString(f.getBattleId()),Long.toUnsignedString(player));
                            return unstarted(f,GatherOutcome.PREPARE_FAILED,player);
                        }
                        snapshots[i]=stamped.get();
                        fingerprints[i]=new FingerprintCheck.Member(player,ok.response().getTableFingerprint());
                    }
                }
            }
            observeZones(f,snapshots);
            var fingerprint=FingerprintCheck.check(props.tableFingerprintMode(),List.of(fingerprints));
            if(fingerprint.mismatch()) {
                if(metrics!=null)metrics.fingerprintMismatch(props.tableFingerprintMode());
                log.error("[match] config fingerprints differ battle={} policy={} majority={} suspect={} members={}",Long.toUnsignedString(f.getBattleId()),
                        props.tableFingerprintMode().label(),fingerprint.majority(),Long.toUnsignedString(fingerprint.suspect()),
                        Arrays.stream(fingerprints).map(member->Long.toUnsignedString(member.playerId())+"="+member.fingerprint()).toList());
            }
            if(!fingerprint.proceed())return unstarted(f,GatherOutcome.FINGERPRINT_MISMATCH,fingerprint.offender());
            long seed=puzzleContext!=null&&puzzleContext.getPuzzleId()!=0L
                    ?com.game.match.puzzle.TacticalPuzzleSpecValidator.deterministicSeed(puzzleContext.getPuzzleId(),puzzleContext.getSpecRevision())
                    :seeds.nextLong();
            var request=CreateBattleRequest.newBuilder().setBattleId(f.getBattleId()).setBattleConfigId(f.getConfigId()).setMatchMode(f.getMode())
                    .setCreatedAtMs(Math.max(store.now(),f.getCreatedMs())).setDeadlineMs(f.getDeadlineMs()).setSeed(seed).addAllPlayers(List.of(snapshots))
                    .setTableFingerprint(fingerprint.passThrough()).setRequiredPhysicalRegion(f.getRegion()).setPlacementOperationId(f.getOperationId())
                    .setTargetInstanceId(f.getInstanceId()).setAdmitBeforeMs(Math.min(f.getCreatedMs()+120_000,f.getRetryMs()-1000))
                    .setOutcomeProtocolVersion(1);
            if(puzzleContext!=null)request.setTacticalPuzzleContext(puzzleContext);
            if(duelContext!=null)request.setJianghuDuelContext(duelContext);
            if(duelRules!=null)request.setCustomDuelRules(duelRules);
            List<BattlePlayerSnapshot> registered=new ArrayList<>();for(var defender:f.getAiDefenderSnapshotsList())registered.add(BattlePlayerSnapshot.parseFrom(defender));
            var garrison=com.game.match.gather.GuildWarGarrison.defenders(registered,snapshots[0]);request.addAllPlayers(garrison);
            if(rankedContext!=null)request.setRankedContext(rankedContext);
            if(activityContext!=null)request.setActivityContext(activityContext);
            if(tournamentContext!=null)request.setTournamentContext(tournamentContext);
            if(rankedTables!=null&&!f.getIsWuxingTower()) {
                int vowMask=f.getTrialVowMask();
                rankedTables.trialContextFor(f.getMode(),f.getConfigId(),activityContext,rankedContext)
                        .map(trial->vowMask==0?trial:trial.toBuilder().setChallengeVowMask(vowMask).build())
                        .ifPresent(request::setTrialContext);
            }
            // 观战可见性、局外人观战交流与战报录制标记建房时决定一次，随 formation 持久的 create_request 冻结
            var mode=MatchMode.forNumber(f.getMode());
            request.setSpectateVisibility(com.game.match.spectate.SpectateVisibilityPolicy.decide(mode,activityContext,duelRules,rankedContext));
            request.setSpectateChatEnabled(com.game.match.spectate.SpectateChatPolicy.decide(
                    mode, request.getSpectateVisibility(), List.of(snapshots),
                    com.game.match.spectate.SpectateChatPolicy.Config.DEFAULT));
            request.setRecordReplay(com.game.match.report.BattleReplayPolicy.decideForBattle(
                    mode,request.hasTrialContext()?request.getTrialContext():null,puzzleContext));
            if(scriptResolver!=null&&(rankedContext==null||!rankedContext.getUseFreePreset())) {
                var captains=f.getMembersList().stream().filter(GlobalMember::getCaptain).map(GlobalMember::getPlayerId).collect(java.util.stream.Collectors.toCollection(HashSet::new));
                if(!garrison.isEmpty())captains.add(garrison.getFirst().getPlayerId()); // 守旗阵用置顶那位的剧本
                request.addAllTeamScripts(scriptResolver.resolveForBattle(f.getBattleId(),f.getMode(),f.getConfigId(),request.getPlayersList(),captains));
            }
            var preflight=preflight(f);
            if(preflight==null)return unstarted(f,GatherOutcome.NOT_ALLOCATABLE,0);
            f=store.saveIntent(f,NetworkProbes.bytes(request.build()),preflight);
            return create(f);
        }catch(Exception e){
            log.error("[match] prepare or create battle failed battle={}",Long.toUnsignedString(initial.getBattleId()),e);
            // 建房原件没落库就一定没人建过房，当场放人；落了库只能等执行端给出结局
            if(f.getCreateRequest().isEmpty())return unstarted(f,GatherOutcome.INTERNAL,0);
            keep(f);return GatherResult.failed(GatherOutcome.CREATE_FAILED_ROOM_ALIVE,f.getBattleId());
        }
    }
    /** 这一局的人来自几个区，只作观测；区号取场景备战时填进快照的那个。 */
    private void observeZones(GlobalFormationRow f,BattlePlayerSnapshot[] snapshots) {
        var mix=Arrays.stream(snapshots).map(snapshot->snapshot.getRouting().getZoneId()).distinct().count()>1?ZoneMix.CROSS:ZoneMix.SINGLE;
        if(metrics!=null)metrics.gatherZoneMix(f.getMode(),mix);
        log.info("[match] every member is prepared battle={} zone_mix={} members={}",Long.toUnsignedString(f.getBattleId()),mix,
                Arrays.stream(snapshots).map(snapshot->Long.toUnsignedString(snapshot.getPlayerId())+"@z"+Integer.toUnsignedString(snapshot.getRouting().getZoneId())).toList());
    }
    /**
     * 没建过房的局当场收尾：放掉全员的票，{@code culprit} 是把这一局弄黄的人（他所在的整队退出排队，其余的人回队），0 = 没有谁的错。
     * 收尾本身失败就留着，由恢复按原件续做。
     */
    private GatherResult unstarted(GlobalFormationRow f,GatherOutcome outcome,long culprit) {
        try{abort(f,culprit);}
        catch(Exception e){log.warn("[match] releasing an unstarted formation failed, recovery will retry battle={}",Long.toUnsignedString(f.getBattleId()),e);keep(f);}
        return GatherResult.failed(outcome,f.getBattleId());
    }
    private void keep(GlobalFormationRow f) {
        try{store.unknown(f);}catch(RuntimeException stale){log.debug("全球工作租约已转移");}
    }
    private void suspect(GlobalFormationRow f){deathTracker.markSuspect(f.getBattleId(),f.getInstanceId());}
    /** 落建房原件之前问一次执行端：答得出、是原实例、接新房才往下走；不行回 null 并让选点避开它。 */
    private QueryBattleCreationResponse preflight(GlobalFormationRow f) {
        QueryBattleCreationResponse answer;
        try{answer=query(f,CALL_TIMEOUT_MS);}
        catch(Exception unreachable){log.warn("[match] battle node preflight failed instance={}",f.getInstanceId(),unreachable);fuse.unavailable(f.getInstanceId());return null;}
        if(answer.getTargetInstanceId().isEmpty()){fuse.gone(f.getInstanceId());return null;}
        if(!answer.getTargetInstanceId().equals(f.getInstanceId())||answer.getSupportedOutcomeProtocolVersion()!=1
                ||answer.getState()!=BattleCreationState.BATTLE_CREATION_ABSENT||answer.getRejectsNewBattles()){
            log.warn("[match] battle node refused by preflight instance={} state={} rejects_new={}",f.getInstanceId(),answer.getState(),answer.getRejectsNewBattles());
            fuse.unavailable(f.getInstanceId());return null;
        }
        return answer;
    }
    private GatherResult create(GlobalFormationRow f)throws Exception {
        var request=CreateBattleRequest.parseFrom(f.getCreateRequest());
        var known=store.terminal(f.getBattleId());
        if(known!=null&&known.getAdoptedOutcomeObserved()&&known.getAdoptedOutcomeProtocolVersion()!=1)
            throw new SecurityException("执行端已明确未采用v1，禁止继续Create");
        store.checkWork(f);
        CreateBattleResult result;
        try{result=invoke(f,CALL_TIMEOUT_MS,s->s.createBattle(request));}
        catch(Exception lost){fuse.unavailable(f.getInstanceId());suspect(f);throw lost;}
        if(result.getAdmission()==BattleAdmission.BATTLE_ADMISSION_NOT_ALLOCATABLE)fuse.unavailable(f.getInstanceId());
        if(result.getAdmission()==BattleAdmission.BATTLE_ADMISSION_ADMITTED
                &&CreateBattleResponse.parseFrom(result.getResponse()).getErrorMessage().getId()==0) {
            var actual=CreateBattleResponse.parseFrom(result.getResponse());
            store.adopted(f,actual.getAdoptedOutcomeProtocolVersion(),actual.getTargetInstanceId());
            fuse.recovered(f.getInstanceId());
            store.finish(f,true);project(f,request);return GatherResult.success(f.getBattleId());
        }
        // 拒绝也写入精确实例墓碑，防并发恢复中已经在途的同操作创建迟到复活。
        abort(f,0);return GatherResult.failed(GatherOutcome.CREATE_REJECTED,f.getBattleId());
    }
    private void recover(GlobalFormationRow f)throws Exception {
        QueryBattleCreationResponse actual;
        try{actual=query(f,CALL_TIMEOUT_MS);}catch(Exception lost){suspect(f);throw lost;}
        if(actual.getTargetInstanceId().isEmpty())suspect(f);
        switch(actual.getState()) {
            case BATTLE_CREATION_PRESENT -> {
                store.adopted(f,actual.getAdoptedOutcomeProtocolVersion(),actual.getTargetInstanceId());
                store.finish(f,true);project(f,CreateBattleRequest.parseFrom(f.getCreateRequest()));
            }
            case BATTLE_CREATION_ABORTED -> abort(f,0);
            case BATTLE_CREATION_ABSENT -> {if(!f.getCreateRequest().isEmpty()&&store.now()<CreateBattleRequest.parseFrom(f.getCreateRequest()).getAdmitBeforeMs())create(f);else abort(f,0);}
            default -> keep(f);
        }
    }
    /** @param culprit 没建过房时把这一局弄黄的人，见 {@link #unstarted}；0 = 没有 */
    void abort(GlobalFormationRow f,long culprit)throws Exception {
        if(f.getCreateRequest().isEmpty()){
            // 空内存快照不是证明。Store 在同一 SQL 事务核工作代次和原件后收尾，失租旧 worker 再也写不出 Create。
            var uncreated=store.finishUncreated(f,culprit);
            cancelPrepared(uncreated);
            return;
        }
        store.checkWork(f);
        QueryBattleCreationResponse actual;
        try{seal(f,CALL_TIMEOUT_MS);actual=query(f,CALL_TIMEOUT_MS);}catch(Exception lost){suspect(f);throw lost;}
        var state=actual.getState();
        if(state==BattleCreationState.BATTLE_CREATION_PRESENT){
            store.adopted(f,actual.getAdoptedOutcomeProtocolVersion(),actual.getTargetInstanceId());
            store.finish(f,true);return;
        }
        if(state!=BattleCreationState.BATTLE_CREATION_ABORTED){suspect(f);throw new IllegalStateException("撤销尚未由固定执行端确认");}
        store.checkWork(f);
        // 执行端确认过墓碑才走到这里：先在一笔 SQL 里写作废终局并放票或回队，再解冻场景的备战
        cancelPrepared(store.abortConfirmedNoRoom(f));
    }
    private void cancelPrepared(GlobalFormationRow f){
        // 已持久原端点 + 原 battle_id；失败由备战期限 reaper 收尾，迟到取消不能解开新局。
        for(var endpoint:f.getPreparedList())scenes.cancel(endpoint.getPlayerId(),f.getBattleId(),new ScenePreparer.Endpoint(endpoint.getZoneId(),
                endpoint.getNodeId(),new NodeRpcClients.Target(endpoint.getHost(),endpoint.getPort(),endpoint.getInstanceId())));
    }
    /** 向执行端发一次调用等多久。 */
    private static final long CALL_TIMEOUT_MS=3_000;
    private QueryBattleCreationResponse query(GlobalFormationRow f,long timeoutMs)throws Exception {
        return invoke(f,timeoutMs,s->s.queryBattleCreation(QueryBattleCreationRequest.newBuilder().setBattleId(f.getBattleId()).setPlacementOperationId(f.getOperationId())
                .setTargetInstanceId(f.getInstanceId()).build()));
    }
    /** 在原执行端立拒收墓碑：没建过房就永远建不了，已建的房照打。 */
    private void seal(GlobalFormationRow f,long timeoutMs)throws Exception {
        invoke(f,timeoutMs,s->s.destroyBattle(DestroyBattleRequest.newBuilder().setBattleId(f.getBattleId()).setPlacementOperationId(f.getOperationId())
                .setTargetInstanceId(f.getInstanceId()).setReason("global_match_abort_if_absent").build()));
    }
    private <R> R invoke(GlobalFormationRow f,long timeoutMs,Function<BattleNodeService,CompletableFuture<R>> action)throws Exception {
        return calls.callRemembered(new NodeRpcClients.Target(f.getHost(),f.getPort(),f.getInstanceId()),Duration.ofMillis(timeoutMs),action).get(timeoutMs+250,TimeUnit.MILLISECONDS);
    }
    private void project(GlobalFormationRow f,CreateBattleRequest request) {
        var p=BattlePlacement.newBuilder().setBattleId(f.getBattleId()).setMode(f.getMode()).setBattleConfigId(f.getConfigId()).setCreatedAtMs(f.getCreatedMs())
                .setDeadlineMs(f.getDeadlineMs()).setBattleNodeId(f.getNodeId()).setBattleInstanceId(f.getInstanceId()).setRpcHost(f.getHost()).setRpcPort(f.getPort()).setAttempt(1);
        request.getPlayersList().forEach(s->{p.addPlayerNames(s.getPlayerName());p.addPlayerIds(s.getPlayerId());});
        if (request.hasRankedContext() && !request.getRankedContext().getUseFreePreset()
                && request.getRankedContext().getSeasonId() != 0) {
            p.setRankedTeamSize(request.getRankedContext().getTeamSize())
                    .setRankedPeakRatingCenti(request.getRankedContext().getPeakRatingCenti());
        }
        // 抄建房原件里冻结的可见性与观战交流开关：开局钩子据此只公开公开局
        p.setSpectateVisibility(request.getSpectateVisibilityValue())
                .setSpectateChatEnabled(request.getSpectateChatEnabled())
                .setSpectateFeatured(request.hasTournamentContext()&&!request.getTournamentContext().getIsWarmup());
        try{hooks.onStarted(p.build());}catch(RuntimeException e){log.warn("[match] spectate display not published battle={}",Long.toUnsignedString(f.getBattleId()),e);}
        if(request.hasJianghuDuelContext()){
            try{duelStarted.accept(f.getBattleId(),request.getJianghuDuelContext());}
            catch(RuntimeException e){log.error("[match] publishing the duel start notice failed battle={}",Long.toUnsignedString(f.getBattleId()),e);}
        }
        if(tournamentStore!=null&&request.hasTournamentContext()){
            // 名册里的名字与外观按这次的场景快照刷新；没写成不影响开战，下一场再补
            try{tournamentStore.syncMemberProfiles(request.getTournamentContext().getSeasonId(),request.getPlayersList());}
            catch(java.sql.SQLException|RuntimeException e){log.error("[match] tournament member profile sync failed battle={}",Long.toUnsignedString(f.getBattleId()),e);}
        }
    }
    private final BattleInstanceDeathTracker deathTracker = new BattleInstanceDeathTracker();

    public BattleInstanceDeathTracker deathTracker() {
        return deathTracker;
    }

    /**
     * 原实例还在不在的一次观察。只认三种失活证据：原地址上应答的是另一个进程；端口当场拒连且目录里已没有它；调度层说这个地址上没有活着的 Pod。
     * 超时、主机不可达、RPC 出错，或者只是目录里没有，都判不了。
     *
     * @param answer 刚问到的应答；没问到为 null
     */
    private BattleInstanceDeathTracker.ProbeOutcome observe(GlobalFormationRow f,QueryBattleCreationResponse answer) {
        if(answer!=null&&answer.getTargetInstanceId().equals(f.getInstanceId()))return new BattleInstanceDeathTracker.ProbeOutcome.OriginalAlive();
        if(answer!=null)return answer.getTargetInstanceId().isEmpty()
                ?new BattleInstanceDeathTracker.ProbeOutcome.ObservedDead(BattleInstanceDeathTracker.EvidenceKind.DIFFERENT_INSTANCE_ANSWERED)
                :new BattleInstanceDeathTracker.ProbeOutcome.Inconclusive();
        boolean deregistered=false;
        try{deregistered=directory.listAsync(0).get(1,TimeUnit.SECONDS).stream().noneMatch(node->node.getInstanceId().equals(f.getInstanceId()));}
        catch(Exception unread){log.warn("[match] battle node directory unreadable, no liveness evidence from it",unread);}
        if(deregistered&&refused(f.getHost(),f.getPort()))
            return new BattleInstanceDeathTracker.ProbeOutcome.ObservedDead(BattleInstanceDeathTracker.EvidenceKind.CONNECTION_REFUSED_AND_DEREGISTERED);
        if(podGone.test(f.getHost()))
            return new BattleInstanceDeathTracker.ProbeOutcome.ObservedDead(BattleInstanceDeathTracker.EvidenceKind.NO_LIVE_ENDPOINT_FOR_IP);
        return new BattleInstanceDeathTracker.ProbeOutcome.Inconclusive();
    }
    /** 端口当场回了拒连：主机活着、那个端口上没人听。网络或主机不可达在 JDK 里也是 ConnectException，不算。 */
    static boolean refused(String host,int port) {
        try(var socket=new java.net.Socket()){socket.connect(new java.net.InetSocketAddress(host,port),1_000);return false;}
        catch(java.net.ConnectException e){return e.getMessage()!=null&&e.getMessage().toLowerCase(Locale.ROOT).contains("refused");}
        catch(java.io.IOException|RuntimeException e){return false;}
    }
    /** 截止之后向原执行端取一次作废证据（{@link DeadlineAbort.Probe}）：过了截止不会再建房，可以先立拒收墓碑再问。 */
    public DeadlineAbort.Evidence deadlineEvidence(GlobalFormationRow f) {
        String instance=f.getInstanceId();
        if(deathTracker.isConfirmedDead(instance))return DeadlineAbort.Evidence.INSTANCE_GONE;
        var budget=Deadline.after(DeadlineAbort.PROBE_TIMEOUT_MS);boolean sealed=false;QueryBattleCreationResponse answer=null;
        try{seal(f,DeadlineAbort.PROBE_TIMEOUT_MS);sealed=true;}
        catch(Exception lost){log.debug("[match] deadline seal not confirmed battle={}",Long.toUnsignedString(f.getBattleId()));}
        try{if(!budget.expired())answer=query(f,budget.remainingMillis());}
        catch(Exception lost){log.debug("[match] deadline probe got no answer battle={}",Long.toUnsignedString(f.getBattleId()));}
        return switch(observe(f,answer)){
            case BattleInstanceDeathTracker.ProbeOutcome.OriginalAlive alive->{
                deathTracker.recordAlive(instance);
                yield switch(answer.getState()){
                    case BATTLE_CREATION_PRESENT->DeadlineAbort.Evidence.BATTLE_STILL_HOLDS;
                    case BATTLE_CREATION_ABORTED->sealed?DeadlineAbort.Evidence.NO_ROOM:DeadlineAbort.Evidence.UNDETERMINED;
                    default->DeadlineAbort.Evidence.UNDETERMINED;
                };
            }
            case BattleInstanceDeathTracker.ProbeOutcome.ObservedDead dead->deathTracker.recordObservation(instance,dead.kind(),monotonicMs())
                    ?DeadlineAbort.Evidence.INSTANCE_GONE:DeadlineAbort.Evidence.INSTANCE_GONE_PENDING;
            case BattleInstanceDeathTracker.ProbeOutcome.Inconclusive unknown->DeadlineAbort.Evidence.UNDETERMINED;
        };
    }
    /** 可疑实例的复查排期：问不出结果就 5 秒起翻倍、封顶 30 秒；看到一次失活后隔够复核间隔再看一次。 */
    private record Watch(long nextMs,long delayMs) { }
    private final Map<String,Watch> watches=new ConcurrentHashMap<>();
    private void watchSuspects() {
        var suspects=deathTracker.suspectsByInstance();watches.keySet().retainAll(suspects.keySet());
        long now=monotonicMs();
        for(var entry:suspects.entrySet()){
            var watch=watches.get(entry.getKey());
            if(watch!=null&&now<watch.nextMs())continue;
            if(!slots.tryAcquire())return;
            long delay=watch==null?5_000:Math.min(30_000,2*watch.delayMs());
            watches.put(entry.getKey(),new Watch(now+delay,delay)); // 先排好下一次再去问，慢的这一次不会被重复派
            try{workers.execute(()->{try{recheck(entry.getKey(),entry.getValue(),delay);}catch(RuntimeException e){log.warn("[match] suspect instance recheck failed instance={}",entry.getKey(),e);}finally{slots.release();}});}
            catch(RejectedExecutionException closing){slots.release();return;}
        }
    }
    /** 同一实例上的局共用一次询问；截止之前只查询，不立墓碑。 */
    private void recheck(String instance,List<Long> battles,long delay) {
        var seen=new BattleInstanceDeathTracker.ProbeOutcome[1];
        for(long battle:battles){
            probeSuspectBattle(battle,f->{
                if(seen[0]==null){
                    QueryBattleCreationResponse answer=null;
                    try{answer=query(f,CALL_TIMEOUT_MS);}catch(Exception lost){log.debug("[match] suspect instance did not answer instance={}",instance);}
                    seen[0]=observe(f,answer);
                }
                return seen[0];
            },monotonicMs());
            if(seen[0] instanceof BattleInstanceDeathTracker.ProbeOutcome.OriginalAlive)return;
        }
        if(seen[0] instanceof BattleInstanceDeathTracker.ProbeOutcome.ObservedDead)
            watches.computeIfPresent(instance,(id,watch)->new Watch(monotonicMs()+DeadlineAbort.GONE_RECHECK_MS,delay));
    }

    /**
     * 对被标记为可疑的对局执行一次只读失活探查（截止前只读，绝不发 DestroyBattle 立拒收墓碑）。
     * 原实例应答即撤除怀疑；同一实例累计两次失活观察且相隔不少于 30 秒时，提前竞争落盘 SQL ABORT 并投作废结算。
     *
     * @return 提前作废结果：0=未达条件或无变更，1=已被正常 COMPLETE，2=已提前作废 ABORT
     */
    public int probeSuspectBattle(long battleId,
                                  Function<GlobalFormationRow, BattleInstanceDeathTracker.ProbeOutcome> probe,
                                  long nowMs) {
        var f = store.formation(battleId);
        if (f == null || f.getState() == 5) {
            deathTracker.clearBattle(battleId);
            return 0;
        }
        var terminal = store.terminal(battleId);
        if (terminal != null && terminal.getTerminalDecision() != 0) {
            deathTracker.clearBattle(battleId);
            return terminal.getTerminalDecision();
        }
        var outcome = probe.apply(f);
        if (outcome instanceof BattleInstanceDeathTracker.ProbeOutcome.OriginalAlive) {
            deathTracker.recordAlive(f.getInstanceId());
            return 0;
        }
        if (outcome instanceof BattleInstanceDeathTracker.ProbeOutcome.ObservedDead dead) {
            if (deathTracker.recordObservation(f.getInstanceId(), dead.kind(), nowMs)) {
                int decision = store.abortConfirmedDeadInstance(battleId);
                if (decision != 0) {
                    deathTracker.clearBattle(battleId);
                }
                return decision;
            }
        }
        return 0;
    }

    /** 剩余不足这么久就不再拨号：问不出结果，还会把超时算到战斗节点头上。 */
    private static final long REISSUE_MIN_CALL_MS=200;
    /** 补签 179（同 Go {@code globalRequestBattleTicket}）：先核本人确有参战或观战许可，再问原执行端房间还在不在，由它签票；两跳合用一份 3 秒。 */
    public RequestBattleTicketResponse reissue(SessionContext actor,long battle,Deadline deadline) {
        if(actor.getPlayerId()==0)return noTicket(MatchTip.NO_IDENTITY,ReissueResult.NO_SESSION);
        try {
            current(actor,deadline);
            if(spectators==null)throw new IllegalStateException("SQL参战/观战准入未装配");
            String operation=spectators.authority().reissue(actor,battle,deadline);
            var f=store.formation(battle);
            if(f==null||f.getState()==5)return noTicket(MatchTip.REISSUE_BATTLE_GONE,ReissueResult.NOT_FOUND);
            Deadline calls=deadline.earlierOf(Deadline.after(CALL_TIMEOUT_MS));
            if(calls.remainingMillis()<REISSUE_MIN_CALL_MS)return noTicket(MatchTip.BUSY,ReissueResult.INTERNAL);
            QueryBattleCreationResponse answer;
            try{answer=query(f,calls.remainingMillis());}catch(Exception lost){suspect(f);throw lost;}
            var state=answer.getState();
            if(answer.getTargetInstanceId().isEmpty())suspect(f);
            else if(answer.getTargetInstanceId().equals(f.getInstanceId()))deathTracker.recordAlive(f.getInstanceId());
            // 已确认建过房的局问不到房间才是打完了；还在建房途中的先回稍后再试
            if(state==BattleCreationState.BATTLE_CREATION_ABORTED||state==BattleCreationState.BATTLE_CREATION_ABSENT&&f.getState()==4)
                return noTicket(MatchTip.REISSUE_BATTLE_GONE,ReissueResult.NOT_FOUND);
            if(state!=BattleCreationState.BATTLE_CREATION_PRESENT||calls.expired())return noTicket(MatchTip.BUSY,ReissueResult.INTERNAL);
            // battle 自己检查参战者/观众名单，SQL 落点不依赖 Redis 展示索引；它的裁决原样透传
            var result=invoke(f,calls.remainingMillis(),s->s.issueBattleTicket(IssueBattleTicketRequest.newBuilder().setPlayerId(actor.getPlayerId()).setBattleId(battle)
                .setSpectatorOperationId(operation).setTargetInstanceId(f.getInstanceId()).build()));
            if(metrics!=null)metrics.reissue(result.getErrorMessage().getId()==0?ReissueResult.OK:ReissueResult.REJECTED);
            return passThrough(result);
        }catch(Exception e){
            log.warn("[match] battle ticket not reissued player={} battle={}: {}",Long.toUnsignedString(actor.getPlayerId()),Long.toUnsignedString(battle),e.toString());
            return noTicket(MatchTip.REISSUE_BATTLE_UNAVAILABLE,ReissueResult.INTERNAL);
        }
    }
    /** 两个字段有就带、没有就不带，不改写。 */
    private static RequestBattleTicketResponse passThrough(IssueBattleTicketResponse verdict){
        var response=RequestBattleTicketResponse.newBuilder();
        if(verdict.hasErrorMessage())response.setErrorMessage(verdict.getErrorMessage());
        if(verdict.hasAssignment())response.setAssignment(verdict.getAssignment());
        return response.build();
    }
    private RequestBattleTicketResponse noTicket(MatchTip tip,ReissueResult result){
        if(metrics!=null)metrics.reissue(result);
        return MatchTips.reissueRejected(tip);
    }
    @Override public void close(){var live=this.liveness;if(live!=null){live.close();}admissionTimer.shutdownNow();workers.shutdown();try{if(!workers.awaitTermination(10,TimeUnit.SECONDS))workers.shutdownNow();}
        catch(InterruptedException e){Thread.currentThread().interrupt();workers.shutdownNow();}}
}
