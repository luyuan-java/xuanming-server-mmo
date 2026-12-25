package com.game.battle.room;

import com.game.battle.engine.BattleConstants;
import com.game.battle.engine.BattleStart;
import com.game.battle.engine.TurnBattleEngine;
import com.game.battle.metrics.BattleMetrics;
import com.game.battle.metrics.BattleMetrics.CreateResult;
import com.game.battle.metrics.BattleMetrics.Disconnect;
import com.game.battle.metrics.BattleMetrics.ObserverReclaim;
import com.game.battle.metrics.BattleMetrics.RoomEnd;
import com.game.battle.metrics.BattleMetrics.RoundTrigger;
import com.game.battle.metrics.BattleMetrics.SceneEventKind;
import com.game.battle.metrics.BattleMetrics.SceneEventResult;
import com.game.battle.metrics.BattleMetrics.TicketPath;
import com.game.battle.protocol.BattleMessageIds.Notify;
import com.game.battle.push.BattleOutbound;
import com.game.battle.ticket.BattleTicketIssuer;
import com.game.proto.AddObserverRequest;
import com.game.proto.AddObserverResponse;
import com.game.proto.BattleAssignedS2C;
import com.game.proto.BattleEndS2C;
import com.game.proto.BattlePingS2C;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.BattlePrepState;
import com.game.proto.BattlePrepUpdateS2C;
import com.game.proto.BattleReplayEnvelope;
import com.game.proto.BattleRouting;
import com.game.proto.BattleSettlementData;
import com.game.proto.BattleStateS2C;
import com.game.proto.CreateBattleRequest;
import com.game.proto.CreateBattleResponse;
import com.game.proto.DestroyBattleRequest;
import com.game.proto.GetBattleStateRequest;
import com.game.proto.IssueBattleTicketRequest;
import com.game.proto.IssueBattleTicketResponse;
import com.game.proto.MessageContent;
import com.game.proto.RemoveObserverRequest;
import com.game.proto.RemoveObserverResponse;
import com.game.proto.SendBattlePingRequest;
import com.game.proto.SendBattlePingResponse;
import com.game.proto.SetAutoBattleRequest;
import com.game.proto.SetAutoBattleResponse;
import com.game.proto.SpectateEndS2C;
import com.game.proto.StopWatchBattleRequest;
import com.game.proto.StopWatchBattleResponse;
import com.game.proto.SubmitBattleActionRequest;
import com.game.proto.SubmitBattleActionResponse;
import com.game.proto.SurrenderBattleRequest;
import com.game.proto.SurrenderBattleResponse;
import com.game.proto.SurrenderVoteS2C;
import com.game.proto.TipInfoMessage;
import com.game.proto.TurnResultS2C;
import com.game.proto.UpdateBattlePrepRequest;
import com.game.proto.UpdateBattlePrepResponse;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.eBattleOutcome;
import com.game.proto.eBattleTicketRole;
import com.game.proto.eSpectateEndReason;
import com.game.table.CommonErrorTip.common_error;
import com.game.table.MatchErrorTip;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.lang.ref.WeakReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link BattleRoomService} 的实现（基线 {@code BattleRoomManager}，{@code room.cpp:486-1653}、{@code :2033-2081}；battle-node-spec §4、§5、§7.6）。
 *
 * <p>内部件：房间表 {@link RoomTable}（唯一增删口，hooks 维护房间数）、{@link BattleRoom}、视角裁剪 {@link BattleViews}、
 * 指纹闸 {@link FingerprintGuard}、结果组装 {@link BattleResultAssembler}、下行出口 {@link BattleOutbound}、签票 {@link BattleTicketIssuer}。
 *
 * <p><b>线程</b>：除 {@link #roomCount()} 外全部方法与全部计时器回调都在逻辑线程上执行（方法开头 {@link BattleScheduler#assertInLoop()}），
 * 内部无锁。计时器回调捕获房间对象，执行时比较对象身份（{@code rooms.find(id) == room && !room.closed}，§11 N14），
 * Destroy 之后同 id 重建时旧回调打不到新房间。
 *
 * <p><b>R8</b>：{@link #resolveRound} 可能当场收尾并删房，所以只由回合计时器调，请求处理里从不直接结算（{@link #scheduleNextRound}）。
 * 出站端口与大厅回落的异常一律吞掉并打 ERROR：外部缺陷不能把房间的收尾流程打断在半路。
 */
public final class BattleRoomServiceImpl implements BattleRoomService {

    private static final Logger log = LoggerFactory.getLogger(BattleRoomServiceImpl.class);

    static final int SUCCESS = common_error.kSuccess_VALUE;
    static final int INVALID_TABLE_DATA = common_error.kInvalidTableData_VALUE;
    static final int SERVICE_UNAVAILABLE = common_error.kServiceUnavailable_VALUE;
    static final int ENTITY_IS_NULL = common_error.kEntityIsNull_VALUE;
    static final int INVALID_PARAMETER = common_error.kInvalidParameter_VALUE;
    static final int FEATURE_UNAVAILABLE = common_error.kFeatureUnavailable_VALUE;
    /** 观众席已满：直接回 match 段的满员码，match 原样映射给客户端「观战人数已满」（不再借通用限流码 1008）。 */
    static final int SPECTATE_FULL = MatchErrorTip.match_error.kMatchSpectateFull_VALUE;
    static final int PLAYER_NOT_FOUND_IN_SESSION = common_error.kPlayerNotFoundInSession_VALUE;

    private final RoomDependencies deps;
    private final BattleScheduler scheduler;
    private final BattleClock clock;
    private final BattleMetrics metrics;
    private final FingerprintGuard fingerprints;
    private final BattleTicketIssuer issuer;
    private final BattleOutbound outbound;
    private final AtomicInteger roomCount = new AtomicInteger();
    private final RoomTable<BattleRoom> rooms;
    private final ObserverOperationLedger observerOperations;
    private CompletableFuture<ShutdownReport> shutdown;
    private Cancellable shutdownTimeout=Cancellable.NONE;
    private boolean outcomeCommitsStopped;
    /** 终局滞留的房间数（指标抓取线程也读）。 */
    private final AtomicInteger stuckOutcomeRooms = new AtomicInteger();
    private Cancellable stuckOutcomeReport = Cancellable.NONE;
    private volatile boolean autoHumanLikePveAiEnabled = true;
    private com.game.battle.ai.PveLlmDirector pveLlmDirector;
    private java.util.function.LongConsumer beforeCreateBattleReply = battleId -> { };

    public BattleRoomServiceImpl(RoomDependencies deps) {
        this.deps = Objects.requireNonNull(deps, "deps");
        this.scheduler = deps.scheduler();
        this.clock = deps.clock();
        this.metrics = deps.metrics();
        this.fingerprints = new FingerprintGuard(deps.fingerprintMode(), deps.tableFingerprint(), metrics);
        this.issuer = new BattleTicketIssuer(deps.identity(), deps.tickets(), metrics);
        this.outbound = new BattleOutbound(deps.messageIds(), deps.lobby(), metrics);
        this.observerOperations=new ObserverOperationLedger(deps.identity().instanceId(),clock::epochMillis,ObserverOperationLedger.DEFAULT_CAPACITY);
        this.rooms = new RoomTable<>(new RoomHooks() {
            @Override
            public void onCreated(long battleId) {
                roomCount.incrementAndGet();
            }

            @Override
            public void onRemoved(long battleId) {
                roomCount.decrementAndGet();
            }
        });
        metrics.bindStuckOutcomeRooms(stuckOutcomeRooms::get);
    }

    /** 构造时给的依赖（装配与测试核对用）。 */
    public RoomDependencies dependencies() {
        return deps;
    }

    @Override
    public void setAutoHumanLikePveAiEnabled(boolean enabled) {
        this.autoHumanLikePveAiEnabled = enabled;
    }

    @Override
    public void setBeforeCreateBattleReply(java.util.function.LongConsumer action) {
        this.beforeCreateBattleReply = Objects.requireNonNull(action, "action");
    }

    @Override
    public void setPveLlmDirector(com.game.battle.ai.PveLlmDirector director) {
        if (this.pveLlmDirector != null && this.pveLlmDirector != director) {
            this.pveLlmDirector.stop();
        }
        this.pveLlmDirector = director;
        metrics.bindPveLlmDirector(director);
    }

    // ===================================================================================== 控制面
    @Override public com.game.proto.QueryObserverResponse queryObserver(com.game.proto.QueryObserverRequest request){
        scheduler.assertInLoop();if(!observerOperations.queryValid(request))return com.game.proto.QueryObserverResponse.getDefaultInstance();
        var room=rooms.find(request.getBattleId());boolean active=room!=null&&room.isObserver(request.getObserverPlayerId())&&request.getSpectatorOperationId().equals(room.observerOperations.get(request.getObserverPlayerId()));
        return com.game.proto.QueryObserverResponse.newBuilder().setState(active?com.game.proto.ObserverAdmissionState.OBSERVER_ADMISSION_ACTIVE:com.game.proto.ObserverAdmissionState.OBSERVER_ADMISSION_ABSENT)
                .setSpectatorOperationId(request.getSpectatorOperationId()).setTargetInstanceId(observerOperations.instance()).build();
    }
    @Override public boolean containsBattle(long battleId){scheduler.assertInLoop();return rooms.find(battleId)!=null;}

    @Override
    public CreateBattleResponse createBattle(CreateBattleRequest request, RoomOrigin origin) {
        scheduler.assertInLoop();
        Objects.requireNonNull(origin, "origin");
        long battleId = request.getBattleId();
        // battle_id 在第一行就回填，每条路径都带（room.cpp:490）
        CreateBattleResponse.Builder response = CreateBattleResponse.newBuilder().setBattleId(battleId);
        if(shutdown!=null)return response.setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();

        // 0 幂等：match 补偿路径可能重试；不比较请求内容、零副作用（B7）
        if (rooms.find(battleId) != null) {
            metrics.roomCreate(CreateResult.IDEMPOTENT);
            log.info("CreateBattle 幂等命中 battle_id={} origin={}", Long.toUnsignedString(battleId), origin);
            return response.setAdoptedOutcomeProtocolVersion(rooms.find(battleId).originalCreate.getOutcomeProtocolVersion())
                    .setTargetInstanceId(deps.identity().instanceId()).build();
        }
        // 1–2 参数与路由 fail-closed
        String invalid = invalidReason(request);
        if (invalid != null) {
            metrics.roomCreate(CreateResult.INVALID);
            log.error("CreateBattle 参数非法 battle_id={} reason={}", Long.toUnsignedString(battleId), invalid);
            return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
        }
        // 3 指纹闸
        if (fingerprints.check(request) == FingerprintGuard.Decision.REJECT) {
            metrics.roomCreate(CreateResult.FINGERPRINT_REJECT);
            return response.setErrorMessage(TipInfoMessage.newBuilder().setId(FEATURE_UNAVAILABLE)
                    .addParameters(fingerprints.rejectionText(request))).build();
        }
        // 4 引擎开局（房间还是局部对象，拒绝即无副作用）
        boolean autoHumanLikePveAi = autoHumanLikePveAiEnabled
                && (request.getMatchMode() == BattleConstants.MATCH_MODE_PVE_SOLO
                || request.getMatchMode() == BattleConstants.MATCH_MODE_PVE_TEAM);
        TurnBattleEngine engine;
        switch (TurnBattleEngine.start(request, deps.data(), Map.of(), autoHumanLikePveAi)) {
            case BattleStart.Started started -> engine = started.engine();
            case BattleStart.Rejected rejected -> {
                metrics.roomCreate(CreateResult.ENGINE_REJECT);
                log.error("CreateBattle 引擎初始化失败（快照 / 表数据非法） battle_id={} battle_config_id={} reason={} detail={}",
                        Long.toUnsignedString(battleId), Integer.toUnsignedString(request.getBattleConfigId()), rejected.reason(),
                        rejected.detail());
                return response.setErrorMessage(tip(INVALID_TABLE_DATA)).build();
            }
        }
        for (String rejection : engine.scriptRejections()) {
            log.error("[battle] ignored invalid team battle script battle_id={} detail={}",
                    Long.toUnsignedString(battleId), rejection);
        }
        for (String warning : engine.garrisonWarnings()) {
            log.warn("[battle] stale guild garrison snapshot battle_id={} detail={}", Long.toUnsignedString(battleId), warning);
        }
        // 6 整场期限：deadline_ms ≤ now（不只是没填）一律取兜底；必须在签票之前落到房间上
        long now = clock.epochMillis();
        long deadlineMs = request.getDeadlineMs();
        if (Long.compareUnsigned(deadlineMs, now) <= 0) {
            deadlineMs = now + RoomConstants.DEFAULT_DEADLINE_MS;
        }
        // 5 抄参战名单（无符号升序）
        BattleRoom room = new BattleRoom(battleId, request.getMatchMode(), request.getBattleConfigId(), request.getActivityContext(),
                origin, engine, deadlineMs);
        room.originalCreate=request;
        room.requiresResultConfirmation = !request.getPlacementOperationId().isEmpty() && origin.publishesResult();
        for (BattlePlayerSnapshot snapshot : request.getPlayersList()) {
            if (snapshot.getAiControlled()) {
                continue;
            }
            room.routingByPlayer.put(snapshot.getPlayerId(), snapshot.getRouting());
            if (snapshot.getMinorPlayDeadlineMs() != 0L) {
                room.minorPlayLimits.put(snapshot.getPlayerId(),
                        new BattleRoom.MinorPlayLimit(snapshot.getMinorPlayDeadlineMs()));
            }
            if (snapshot.getAfkHostingUntilMs() != 0L) {
                room.afkHostingUntilMs.put(snapshot.getPlayerId(), snapshot.getAfkHostingUntilMs());
            }
        }
        // 7 fail-closed 预签：插表、装计时器、推送、发确认之前给全体参战者签好；任一人签不出整局拒绝，零副作用
        Map<Long, BattleAssignedS2C> assignments = new HashMap<>();
        for (long playerId : room.routingByPlayer.keySet()) {
            Optional<BattleAssignedS2C> assigned = issuer.issue(battleId, playerId, room.ticketExpireAtMs(playerId),
                    eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT, TicketPath.CREATE);
            if (assigned.isEmpty()) {
                metrics.roomCreate(CreateResult.TICKET_FAILED);
                log.error("CreateBattle 参战票据签不出，拒绝开局(kServiceUnavailable) battle_id={} player_id={}",
                        Long.toUnsignedString(battleId), Long.toUnsignedString(playerId));
                return response.setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();
            }
            assignments.put(playerId, assigned.get());
        }
        // 8 插表 = 房间生命周期起点
        if (rooms.emplace(battleId, room) == null) {
            // 开头已判过幂等且同一逻辑任务内无人插表：走到这里是程序缺陷。按幂等命中处理（回 OK），否则会诱发 match 的补偿 destroy
            metrics.roomCreate(CreateResult.IDEMPOTENT);
            log.error("CreateBattle 重复插表（幂等判定失效），新建的房间对象丢弃 battle_id={}", Long.toUnsignedString(battleId));
            return response.build();
        }

        // ---- 插表之后的副作用，顺序固定（room.cpp:597-632）
        long untilDeadline = deadlineMs - now;
        room.battleTimer = scheduler.after(untilDeadline < 0 ? Long.MAX_VALUE : untilDeadline, () -> onBattleDeadline(room));
        armMinorPlayDeadlineTimer(room);
        boolean inPrepPhase = engine.isInPrepPhase();
        if (inPrepPhase) {
            // 论剑 V3 战前 15 秒明牌变阵期：延迟录制回放起点与第 1 回合计时至亮牌开打后。
            armPrepTimer(room);
        } else {
            beginFirstRound(room);
            maybeRequestSlowBrainAdvice(room);
        }
        BattleStateS2C start = fullState(room);
        if (request.getRecordReplay() && !inPrepPhase) {
            room.replay = new BattleReplayRecorder(request, deps.tableFingerprint(), engine.replayActorBuilds(),
                    BattleViews.forObserver(start));
        }
        for (Map.Entry<Long, BattleRouting> entry : room.routingByPlayer.entrySet()) {
            long playerId = entry.getKey();
            ViewerState view = participantView(room, start, playerId);
            // 177 先于 143（R5、O1）：同一批交给出口，经 gate 时是一条 GatePush{message_batch}
            outbound.pushLobby(battleId, playerId, room.directOf(playerId), List.of(
                    outbound.announcement(Notify.BATTLE_ASSIGNED, assignments.get(playerId)),
                    outbound.announcement(Notify.BATTLE_START, view.toBattleStart(battleId))));
            confirm(room, playerId, entry.getValue());
        }
        room.confirmResendTimer = scheduler.every(RoomConstants.CONFIRM_RESEND_INTERVAL_MS, () -> resendConfirmed(room));

        metrics.roomCreate(CreateResult.OK);
        log.info("CreateBattle 成功 battle_id={} players={} battle_config_id={} match_mode={} deadline_ms={} origin={} activity_kind={} "
                        + "activity_id={}",
                Long.toUnsignedString(battleId), request.getPlayersCount(), Integer.toUnsignedString(request.getBattleConfigId()),
                request.getMatchMode(), Long.toUnsignedString(deadlineMs), origin, request.getActivityContext().getKindValue(),
                request.getActivityContext().getActivityId());
        beforeCreateBattleReply.accept(battleId);
        return response.setAdoptedOutcomeProtocolVersion(room.originalCreate.getOutcomeProtocolVersion())
                .setTargetInstanceId(deps.identity().instanceId()).build();
    }

    /**
     * 建房第 1–2 步的纯判定（{@code room.cpp:499-521}）：{@code battle_id == 0} 或没有玩家；任一快照的 {@code routing.gate_instance_id}
     * 或 {@code scene_instance_id} 为空（出站防僵尸过滤会被关掉，打完也送不回结果）。开战时离线托管的人没有大厅连接，gate 路由
     * 本来就是空的，只要求 scene 路由。通过返回 null，否则返回日志用的原因。
     */
    static String invalidReason(CreateBattleRequest request) {
        if(request.getOutcomeProtocolVersion()>1||request.getOutcomeProtocolVersion()==1
                &&(request.getPlacementOperationId().isBlank()||request.getTargetInstanceId().isBlank()))
            return "终局协议版本未知或缺少固定原身份";
        if (request.getBattleId() == 0 || request.getPlayersCount() == 0) {
            return "battle_id 为 0 或没有玩家: players=" + request.getPlayersCount();
        }
        int humanCount = 0;
        for (BattlePlayerSnapshot snapshot : request.getPlayersList()) {
            if (snapshot.getAiControlled()) {
                continue;
            }
            humanCount++;
            BattleRouting routing = snapshot.getRouting();
            if ((routing.getGateInstanceId().isEmpty() && !snapshot.getOfflineHosted()) || routing.getSceneInstanceId().isEmpty()) {
                return "路由信息不完整: player_id=" + Long.toUnsignedString(snapshot.getPlayerId()) + " gate_instance_id="
                        + routing.getGateInstanceId() + " scene_instance_id=" + routing.getSceneInstanceId();
            }
        }
        if (humanCount == 0) {
            return "至少需要一名真人参战者: players=" + request.getPlayersCount();
        }
        return null;
    }

    @Override
    public void destroyBattle(DestroyBattleRequest request) {
        scheduler.assertInLoop();
        BattleRoom room = rooms.find(request.getBattleId());
        if (room == null) {
            log.info("DestroyBattle 幂等命中 battle_id={} reason={}", Long.toUnsignedString(request.getBattleId()), request.getReason());
            return;
        }
        if (!room.originalCreate.getPlacementOperationId().isEmpty()) {
            // 全球匹配建的房间只由 match 的持久决定收尾（基线 battle_room_manager.cpp HandleDestroyBattle）。没有原操作的只剩本地凑单与 dev：
            // 它们没有持久决定可等，GatherPipeline 把成功应答当作「房间已不在」去解冻玩家，所以照旧回滚
            log.info("DestroyBattle ignored: room still exists and only a match decision can end it battle_id={} reason={}",
                    Long.toUnsignedString(room.battleId), request.getReason());
            return;
        }
        // 补偿 / 回滚：不结算、不发结果事件、不通知 scene（已 FIGHTING 的玩家冻结到期限，由 scene reaper 解除，Q5）
        room.cancelTimers();
        notifySpectateEndAndClose(room, eSpectateEndReason.SPECTATE_END_BATTLE_ABORTED, eBattleOutcome.BATTLE_OUTCOME_ONGOING,
                Disconnect.BATTLE_CLOSED);
        // 参战者没有终局包可等：只看到 FIN（O6）
        closeDirectConnections(room, Disconnect.BATTLE_CLOSED);
        eraseRoom(room, RoomEnd.DESTROYED);
        log.info("DestroyBattle 完成 battle_id={} reason={}", Long.toUnsignedString(room.battleId), request.getReason());
    }

    @Override
    public void abortAll(String reason) {
        scheduler.assertInLoop();
        if(shutdown!=null&&!shutdown.isDone())finishShutdown();
        if (rooms.isEmpty()) {
            return;
        }
        log.info("作废全部战斗房间 rooms={} reason={}", rooms.size(), reason);
        // 先拷 id 再逐个删：每间都经唯一删除口，各触发一次 onRemoved
        for (long battleId : rooms.ids()) {
            BattleRoom room = rooms.find(battleId);
            if (room == null) {
                continue;
            }
            room.cancelTimers();
            if(room.pendingCompletion==null)
                notifySpectateEndAndClose(room, eSpectateEndReason.SPECTATE_END_SOURCE_LOST, eBattleOutcome.BATTLE_OUTCOME_ONGOING,
                        Disconnect.SHUTDOWN);
            closeDirectConnections(room, Disconnect.SHUTDOWN);
            eraseRoom(room, RoomEnd.ABORTED);
        }
    }

    @Override
    public CompletableFuture<ShutdownReport> beginShutdown(String reason,java.time.Duration budget){
        scheduler.assertInLoop();
        if(budget.isNegative())throw new IllegalArgumentException("停服预算不得为负");
        if(shutdown!=null)return shutdown;
        if (pveLlmDirector != null) {
            pveLlmDirector.stop();
        }
        shutdown=new CompletableFuture<>();
        log.info("停服补交原SQL终局 rooms={} reason={} budget={}",rooms.size(),reason,budget);
        // 先停止普通回合和直连；还在打的房间（无待提交终局）发 166 SOURCE_LOST（不发 ABORTED，作废只由 match 持久 ABORT 宣布）；
        // v1 待确认原件保留在房间内并维持中继心跳到拆除前，不能借停服把未知改成作废（§15.10）。
        for(long battleId:rooms.ids()){
            var room=rooms.find(battleId);if(room==null)continue;
            room.cancelTimers();
            if(room.pendingCompletion==null)notifySpectateEndAndClose(room,eSpectateEndReason.SPECTATE_END_SOURCE_LOST,
                    eBattleOutcome.BATTLE_OUTCOME_ONGOING,Disconnect.SHUTDOWN);
            closeDirectConnections(room,Disconnect.SHUTDOWN);
            if(room.pendingCompletion!=null&&room.originalCreate.getOutcomeProtocolVersion()==1){
                if(!budget.isZero()&&!room.pendingCompletion.stuck)attemptResultCommit(room,room.pendingCompletion);
            }else{
                eraseRoom(room,RoomEnd.ABORTED);
            }
        }
        if(budget.isZero()||outcomesFlushed())finishShutdown();
        else shutdownTimeout=scheduler.after(budget.toMillis(),this::finishShutdown);
        return shutdown;
    }

    /** 停机不等滞留的房间（C++ {@code NeedsShutdownOutcomeFlush}）：它们照样列进停机报告，由 match 裁决。 */
    private boolean outcomesFlushed() {
        return rooms.sum(room -> room.pendingCompletion != null && !room.pendingCompletion.stuck
                && room.originalCreate.getOutcomeProtocolVersion() == 1 ? 1 : 0) == 0;
    }

    private List<UnconfirmedOutcome> pendingSqlOutcomes(){
        List<UnconfirmedOutcome> pending=new ArrayList<>();
        for(long battleId:rooms.ids()){
            var room=rooms.find(battleId);
            if(room!=null&&room.pendingCompletion!=null&&room.originalCreate.getOutcomeProtocolVersion()==1){
                var p=room.pendingCompletion;
                pending.add(new UnconfirmedOutcome(battleId,room.originalCreate.getPlacementOperationId(),
                        room.originalCreate.getTargetInstanceId(),p.failures,p.inFlight));
            }
        }
        return pending;
    }

    private void finishShutdown(){
        if(shutdown==null||shutdown.isDone())return;
        outcomeCommitsStopped=true;shutdownTimeout.cancel();
        var pending=pendingSqlOutcomes();
        for(var original:pending){
            var room=rooms.find(original.battleId());room.cancelTimers();room.cancelSpectateKeepalive();
            log.error("停服终局仍未知 battle_id={} operation_id={} target_instance={} failures={} in_flight={}，保留SQL权威裁决，不宣布作废",
                    Long.toUnsignedString(original.battleId()),original.operationId(),original.instanceId(),original.failures(),original.inFlight());
        }
        shutdown.complete(new ShutdownReport(pending));
    }

    @Override
    public IssueBattleTicketResponse issueBattleTicket(IssueBattleTicketRequest request) {
        scheduler.assertInLoop();
        IssueBattleTicketResponse.Builder response = IssueBattleTicketResponse.newBuilder();
        if(shutdown!=null)return response.setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();
        long playerId = request.getPlayerId();
        if(!request.getTargetInstanceId().isEmpty()&&!deps.identity().instanceId().equals(request.getTargetInstanceId()))return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
        if (playerId == 0) {
            // 0 只可能是 match 漏填：参数错误，不是 1012
            log.warn("IssueBattleTicket 请求缺少 player_id battle_id={}", Long.toUnsignedString(request.getBattleId()));
            return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
        }
        BattleRoom room = rooms.find(request.getBattleId());
        if (room == null) {
            log.debug("IssueBattleTicket 房间不存在 battle_id={} player_id={}", Long.toUnsignedString(request.getBattleId()),
                    Long.toUnsignedString(playerId));
            return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
        }
        eBattleTicketRole role;
        if (room.isParticipant(playerId)) {
            if(!request.getSpectatorOperationId().isEmpty())return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
            role = eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT;
        } else if (room.isObserver(playerId)) {
            if(!deps.identity().instanceId().equals(request.getTargetInstanceId())||request.getSpectatorOperationId().isEmpty()
                    ||!request.getSpectatorOperationId().equals(room.observerOperations.get(playerId)))return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
            role = eBattleTicketRole.BATTLE_TICKET_ROLE_OBSERVER;
        } else {
            log.warn("IssueBattleTicket 玩家不在此战斗 battle_id={} player_id={}", Long.toUnsignedString(room.battleId),
                    Long.toUnsignedString(playerId));
            return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
        }
        Optional<BattleAssignedS2C> assigned = issuer.issue(room.battleId, playerId, room.ticketExpireAtMs(playerId),
                role, TicketPath.REISSUE, request.getSpectatorOperationId());
        if (assigned.isEmpty()) {
            return response.setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();
        }
        log.info("IssueBattleTicket 补签成功 battle_id={} player_id={} role={}", Long.toUnsignedString(room.battleId),
                Long.toUnsignedString(playerId), role);
        return response.setAssignment(assigned.get()).build();
    }

    @Override
    public AddObserverResponse addObserver(AddObserverRequest request) {
        scheduler.assertInLoop();
        AddObserverResponse.Builder response = AddObserverResponse.newBuilder();
        if(shutdown!=null)return response.setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();
        long battleId = request.getBattleId();
        long observerId = request.getObserverPlayerId();
        try{
            if(!observerOperations.begin(request)){
                // 同 op、同请求的重放回首次拒绝码；不是被拒而是被 Remove / 回收封闭的没有记录，按暂不可用
                int first=observerOperations.firstRejection(request.getSpectatorOperationId());
                return response.setErrorMessage(tip(first!=0?first:SERVICE_UNAVAILABLE)).build();
            }
        }catch(ObserverOperationLedger.Full full){return response.setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();}
        catch(IllegalArgumentException invalid){return response.setErrorMessage(tip(INVALID_PARAMETER)).build();}
        BattleRoom room = rooms.find(battleId);
        if (room == null) {
            // 1004 是 match 懒剔除观战索引的信号，不能换 tip
            log.info("AddObserver 房间不存在 battle_id={} observer={}", Long.toUnsignedString(battleId), Long.toUnsignedString(observerId));
            return rejectAdd(request, ENTITY_IS_NULL);
        }
        if (observerId == 0 || request.getRouting().getGateInstanceId().isEmpty()) {
            log.error("AddObserver 参数非法 battle_id={} observer={} gate_instance_id={}", Long.toUnsignedString(battleId),
                    Long.toUnsignedString(observerId), request.getRouting().getGateInstanceId());
            return rejectAdd(request, INVALID_PARAMETER);
        }
        // 单槽互斥：参战者不能观战自己这局
        if (room.isParticipant(observerId)) {
            log.warn("AddObserver 观众是参战者 battle_id={} observer={}", Long.toUnsignedString(battleId), Long.toUnsignedString(observerId));
            return rejectAdd(request, INVALID_PARAMETER);
        }

        BattleRouting existing = room.routingByObserver.get(observerId);
        if (existing != null) {
            if(!request.getSpectatorOperationId().equals(room.observerOperations.get(observerId))){
                return rejectAdd(request, SERVICE_UNAVAILABLE);
            }
            return addExistingObserver(room, observerId, existing, request, response);
        }

        // 可见性第二道闸（mmorpg battle-spectate-tiered-fanout.md §10 第 6 条）：排在幂等之后、席位判定之前。可见性随建房原件冻结，
        // 非公开局一律拒绝，回参数错误——不能回 1004，那是 match 懒剔除可观战索引的信号。拒绝即终态：墓碑保留，同 op 迟到的 Add 也翻不成准入
        if (!room.spectatePublic()) {
            log.warn("AddObserver 房间不公开观战 battle_id={} observer={}", Long.toUnsignedString(battleId), Long.toUnsignedString(observerId));
            return rejectAdd(request, INVALID_PARAMETER);
        }

        // 满员判定排在幂等之后（room.cpp:865-871）。拒绝即终态：墓碑保留，同 op 迟到的 Add 不能在有空位之后翻成准入
        if (room.routingByObserver.size() >= RoomConstants.MAX_OBSERVERS_PER_ROOM) {
            log.info("AddObserver 观众已满 battle_id={} observer={} cap={}", Long.toUnsignedString(battleId),
                    Long.toUnsignedString(observerId), RoomConstants.MAX_OBSERVERS_PER_ROOM);
            return rejectAdd(request, SPECTATE_FULL);
        }
        // 观众席节点配额（§10 第 4 条）：观众直连与参战者共用连接上限，全节点已登记的观众席（含待建直连、宽限中的）到配额就不再收，
        // 与房间满员同码——语义都是「直连席已满」。AddObserver 不是热路径，按房间求和（KISS，不另维护计数器）
        long seats = rooms.sum(r -> r.routingByObserver.size());
        if (seats >= deps.observerSeatQuota()) {
            log.info("AddObserver 节点观众席已满 battle_id={} observer={} seats={} quota={}", Long.toUnsignedString(battleId),
                    Long.toUnsignedString(observerId), seats, deps.observerSeatQuota());
            return rejectAdd(request, SPECTATE_FULL);
        }
        // 未成年人观众防沉迷截止时刻先于预签落到房间（不沿用旧值；签票失败立即回滚，不留脏项）
        room.minorPlayLimits.remove(observerId);
        if (request.getMinorPlayDeadlineMs() != 0L) {
            room.minorPlayLimits.put(observerId, new BattleRoom.MinorPlayLimit(request.getMinorPlayDeadlineMs()));
        }
        // fail-closed：登记之前签票，签不出不登记
        Optional<BattleAssignedS2C> assigned = issuer.issue(battleId, observerId, room.ticketExpireAtMs(observerId),
                eBattleTicketRole.BATTLE_TICKET_ROLE_OBSERVER, TicketPath.OBSERVER, request.getSpectatorOperationId());
        if (assigned.isEmpty()) {
            room.minorPlayLimits.remove(observerId);
            return rejectAdd(request, SERVICE_UNAVAILABLE);
        }
        observerOperations.activate(request.getSpectatorOperationId());
        room.observerOperations.put(observerId,request.getSpectatorOperationId());
        room.routingByObserver.put(observerId, request.getRouting());
        room.observerNames.put(observerId, request.getObserverName());
        // 登记即起算宽限：到期仍没建起直连就回收座位（幂等重试与补签票都不延长它）
        armObserverGrace(room, observerId, RoomConstants.OBSERVER_ATTACH_GRACE_MS, ObserverReclaim.ATTACH_TIMEOUT);
        if (request.getMinorPlayDeadlineMs() != 0L) {
            armMinorPlayDeadlineTimer(room);
        }
        // 只推落点分配；观战首帧随直连握手下发（此刻观众一定还没有直连）
        pushAssignment(room, observerId, assigned.get());
        log.info("AddObserver 成功 battle_id={} observer={} name={} observers={}", Long.toUnsignedString(battleId),
                Long.toUnsignedString(observerId), request.getObserverName(), room.routingByObserver.size());
        return response.build();
    }

    /** AddObserver 的拒绝出口：写墓碑（同 op 迟到的 Add 不能翻成准入）并记下首次拒绝码（同 op、同请求的重放回同一结论）。 */
    private AddObserverResponse rejectAdd(AddObserverRequest request, int tipId) {
        observerOperations.reject(request.getSpectatorOperationId(), tipId);
        return AddObserverResponse.newBuilder().setErrorMessage(tip(tipId)).build();
    }

    /** AddObserver 的幂等路径（{@code room.cpp:812-860}）：先重签（签不出就摘除 + 关直连 + 1003），再按会话是否变化分别处理。 */
    private AddObserverResponse addExistingObserver(BattleRoom room, long observerId, BattleRouting existing, AddObserverRequest request,
                                                    AddObserverResponse.Builder response) {
        BattleRouting routing = request.getRouting();
        boolean sameSession = existing.getSessionId() == routing.getSessionId()
                && existing.getGateNodeId() == routing.getGateNodeId()
                && existing.getGateInstanceId().equals(routing.getGateInstanceId());
        if(!sameSession||!existing.equals(routing))return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
        Optional<BattleAssignedS2C> assigned = issuer.issue(room.battleId, observerId, room.ticketExpireAtMs(observerId),
                eBattleTicketRole.BATTLE_TICKET_ROLE_OBSERVER, TicketPath.OBSERVER, request.getSpectatorOperationId());
        if (assigned.isEmpty()) {
            // match 收到任何错误都会删观战标记：房间侧必须同步摘除并关直连
            cancelObserverOperation(room,observerId);
            room.routingByObserver.remove(observerId);
            room.observerNames.remove(observerId);
            room.minorPlayLimits.remove(observerId);
            closeDirectOf(room, observerId, Disconnect.BATTLE_CLOSED);
            log.error("AddObserver 幂等路径签票失败，摘除观众 battle_id={} observer={} same_session={}", Long.toUnsignedString(room.battleId),
                    Long.toUnsignedString(observerId), sameSession);
            return response.setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();
        }
        // 同一原操作重试：路由和名字不可改变；重推落点并给活直连补快照。
        log.info("AddObserver 幂等命中，重推落点分配 battle_id={} observer={}", Long.toUnsignedString(room.battleId),
                Long.toUnsignedString(observerId));
        pushAssignment(room, observerId, assigned.get());
        pushSpectateState(room, observerId);
        return response.build();
    }

    @Override
    public RemoveObserverResponse removeObserver(RemoveObserverRequest request) {
        scheduler.assertInLoop();
        try{observerOperations.cancel(request);}
        catch(IllegalArgumentException|ObserverOperationLedger.Full rejected){return RemoveObserverResponse.getDefaultInstance();}
        BattleRoom room = rooms.find(request.getBattleId());
        long observerId = request.getObserverPlayerId();
        var proof=RemoveObserverResponse.newBuilder().setCancelled(true).setSpectatorOperationId(request.getSpectatorOperationId()).setTargetInstanceId(observerOperations.instance()).build();
        if (room == null || !room.isObserver(observerId)||!request.getSpectatorOperationId().equals(room.observerOperations.get(observerId))) {
            observerOperations.detached(request.getSpectatorOperationId());return proof;
        }
        cancelObserverOperation(room,observerId);
        // 被动清退：先告知原因再关直连（没有直连时丢弃，战斗帧不回落）
        SpectateEndS2C end = SpectateEndS2C.newBuilder()
                .setBattleId(room.battleId)
                .setOutcome(eBattleOutcome.BATTLE_OUTCOME_ONGOING)
                .setReason(eSpectateEndReason.SPECTATE_END_REMOVED)
                .build();
        outbound.pushBattleFrame(room.battleId, observerId, room.directOf(observerId), Notify.SPECTATE_END,
                outbound.frame(Notify.SPECTATE_END, end));
        room.routingByObserver.remove(observerId);
        room.observerNames.remove(observerId);
        room.minorPlayLimits.remove(observerId);
        closeDirectOf(room, observerId, Disconnect.BATTLE_CLOSED);
        log.info("RemoveObserver 完成 battle_id={} observer={} reason={}", Long.toUnsignedString(room.battleId),
                Long.toUnsignedString(observerId), request.getReason());
        return proof;
    }

    // ===================================================================================== 观战中继（Java 版中继档与广播档合成一个开关）

    @Override
    public com.game.proto.AttachRelayGateResponse attachRelayGate(com.game.proto.AttachRelayGateRequest request) {
        scheduler.assertInLoop();
        var response = com.game.proto.AttachRelayGateResponse.newBuilder();
        int rejected = relayRejection(request.getTargetInstanceId(), request.getBattleId());
        if (rejected != 0) {
            return response.setErrorMessage(tip(rejected)).build();
        }
        BattleRoom room = rooms.find(request.getBattleId());
        enableSpectateRelay(room);
        return response.setBattleInstanceId(deps.identity().instanceId()).setDeadlineMs(room.deadlineMs).build();
    }

    @Override
    public com.game.proto.PromoteSpectateBroadcastResponse promoteSpectateBroadcast(com.game.proto.PromoteSpectateBroadcastRequest request) {
        scheduler.assertInLoop();
        var response = com.game.proto.PromoteSpectateBroadcastResponse.newBuilder();
        int rejected = relayRejection(request.getTargetInstanceId(), request.getBattleId());
        if (rejected != 0) {
            return response.setErrorMessage(tip(rejected)).build();
        }
        BattleRoom room = rooms.find(request.getBattleId());
        enableSpectateRelay(room);
        return response.setBattleInstanceId(deps.identity().instanceId()).setDeadlineMs(room.deadlineMs).build();
    }

    /** 中继开关的校验（§15.4）：0 = 通过，否则是要回的 tip。1004 仍是 match 懒剔除的信号，所以「不是公开局」不能借用它。 */
    private int relayRejection(String targetInstance, long battleId) {
        if (shutdown != null) {
            return SERVICE_UNAVAILABLE;
        }
        if (!deps.identity().instanceId().equals(targetInstance)) {
            return INVALID_PARAMETER;
        }
        BattleRoom room = rooms.find(battleId);
        if (room == null) {
            return ENTITY_IS_NULL;
        }
        return room.spectatePublic() ? 0 : INVALID_PARAMETER;
    }

    /** 幂等：已打开什么也不做。第一次打开发布一帧 STATE（161，{@code observer_count = 0}：大厅档的人数未知），gate 的首个订阅者从最新帧键读到它。 */
    private void enableSpectateRelay(BattleRoom room) {
        if (room.spectateRelayEnabled) {
            return;
        }
        room.spectateRelayEnabled = true;
        ViewerState view = observerView(room, fullState(room));
        publishSpectateFrame(room, com.game.proto.contracts.kafka.eSpectateFrameKind.SPECTATE_FRAME_STATE, view.state().getRoundIndex(),
                outbound.frame(Notify.SPECTATE_STATE, view.toSpectateState(0)));
        log.info("观战中继已打开 battle_id={} round={}", Long.toUnsignedString(room.battleId), view.state().getRoundIndex());
    }

    /**
     * 发布一帧观众帧：{@code client_frame} 是与直连同一份的客户端 {@code MessageContent}，gate 只加自己的帧头。
     *
     * <p>按场串行（{@link BattleRoom#spectateTail}）：上一帧有结局（失败也算）才发这一帧，所以同一场的帧到达 gate 的顺序就是这里的调用顺序。逻辑线程不等：上一帧还没结局时，
     * 这一帧在它的 Redisson 回调线程上发出。回调链只捕获帧与端口、不捕获房间，房间收尾之后还没发完的帧（含 END）照常发完。
     * Redis 故障时积压有上界：单帧的结局最长约 2 × {@code worstCaseCommandMillis}（8.4 s），整场不超过期限，积压的帧数不超过这一场的回合数。
     */
    private void publishSpectateFrame(BattleRoom room, com.game.proto.contracts.kafka.eSpectateFrameKind kind, int round, MessageContent frame) {
        room.lastSpectateRound = round;
        if (kind == com.game.proto.contracts.kafka.eSpectateFrameKind.SPECTATE_FRAME_END) {
            room.cancelSpectateKeepalive();
        } else {
            armSpectateKeepalive(room);
        }
        com.game.proto.contracts.kafka.SpectateFrameEvent event = com.game.proto.contracts.kafka.SpectateFrameEvent.newBuilder()
                .setBattleId(room.battleId)
                .setBattleInstanceId(deps.identity().instanceId())
                .setRoundIndex(round)
                .setKind(kind)
                .setClientFrame(frame.toByteString())
                .setDeadlineMs(room.deadlineMs)
                .build();
        com.game.battle.port.SpectateFrameSink frames = deps.spectateFrames();
        room.spectateTail = room.spectateTail.<Void>handle((ignored, previousFailure) -> null)
                .thenCompose(ignored -> publishQuietly(frames, event));
    }

    /** 观战中继通道心跳（§15.10）：距上一帧满 10 s 补一帧冻结 STATE，直到 END / 过期限 + 60 s / 拆除。 */
    private void armSpectateKeepalive(BattleRoom room) {
        room.cancelSpectateKeepalive();
        if (!room.spectateRelayEnabled || room.closed || outcomeCommitsStopped) {
            return;
        }
        try {
            room.spectateKeepaliveTimer = scheduler.after(RoomConstants.SPECTATE_CHANNEL_KEEPALIVE_MS, () -> onSpectateKeepalive(room));
        } catch (RejectedExecutionException closed) {
            log.debug("逻辑线程已关闭，观战心跳计时器未挂 battle_id={}", Long.toUnsignedString(room.battleId));
        }
    }

    private void onSpectateKeepalive(BattleRoom room) {
        if (!isCurrent(room) || !room.spectateRelayEnabled || outcomeCommitsStopped) {
            return;
        }
        if (room.deadlineMs > 0 && clock.epochMillis() >= room.deadlineMs + RoomConstants.SPECTATE_KEEPALIVE_DEADLINE_GRACE_MS) {
            room.cancelSpectateKeepalive();
            return;
        }
        ViewerState view = observerView(room, fullState(room));
        publishSpectateFrame(room, com.game.proto.contracts.kafka.eSpectateFrameKind.SPECTATE_FRAME_STATE, view.state().getRoundIndex(),
                outbound.frame(Notify.SPECTATE_STATE, view.toSpectateState(0)));
    }

    /** 端口约定不抛，这里再兜一层：外部缺陷不能打断回合推进，也不能断了这一场后面的帧。 */
    private static java.util.concurrent.CompletionStage<Void> publishQuietly(com.game.battle.port.SpectateFrameSink frames,
                                                                             com.game.proto.contracts.kafka.SpectateFrameEvent event) {
        try {
            return frames.publish(event);
        } catch (RuntimeException e) {
            log.error("观战中继端口抛出异常（已吞掉，下一帧自愈） battle_id={} kind={}", Long.toUnsignedString(event.getBattleId()), event.getKind(), e);
            return CompletableFuture.completedFuture(null);
        }
    }

    /** 观众摘除的唯一收口（Remove / StopWatch / 幂等签票失败 / 宽限回收 / 房间收尾全经这里）：先撤宽限计时器，再写墓碑。 */
    private void cancelObserverOperation(BattleRoom room,long player){
        cancelObserverGrace(room,player);
        String operation=room.observerOperations.get(player);
        if(operation==null||!observerOperations.cancelKnown(operation))throw new IllegalStateException("房内观众缺少原操作，拒绝无证明清退");
        // 墓碑先写，随后才摘槽；已过截止仍能清理当前同操作。
        room.observerOperations.remove(player);observerOperations.detached(operation);
    }

    // ===================================================================================== 观众席宽限（登记后未建直连 / 断线未重连）

    /**
     * 给观众挂一只宽限计时器（先撤旧的）：到期时仍是同一间房、同一个原操作、且仍没有直连，就回收这个座位。
     * 回调只捕获房间对象与原操作号，执行时按 N14 比对身份；撤销只在逻辑线程上做，撤销后保证不再执行。
     */
    private void armObserverGrace(BattleRoom room, long observerId, long graceMs, ObserverReclaim reason) {
        cancelObserverGrace(room, observerId);
        String operation = room.observerOperations.get(observerId);
        if (operation == null) {
            return; // 名单里的观众必有原操作；没有就不挂（摘除路径会抛错暴露）
        }
        try {
            room.observerGrace.put(observerId, scheduler.after(graceMs, () -> onObserverGraceExpired(room, observerId, operation, reason)));
        } catch (RejectedExecutionException closed) {
            // 逻辑线程已关闭：房间随停机整批作废，不再需要回收
            log.warn("逻辑线程已关闭，观众宽限计时器未挂 battle_id={} observer={} reason={}", Long.toUnsignedString(room.battleId),
                    Long.toUnsignedString(observerId), reason);
        }
    }

    private void cancelObserverGrace(BattleRoom room, long observerId) {
        Cancellable grace = room.observerGrace.remove(observerId);
        if (grace != null) {
            grace.cancel();
        }
    }

    private void onObserverGraceExpired(BattleRoom room, long observerId, String operation, ObserverReclaim reason) {
        // 房间已换对象或进入收尾、观众已换成新操作、或宽限内已建起直连：都不回收
        if (!isCurrent(room) || !operation.equals(room.observerOperations.get(observerId)) || room.directOf(observerId) != null) {
            return;
        }
        // 复用 StopWatch 的摘除顺序：墓碑先写 → 摘名单 → 关直连（此刻本就没有）。不推 166：没有直连，战斗帧也不经 gate 回落
        cancelObserverOperation(room, observerId);
        room.routingByObserver.remove(observerId);
        room.observerNames.remove(observerId);
        room.minorPlayLimits.remove(observerId);
        closeDirectOf(room, observerId, Disconnect.BATTLE_CLOSED);
        metrics.observerReclaimed(reason);
        log.info("观众宽限到期，回收座位 battle_id={} observer={} reason={} observers={}", Long.toUnsignedString(room.battleId),
                Long.toUnsignedString(observerId), reason, room.routingByObserver.size());
    }

    // ===================================================================================== 直连面

    @Override public boolean currentDirect(com.game.proto.BattleTicketPayload payload,DirectLink link){
        scheduler.assertInLoop();
        if(shutdown!=null||payload==null||link==null||!deps.identity().instanceId().equals(payload.getBattleInstanceId()))return false;
        var room=rooms.find(payload.getBattleId());
        if(room==null||room.directByPlayer.get(payload.getPlayerId())!=link)return false;
        return switch(payload.getRole()){
            case BATTLE_TICKET_ROLE_OBSERVER -> room.isObserver(payload.getPlayerId())&&!payload.getSpectatorOperationId().isEmpty()
                    &&payload.getSpectatorOperationId().equals(room.observerOperations.get(payload.getPlayerId()));
            case BATTLE_TICKET_ROLE_PARTICIPANT -> room.routingByPlayer.containsKey(payload.getPlayerId())&&payload.getSpectatorOperationId().isEmpty();
            default -> false;
        };
    }

    @Override
    public OptionalInt attachDirect(long battleId, long playerId, eBattleTicketRole role, DirectLink link) {
        scheduler.assertInLoop();
        if(role==eBattleTicketRole.BATTLE_TICKET_ROLE_OBSERVER)return OptionalInt.empty();
        return attachDirectChecked(battleId,playerId,role,link);
    }
    @Override public OptionalInt attachDirect(com.game.proto.BattleTicketPayload payload,DirectLink link){
        scheduler.assertInLoop();
        if(!deps.identity().instanceId().equals(payload.getBattleInstanceId()))return OptionalInt.empty();
        if(payload.getRole()==eBattleTicketRole.BATTLE_TICKET_ROLE_OBSERVER){
            var room=rooms.find(payload.getBattleId());
            if(room==null||payload.getSpectatorOperationId().isEmpty()||!payload.getSpectatorOperationId().equals(room.observerOperations.get(payload.getPlayerId())))return OptionalInt.empty();
        }else if(!payload.getSpectatorOperationId().isEmpty())return OptionalInt.empty();
        return attachDirectChecked(payload.getBattleId(),payload.getPlayerId(),payload.getRole(),link);
    }
    private OptionalInt attachDirectChecked(long battleId,long playerId,eBattleTicketRole role,DirectLink link){
        scheduler.assertInLoop();
        if(shutdown!=null)return OptionalInt.empty();
        BattleRoom room = rooms.find(battleId);
        if (room == null || link == null) {
            return OptionalInt.empty();
        }
        // 按票上的角色核对名单：参战票只认参战名单，观众票只认观众名单（票不能换角色用）
        BattleRouting routing = switch (role) {
            case BATTLE_TICKET_ROLE_PARTICIPANT -> room.routingByPlayer.get(playerId);
            case BATTLE_TICKET_ROLE_OBSERVER -> room.routingByObserver.get(playerId);
            default -> null;
        };
        if (routing == null) {
            log.warn("battle 直连挂接被拒：玩家不在名单 battle_id={} player_id={} role={}", Long.toUnsignedString(battleId),
                    Long.toUnsignedString(playerId), role);
            return OptionalInt.empty();
        }
        // 未成年人防沉迷到点后本场永不再接受直连握手（ended 单调置位，抗墙钟回拨）
        BattleRoom.MinorPlayLimit minorLimit = room.minorPlayLimits.get(playerId);
        if (minorLimit != null && (minorLimit.ended || BattleMinorPlayDeadline.reached(minorLimit.deadlineMs, clock.epochMillis()))) {
            minorLimit.ended = true;
            log.info("battle 直连挂接被拒：未成年人防沉迷已到点 battle_id={} player_id={} role={} play_deadline_ms={}",
                    Long.toUnsignedString(battleId), Long.toUnsignedString(playerId), role,
                    Long.toUnsignedString(minorLimit.deadlineMs));
            return OptionalInt.empty();
        }
        // 先放新的再关旧的（R7）：旧连接迟到的断开回调按引用比较，不会误摘新连接
        DirectLink old = room.directByPlayer.put(playerId, link);
        if (old != null && old != link) {
            log.info("battle 直连重连，替换旧连接 battle_id={} player_id={} old_peer={} new_peer={}", Long.toUnsignedString(battleId),
                    Long.toUnsignedString(playerId), old.peer(), link.peer());
            old.closeNow(Disconnect.REPLACED);
        }
        if (role == eBattleTicketRole.BATTLE_TICKET_ROLE_OBSERVER) {
            // 观众已建起直连：撤掉登记 / 断线宽限
            cancelObserverGrace(room, playerId);
        } else if (role == eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT) {
            room.engine.markPlayerEntered(playerId);
        }
        return OptionalInt.of(routing.getSessionId());
    }

    @Override
    public void onDirectVerified(long battleId, long playerId, eBattleTicketRole role) {
        scheduler.assertInLoop();
        // 参战者由客户端自己发 140 补拉，这里不推
        if (role != eBattleTicketRole.BATTLE_TICKET_ROLE_OBSERVER) {
            return;
        }
        BattleRoom room = rooms.find(battleId);
        if (room == null || !room.isObserver(playerId)) {
            return;
        }
        // 观战首帧只随直连下发（握手应答之后，O2）
        pushSpectateState(room, playerId);
    }

    @Override
    public void detachDirect(long battleId, long playerId, DirectLink link) {
        scheduler.assertInLoop();
        BattleRoom room = rooms.find(battleId);
        if (room == null) {
            return;
        }
        // 只摘「仍指向自己」的槽（引用相等）
        if (link != null && room.directByPlayer.get(playerId) == link) {
            room.directByPlayer.remove(playerId);
            if (room.isObserver(playerId)) {
                // 观众断线：宽限内重连照常观战，到期仍未重连就回收座位
                armObserverGrace(room, playerId, RoomConstants.OBSERVER_RECONNECT_GRACE_MS, ObserverReclaim.RECONNECT_TIMEOUT);
            } else if (room.isParticipant(playerId)) {
                hostDisconnectedPlayer(room, playerId);
            }
        }
    }

    /** 参战者直连断开且挂机月卡未到期时转为自动。不替他保存自动指令：那是玩家自己点「自动」时才做的选择。 */
    private void hostDisconnectedPlayer(BattleRoom room, long playerId) {
        Long untilMs = room.afkHostingUntilMs.get(playerId);
        if (untilMs == null || Long.compareUnsigned(clock.epochMillis(), untilMs) >= 0
                || room.pendingCompletion != null) {
            return;
        }
        // 已阵亡 / 已逃 / 变阵期 / 已是托管：引擎内自有判定，置不上就跳过
        if (room.engine.setActorAuto(playerId, true) != SUCCESS) {
            return;
        }
        log.info("Battle player disconnected with an active AFK pass; switched to auto battle_id={} player_id={}",
                Long.toUnsignedString(room.battleId), Long.toUnsignedString(playerId));
        scheduleNextRound(room);
    }

    @Override
    public SubmitBattleActionResponse submit(long playerId, SubmitBattleActionRequest request) {
        scheduler.assertInLoop();
        SubmitBattleActionResponse.Builder response = SubmitBattleActionResponse.newBuilder();
        if (playerId == 0) {
            return response.setErrorMessage(tip(PLAYER_NOT_FOUND_IN_SESSION)).build();
        }
        BattleRoom room = rooms.find(request.getBattleId());
        if (room == null) {
            // 常见竞态：战斗刚结束，行动包晚到
            log.debug("SubmitBattleAction 房间不存在 battle_id={} player_id={}", Long.toUnsignedString(request.getBattleId()),
                    Long.toUnsignedString(playerId));
            return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
        }
        // 防串房：观众也算不是参战者
        if (!room.isParticipant(playerId)) {
            log.warn("SubmitBattleAction 玩家不在此战斗 battle_id={} player_id={}", Long.toUnsignedString(room.battleId),
                    Long.toUnsignedString(playerId));
            return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
        }
        if(room.pendingCompletion!=null)return response.setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();
        long actorId = request.getActorId() == 0 ? playerId : request.getActorId();
        int round = request.getRoundIndex();
        if ((round != 0 && round != room.engine.currentRoundIndex()) || (round == 0 && actorId != playerId))
            return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
        int validation = room.engine.validateOwnedAction(playerId, actorId, request.getAction());
        if (validation != SUCCESS) {
            if (validation == 0) {
                // 0 不是任何 tip，写进去客户端会读成成功却没落账
                log.error("SubmitBattleAction 校验返回 0（引擎契约破坏） battle_id={} player_id={}", Long.toUnsignedString(room.battleId),
                        Long.toUnsignedString(playerId));
            }
            return response.setErrorMessage(tip(validation != 0 ? validation : INVALID_PARAMETER)).build();
        }
        // 上一回合还在演就交来的指令照收；指令齐了也要等到收集阶段开始才开打，不切断别人正在看的动画
        if (room.engine.submitOwnedAction(playerId, actorId, request.getAction())) {
            scheduleNextRound(room);
        }
        return response.build();
    }

    @Override
    public BattleStateS2C getState(long playerId, GetBattleStateRequest request) {
        scheduler.assertInLoop();
        BattleRoom room = rooms.find(request.getBattleId());
        boolean member = room != null && playerId != 0 && (room.isParticipant(playerId) || room.isObserver(playerId));
        if (!member) {
            // 回默认状态（battle_id = 0，0 字节），不回错误码：客户端据此丢掉本地战斗界面
            return BattleStateS2C.getDefaultInstance();
        }
        if (room.isParticipant(playerId)) {
            room.engine.markPlayerEntered(playerId);
        }
        BattleStateS2C full = fullState(room);
        ViewerState view = room.isParticipant(playerId) ? participantView(room, full, playerId) : observerView(room, full);
        return view.state();
    }

    @Override
    public SetAutoBattleResponse setAuto(long playerId, SetAutoBattleRequest request) {
        scheduler.assertInLoop();
        SetAutoBattleResponse.Builder response = SetAutoBattleResponse.newBuilder();
        if (playerId == 0) {
            return response.setErrorMessage(tip(PLAYER_NOT_FOUND_IN_SESSION)).build();
        }
        BattleRoom room = rooms.find(request.getBattleId());
        if (room == null) {
            return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
        }
        // 观众不能切自动
        if (!room.isParticipant(playerId)) {
            log.warn("SetAutoBattle 玩家不在此战斗 battle_id={} player_id={}", Long.toUnsignedString(room.battleId),
                    Long.toUnsignedString(playerId));
            return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
        }
        if(room.pendingCompletion!=null)return response.setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();
        int result = room.engine.setActorAuto(playerId, request.getEnabled());
        if (result != SUCCESS) {
            // 成功码是 1000（与基线一致）；0 不是 tip，兜底成 1005
            return response.setErrorMessage(tip(result != 0 ? result : INVALID_PARAMETER)).build();
        }
        if (request.getEnabled()) {
            room.engine.saveAutoCommands(playerId, request.getCarriedCommandsList());
        }
        // 开关自动只影响「指令齐了没有」，三个时刻不变，反复开关拖不了时间
        scheduleNextRound(room);
        return response.setActionWindowStartMs(room.actionWindowStartMs)
                .setActionDeadlineMs(room.actionDeadlineMs)
                .addAllAutoCommands(room.engine.autoCommands(playerId))
                .build();
    }

    @Override
    public StopWatchBattleResponse stopWatch(long playerId, StopWatchBattleRequest request) {
        scheduler.assertInLoop();
        StopWatchBattleResponse.Builder response = StopWatchBattleResponse.newBuilder();
        if (playerId == 0) {
            return response.setErrorMessage(tip(PLAYER_NOT_FOUND_IN_SESSION)).build();
        }
        BattleRoom room = rooms.find(request.getBattleId());
        // 幂等：房间不在、不是观众都回成功
        if (room == null || !room.isObserver(playerId)) {
            return response.build();
        }
        cancelObserverOperation(room,playerId);
        // 主动退出不推 166；应答由直连面在本方法返回后写出，之后才 FIN（O8）
        room.routingByObserver.remove(playerId);
        room.observerNames.remove(playerId);
        room.minorPlayLimits.remove(playerId);
        closeDirectOf(room, playerId, Disconnect.BATTLE_CLOSED);
        log.info("StopWatchBattle 完成 battle_id={} observer={}", Long.toUnsignedString(room.battleId), Long.toUnsignedString(playerId));
        return response.build();
    }

    @Override
    public SurrenderBattleResponse surrender(long playerId, SurrenderBattleRequest request) {
        scheduler.assertInLoop();
        SurrenderBattleResponse.Builder response = SurrenderBattleResponse.newBuilder();
        if (playerId == 0) {
            return response.setErrorMessage(tip(PLAYER_NOT_FOUND_IN_SESSION)).build();
        }
        BattleRoom room = rooms.find(request.getBattleId());
        if (room == null || !room.isParticipant(playerId)) {
            return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
        }
        if (room.pendingCompletion != null) {
            return response.setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();
        }
        // 在推进投降终局前冻结可见态，避免 Match SQL 确认 COMPLETE 前对外泄露终局 outcome。
        BattleStateS2C visibleBefore = fullState(room);
        TurnBattleEngine.SurrenderVoteResult voteResult = room.engine.submitSurrenderVote(playerId, request.getAgree());
        if (voteResult.errorTip() != SUCCESS) {
            return response.setErrorMessage(tip(voteResult.errorTip() != 0 ? voteResult.errorTip() : INVALID_PARAMETER)).build();
        }
        response.setVoteState(voteResult.voteState());
        SurrenderBattleResponse built = response.build();

        // 仅同队推送投降表决进度，严格禁止向敌方与观众泄露队伍内部投票态。
        OptionalInt teamOpt = room.engine.teamIndexOfPlayer(playerId);
        if (teamOpt.isPresent()) {
            int teamIndex = teamOpt.getAsInt();
            SurrenderVoteS2C notify = SurrenderVoteS2C.newBuilder()
                    .setBattleId(room.battleId)
                    .setVoteState(voteResult.voteState())
                    .build();
            MessageContent frame = outbound.frame(Notify.SURRENDER_VOTE, notify);
            for (long memberId : room.routingByPlayer.keySet()) {
                OptionalInt memberTeam = room.engine.teamIndexOfPlayer(memberId);
                if (memberTeam.isPresent() && memberTeam.getAsInt() == teamIndex) {
                    outbound.pushBattleFrame(room.battleId, memberId, room.directOf(memberId), Notify.SURRENDER_VOTE, frame);
                }
            }
        }

        eBattleOutcome outcome = room.engine.outcome();
        if (voteResult.voteState().getPassed() && outcome != eBattleOutcome.BATTLE_OUTCOME_ONGOING) {
            room.roundTimer.cancel();
            if (room.replay != null) {
                room.replay.markDeadlineDraw(BattleViews.forObserver(fullState(room)));
            }
            if (room.requiresResultConfirmation) {
                beginResultCommit(room, outcome, eSpectateEndReason.SPECTATE_END_BATTLE_FINISHED, null,
                        visibleBefore, RoomEnd.FINISHED);
            } else {
                finishBattle(room, outcome, eSpectateEndReason.SPECTATE_END_BATTLE_FINISHED);
                eraseRoom(room, RoomEnd.FINISHED);
            }
        }
        return built;
    }

    @Override
    public UpdateBattlePrepResponse updateBattlePrep(long playerId, UpdateBattlePrepRequest request) {
        scheduler.assertInLoop();
        UpdateBattlePrepResponse.Builder response = UpdateBattlePrepResponse.newBuilder();
        if (playerId == 0) {
            return response.setErrorMessage(tip(PLAYER_NOT_FOUND_IN_SESSION)).build();
        }
        BattleRoom room = rooms.find(request.getBattleId());
        if (room == null || !room.isParticipant(playerId)) {
            return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
        }
        if (room.pendingCompletion != null) {
            return response.setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();
        }
        room.engine.markPlayerEntered(playerId);
        TurnBattleEngine.UpdatePrepResult res = room.engine.updateBattlePrep(
                playerId, request.getSelectedSealId(), request.getSelectedPetId(), request.getReady(),
                request.getUpdateBannedSkills(), request.getBannedSkillIdsList(),
                request.getUpdateProtectedSkill(), request.getProtectedSkillId(),
                request.getUpdateClonedSkills(), request.getClonedSkillIdsList());
        if (res.errorTip() != SUCCESS) {
            return response.setErrorMessage(tip(res.errorTip() != 0 ? res.errorTip() : INVALID_PARAMETER)).build();
        }
        BattlePrepState selfPrep = res.prepState().toBuilder()
                .setDeadlineMs(room.prepDeadlineMs)
                .build();
        UpdateBattlePrepResponse built = response.setPrepState(selfPrep).build();
        if (room.engine.allPrepPlayersReady()) {
            finalizeBattlePrep(room);
            return built;
        }
        // 仅向同队成员推送变阵同步（各自保留本人可选列表 + 共享本队选择），绝不向对手或观众泄密。
        OptionalInt actorTeam = room.engine.teamIndexOfPlayer(playerId);
        if (actorTeam.isPresent()) {
            int teamIndex = actorTeam.getAsInt();
            for (long memberId : room.routingByPlayer.keySet()) {
                OptionalInt memberTeam = room.engine.teamIndexOfPlayer(memberId);
                if (memberTeam.isEmpty() || memberTeam.getAsInt() != teamIndex) {
                    continue;
                }
                BattlePrepState memberPrep = room.engine.prepStateForViewer(memberId, room.prepDeadlineMs);
                if (memberPrep != null) {
                    BattlePrepUpdateS2C notify = BattlePrepUpdateS2C.newBuilder()
                            .setBattleId(room.battleId)
                            .setPrepState(memberPrep)
                            .build();
                    outbound.pushBattleFrame(room.battleId, memberId, room.directOf(memberId),
                            Notify.BATTLE_PREP_UPDATE, outbound.frame(Notify.BATTLE_PREP_UPDATE, notify));
                }
            }
        }
        return built;
    }

    @Override
    public SendBattlePingResponse sendBattlePing(long playerId, SendBattlePingRequest request) {
        scheduler.assertInLoop();
        SendBattlePingResponse.Builder response = SendBattlePingResponse.newBuilder();
        if (playerId == 0) {
            return response.setErrorMessage(tip(PLAYER_NOT_FOUND_IN_SESSION)).build();
        }
        BattleRoom room = rooms.find(request.getBattleId());
        if (room == null || !room.isParticipant(playerId)) {
            return response.setErrorMessage(tip(INVALID_PARAMETER)).build();
        }
        if (room.pendingCompletion != null) {
            return response.setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();
        }
        room.engine.markPlayerEntered(playerId);
        TurnBattleEngine.BattlePingResult res = room.engine.submitBattlePing(
                playerId, request.getTargetActorId(), request.getKind());
        if (res.errorTip() != SUCCESS) {
            return response.setErrorMessage(tip(res.errorTip() != 0 ? res.errorTip() : INVALID_PARAMETER)).build();
        }
        SendBattlePingResponse built = response.setPing(res.ping()).build();
        OptionalInt actorTeam = room.engine.teamIndexOfPlayer(playerId);
        if (actorTeam.isPresent()) {
            int teamIndex = actorTeam.getAsInt();
            BattlePingS2C notify = BattlePingS2C.newBuilder()
                    .setBattleId(room.battleId)
                    .setPing(res.ping())
                    .build();
            MessageContent frame = outbound.frame(Notify.BATTLE_PING, notify);
            for (long memberId : room.routingByPlayer.keySet()) {
                OptionalInt memberTeam = room.engine.teamIndexOfPlayer(memberId);
                if (memberTeam.isEmpty() || memberTeam.getAsInt() != teamIndex) {
                    continue;
                }
                outbound.pushBattleFrame(room.battleId, memberId, room.directOf(memberId),
                        Notify.BATTLE_PING, frame);
            }
        }
        return built;
    }

    // ===================================================================================== 任意线程

    @Override
    public int roomCount() {
        return roomCount.get();
    }

    // ===================================================================================== 计时器与结算（逻辑线程）

    /** 测试与排障用：按 id 查房间（逻辑线程）。 */
    BattleRoom room(long battleId) {
        return rooms.find(battleId);
    }

    /** 计时器回调的身份检查（§11 N14）：表里仍是这一个对象且没有进入收尾。 */
    private boolean isCurrent(BattleRoom room) {
        return !room.closed && rooms.find(room.battleId) == room;
    }

    /** 装填战前明牌变阵（及每队 3 禁招）倒计时；到期自动锁阵亮牌开打。 */
    private void armPrepTimer(BattleRoom room) {
        long timeoutMs = room.engine.prepTimeoutMs();
        room.prepDeadlineMs = clock.epochMillis() + timeoutMs;
        room.prepTimer = scheduler.after(timeoutMs, () -> {
            if (isCurrent(room)) {
                finalizeBattlePrep(room);
            }
        });
    }

    /** 战前变阵收口：落盘最终赛季印/首发宠，延迟创建战报录播起点，装填第 1 回合并向参战者与观众推送亮牌开战帧。 */
    private void finalizeBattlePrep(BattleRoom room) {
        if (!isCurrent(room) || room.pendingCompletion != null || !room.engine.isInPrepPhase()) {
            return;
        }
        room.prepTimer.cancel();
        room.prepTimer = Cancellable.NONE;
        room.prepDeadlineMs = 0L;
        if (!room.engine.finalizePrepPhase()) {
            return;
        }
        beginFirstRound(room);
        BattleStateS2C start = fullState(room);
        if (room.originalCreate.getRecordReplay() && room.replay == null) {
            room.replay = new BattleReplayRecorder(room.originalCreate, deps.tableFingerprint(),
                    room.engine.replayActorBuilds(), BattleViews.forObserver(start));
        }
        for (long playerId : room.routingByPlayer.keySet()) {
            ViewerState view = participantView(room, start, playerId);
            outbound.pushLobby(room.battleId, playerId, room.directOf(playerId),
                    List.of(outbound.announcement(Notify.BATTLE_START, view.toBattleStart(room.battleId))));
        }
        for (long observerId : room.routingByObserver.keySet()) {
            pushSpectateState(room, observerId);
        }
        if (room.spectateRelayEnabled) {
            ViewerState obsView = BattleViews.forObserver(start);
            publishSpectateFrame(room, com.game.proto.contracts.kafka.eSpectateFrameKind.SPECTATE_FRAME_STATE,
                    obsView.state().getRoundIndex(),
                    outbound.frame(Notify.SPECTATE_STATE, obsView.toSpectateState(0)));
        }
        log.info("战前变阵结束亮牌开打 battle_id={} action_deadline_ms={}",
                Long.toUnsignedString(room.battleId), Long.toUnsignedString(room.actionDeadlineMs));
    }

    /** 第 1 回合前没有战斗，直接开始收集指令；一开局就没人要下指令（全是离线托管或 AI）时先停 3 秒，免得刚建好房就打完。 */
    private void beginFirstRound(BattleRoom room) {
        beginNextRound(room, 0L, room.engine.allPlayersReady() ? BattleConstants.ROUND_END_MS : 0L);
    }

    /** 定下一回合的三个时刻（{@code fightMs} 演上一回合的战斗，{@code roundEndMs} 停给玩家看），并安排下一次开打。 */
    private void beginNextRound(BattleRoom room, long fightMs, long roundEndMs) {
        room.roundEndStartMs = clock.epochMillis() + fightMs;
        room.actionWindowStartMs = room.roundEndStartMs + roundEndMs;
        room.actionDeadlineMs = room.actionWindowStartMs + (room.engine.isBossTrialBattle()
                ? BattleConstants.BOSS_TRIAL_ACTION_TIMEOUT_MS : BattleConstants.ACTION_TIMEOUT_MS);
        scheduleNextRound(room);
    }

    /**
     * 定时只有一条规则：指令齐了，在收集阶段开始的那一刻开打（已经开始就马上）；没齐，在截止时开打。
     * 交指令、开关自动、掉线托管之后都只重新套一次它，三个时刻不变。总是经计时器开打，不在调用方的栈里结算。
     */
    private void scheduleNextRound(BattleRoom room) {
        long startAtMs = room.engine.allPlayersReady() ? room.actionWindowStartMs : room.actionDeadlineMs;
        room.roundTimer.cancel();
        room.roundTimer = scheduler.after(startAtMs - clock.epochMillis(), () -> {
            if (isCurrent(room)) {
                resolveRound(room);
            }
        });
    }

    /** 引擎无时钟：出站状态里的三个时刻与发出时刻由节点回填（变阵期三个时刻都是 0）。 */
    private void fillRoundTimes(BattleRoom room, BattleStateS2C.Builder state) {
        state.setRoundEndStartMs(room.roundEndStartMs)
                .setActionWindowStartMs(room.actionWindowStartMs)
                .setActionDeadlineMs(room.actionDeadlineMs)
                .setServerTimeMs(clock.epochMillis());
    }

    /**
     * 结算当前回合（{@code ResolveRound}，{@code room.cpp:1039-1080}），只由回合计时器调：引擎结算 → 未分胜负先定下一回合再回填时刻
     * → 透传出手序 → 广播 139 / 158 → 已分胜负则收尾并删房。
     */
    void resolveRound(BattleRoom room) {
        if (room.pendingCompletion != null) {
            return;
        }
        long started = System.nanoTime();
        BattleStateS2C visibleBefore=fullState(room);
        metrics.round(room.engine.allPlayersReady() ? RoundTrigger.ALL_READY : RoundTrigger.TIMEOUT);
        TurnResultS2C.Builder result = room.engine.resolveCurrentRound().toBuilder();
        eBattleOutcome outcome = room.engine.outcome();
        boolean ongoing = outcome == eBattleOutcome.BATTLE_OUTCOME_ONGOING;
        if (ongoing) {
            beginNextRound(room, room.engine.lastActedCount() * BattleConstants.FIGHT_MS_PER_ACT, BattleConstants.ROUND_END_MS);
            maybeRequestSlowBrainAdvice(room);
            fillRoundTimes(room, result.getStateBuilder());
        }
        // 分出胜负的那一回合不填时刻：客户端按动作原速播完直接结算
        result.setBattleId(room.battleId);
        result.getStateBuilder().setBattleId(room.battleId);
        result.clearActionOrder().addAllActionOrder(room.engine.lastActionOrder());
        TurnResultS2C builtResult = result.build();
        if (room.replay != null) {
            room.replay.addRound(builtResult, BattleViews.forObserver(builtResult.getState()));
        }
        if(!ongoing&&room.requiresResultConfirmation){
            beginResultCommit(room,outcome,eSpectateEndReason.SPECTATE_END_BATTLE_FINISHED,builtResult,visibleBefore,RoomEnd.FINISHED);
            metrics.roundResolve(System.nanoTime()-started);return;
        }
        broadcastTurnResult(room, builtResult);
        if (!ongoing) {
            finishBattle(room, outcome, eSpectateEndReason.SPECTATE_END_BATTLE_FINISHED);
            eraseRoom(room, RoomEnd.FINISHED);
        }
        metrics.roundResolve(System.nanoTime() - started);
    }

    /** 若节点启用了异步 LLM 慢脑导演且房间满足频控条件，则在逻辑线程发起非阻塞战术建议。 */
    private void maybeRequestSlowBrainAdvice(BattleRoom room) {
        if (pveLlmDirector == null || !pveLlmDirector.isEnabled() || room.closed
                || room.pendingCompletion != null || !room.engine.hasMonsterAiControllers()) {
            return;
        }
        Optional<com.game.battle.engine.DungeonMonsterAi.TacticalSummary> summaryOpt =
                room.engine.buildMonsterAiTacticalSummary();
        if (summaryOpt.isEmpty()) {
            return;
        }
        var summary = summaryOpt.get();
        if (!pveLlmDirector.shouldTriggerForRound(summary.roundIndex(), summary.bossPhase(),
                room.lastSlowBrainRound, room.lastSlowBrainPhase)) {
            return;
        }
        if (pveLlmDirector.requestAdvice(summary, (targetBattleId, directive) -> {
            BattleRoom active = rooms.find(targetBattleId);
            if (active == null || active.closed || active.pendingCompletion != null) {
                return false;
            }
            return active.engine.applyMonsterAiDirectorDirective(directive);
        })) {
            room.lastSlowBrainRound = summary.roundIndex();
            room.lastSlowBrainPhase = summary.bossPhase();
        }
    }

    /** 整场期限（{@code OnBattleDeadline}，{@code room.cpp:1082-1105}）：仍未分胜负就盖 DRAW；没有终局 139；观众收 ABORTED + 该 outcome。 */
    private void onBattleDeadline(BattleRoom room) {
        if (!isCurrent(room)||room.pendingCompletion!=null) {
            return;
        }
        eBattleOutcome outcome = room.engine.outcome();
        if (outcome == eBattleOutcome.BATTLE_OUTCOME_ONGOING) {
            outcome = eBattleOutcome.BATTLE_OUTCOME_DRAW;
        }
        log.warn("战斗整场超时强制收尾 battle_id={} outcome={}", Long.toUnsignedString(room.battleId), outcome);
        room.roundTimer.cancel();
        BattleStateS2C deadlineFull = fullState(room);
        if (room.replay != null) {
            room.replay.markDeadlineDraw(BattleViews.forObserver(deadlineFull));
        }
        if(room.requiresResultConfirmation){
            beginResultCommit(room,outcome,eSpectateEndReason.SPECTATE_END_BATTLE_ABORTED,null,deadlineFull,RoomEnd.DEADLINE);return;
        }
        finishBattle(room, outcome, eSpectateEndReason.SPECTATE_END_BATTLE_ABORTED);
        eraseRoom(room, RoomEnd.DEADLINE);
    }

    /** 确认事件补发（{@code ResendBattleConfirmed}，{@code room.cpp:1107-1128}；计次实现，§11 N19）。 */
    private void resendConfirmed(BattleRoom room) {
        if (!isCurrent(room)) {
            return;
        }
        if (room.confirmResendsLeft <= 0) {
            // 窗口已过：scene 侧锁也已过期，再补发无意义，停表
            room.confirmResendTimer.cancel();
            return;
        }
        room.confirmResendsLeft--;
        for (Map.Entry<Long, BattleRouting> entry : room.routingByPlayer.entrySet()) {
            confirm(room, entry.getKey(), entry.getValue());
        }
        log.debug("BattleConfirmedEvent 周期补发 battle_id={} players={} left={}", Long.toUnsignedString(room.battleId),
                room.routingByPlayer.size(), room.confirmResendsLeft);
    }

    /**
     * 每个参战者一份裁剪过的 139；有观众时另做<b>一份</b>观众版 158（§11 N15），连同客户端帧字节都只编码一次，写给全部有活直连的观众
     * （mmorpg battle-spectate-tiered-fanout.md §10 第 3 条）。
     */
    private void broadcastTurnResult(BattleRoom room, TurnResultS2C result) {
        BattleStateS2C full = result.getState();
        for (long playerId : room.routingByPlayer.keySet()) {
            ViewerState view = participantView(room, full, playerId);
            outbound.pushBattleFrame(room.battleId, playerId, room.directOf(playerId), Notify.TURN_RESULT,
                    outbound.frame(Notify.TURN_RESULT, view.toTurnResult(result)));
        }
        if (room.routingByObserver.isEmpty() && !room.spectateRelayEnabled) {
            return;
        }
        // 直连席与中继共用这一份观众版帧（只序列化一次）
        MessageContent spectate = outbound.frame(Notify.SPECTATE_TURN_RESULT, BattleViews.forObserver(full).toTurnResult(result));
        if (!room.routingByObserver.isEmpty()) {
            outbound.pushBattleFrameToAll(room.battleId, observerRecipients(room), Notify.SPECTATE_TURN_RESULT, spectate);
        }
        if (room.spectateRelayEnabled) {
            publishSpectateFrame(room, com.game.proto.contracts.kafka.eSpectateFrameKind.SPECTATE_FRAME_TURN, result.getRoundIndex(), spectate);
        }
    }

    /** 观众名单（按 player_id 无符号升序）连同各自直连槽里的连接（没有时 null），给观众帧扇出用。 */
    private static List<BattleOutbound.Recipient> observerRecipients(BattleRoom room) {
        List<BattleOutbound.Recipient> recipients = new ArrayList<>(room.routingByObserver.size());
        for (long observerId : room.routingByObserver.keySet()) {
            recipients.add(new BattleOutbound.Recipient(observerId, room.directOf(observerId)));
        }
        return recipients;
    }

    private void beginResultCommit(BattleRoom room,eBattleOutcome outcome,eSpectateEndReason reason,
                                   TurnResultS2C finalTurn,BattleStateS2C visibleBefore,RoomEnd endReason){
        if(room.pendingCompletion!=null)return;
        room.cancelTimers();
        long finishedAtMs = clock.epochMillis();
        List<BattleSettlementData> settlements=new ArrayList<>();
        for(long player:room.routingByPlayer.keySet())settlements.add(room.engine.buildSettlement(player).toBuilder()
                .setBattleId(room.battleId).setOutcome(outcome)
                .setMatchMode(room.matchMode).setBattleConfigId(room.battleConfigId).setFinishedAtMs(finishedAtMs).build());
        BattleResultEvent.Builder eventBuilder=BattleResultAssembler.assemble(room.battleId,room.matchMode,room.battleConfigId,
                room.activityContext,outcome,settlements,finishedAtMs).toBuilder()
                .addAllSettlements(settlements).setSettlementFormatVersion(1);
        attachRankedResultFacts(room, eventBuilder);
        BattleResultEvent event = eventBuilder.build();
        BattleReplayEnvelope replay = room.replay == null ? null
                : room.replay.freeze(outcome, event.getTotalRounds(), finishedAtMs).orElse(null);
        // 等终局提交期间不会再开打：补拉到的快照不带任何时刻
        var pending=new BattleRoom.PendingCompletion(event,replay,finalTurn,visibleBefore.toBuilder().clearRoundEndStartMs()
                .clearActionWindowStartMs().clearActionDeadlineMs().clearServerTimeMs().build(),reason,endReason);
        room.pendingCompletion=pending;
        if(pending.original.size()>com.game.battle.port.BattleResultSink.MAX_SOURCE_BYTES){
            // 永远提交不了：一次都不投，直接算滞留
            metrics.settlementSourceInvalid();
            log.error("Battle settlement source exceeds the shared size limit, the outcome stays unknown battle_id={} bytes={} limit={}",
                    Long.toUnsignedString(room.battleId),pending.original.size(),com.game.battle.port.BattleResultSink.MAX_SOURCE_BYTES);
            markOutcomeStuck(room,pending);
            return;
        }
        pending.phaseTimer=scheduler.after(RoomConstants.OUTCOME_FAST_REPLAY_SPAN_MS,()->markOutcomeStuck(room,pending));
        attemptResultCommit(room,pending);
    }

    /** 快速重投跨度用尽（C++ {@code PumpSqlOutcomes} 的「越界」）：计入滞留、转慢速重投，再过慢速跨度仍没有决定就放弃。 */
    private void markOutcomeStuck(BattleRoom room, BattleRoom.PendingCompletion pending) {
        if (!isCurrent(room) || room.pendingCompletion != pending) {
            return;
        }
        pending.stuck = true;
        stuckOutcomeRooms.incrementAndGet();
        log.error("Battle outcome is stuck without a decision battle_id={} failures={}",
                Long.toUnsignedString(room.battleId), pending.failures);
        pending.phaseTimer = scheduler.after(RoomConstants.OUTCOME_SLOW_REPLAY_SPAN_MS, () -> abandonOutcome(room, pending));
        if (stuckOutcomeReport == Cancellable.NONE) {
            stuckOutcomeReport = scheduler.every(RoomConstants.STUCK_OUTCOME_REPORT_INTERVAL_MS, this::reportStuckOutcomes);
        }
    }

    /** 本地删房不是 ABORT：不发布任何终局，match 凭持久原件裁决；在途回包回来时房间已不在，直接丢弃。 */
    private void abandonOutcome(BattleRoom room, BattleRoom.PendingCompletion pending) {
        if (!isCurrent(room) || room.pendingCompletion != pending) {
            return;
        }
        log.error("Battle outcome abandoned without a decision, room erased locally and match decides from its persisted original "
                + "battle_id={} failures={}", Long.toUnsignedString(room.battleId), pending.failures);
        closeDirectConnections(room, Disconnect.BATTLE_CLOSED);
        eraseRoom(room, RoomEnd.OUTCOME_ABANDONED);
    }

    /** 转滞留那一行 ERROR 过了值班的查询窗口就再没有信号，所以有滞留房间期间周期性列出局号。 */
    private void reportStuckOutcomes() {
        if (stuckOutcomeRooms.get() == 0) {
            stuckOutcomeReport.cancel();
            stuckOutcomeReport = Cancellable.NONE;
            return;
        }
        List<String> battleIds = new ArrayList<>();
        for (long battleId : rooms.ids()) {
            BattleRoom room = rooms.find(battleId);
            if (battleIds.size() < RoomConstants.STUCK_OUTCOME_REPORT_MAX_IDS
                    && room.pendingCompletion != null && room.pendingCompletion.stuck) {
                battleIds.add(Long.toUnsignedString(battleId));
            }
        }
        log.error("Battle rooms stuck without an outcome decision, this node cannot drain until they are cleared stuck={} node_rooms={} "
                + "battle_ids={}", stuckOutcomeRooms.get(), rooms.size(), battleIds);
    }

    private void attemptResultCommit(BattleRoom room,BattleRoom.PendingCompletion pending){
        if(outcomeCommitsStopped||!isCurrent(room)||room.pendingCompletion!=pending||pending.inFlight)return;
        pending.inFlight=true;
        CompletableFuture<Void> acknowledged;
        try{
            if(room.originalCreate.getOutcomeProtocolVersion()==1)
                acknowledged=deps.results().commitOutcome(room.originalCreate,pending.event,pending.original,pending.replay).thenCompose(decision->switch(decision){
                    case BATTLE_OUTCOME_DECISION_COMPLETE -> CompletableFuture.completedFuture(null);
                    case BATTLE_OUTCOME_DECISION_ABORT -> CompletableFuture.failedFuture(new com.game.battle.port.BattleResultSink.OutcomeAborted());
                    default -> CompletableFuture.failedFuture(new IllegalStateException("Match没有确认唯一终局"));
                });
            else acknowledged=deps.results().publishConfirmed(pending.event,pending.original,BattleResultAssembler.isActivity(room.activityContext)
                    ?com.game.battle.port.BattleResultSink.Channel.ACTIVITY:com.game.battle.port.BattleResultSink.Channel.PLAIN);
            if(acknowledged==null)acknowledged=CompletableFuture.failedFuture(new IllegalStateException("结果端口没有确认句柄"));
        }catch(RuntimeException error){acknowledged=CompletableFuture.failedFuture(error);}
        var selfReference=new WeakReference<>(this);var roomReference=new WeakReference<>(room);
        acknowledged.whenComplete((ignored,error)->{
            var self=selfReference.get();if(self==null)return;
            try{self.scheduler.execute(()->{
                var active=selfReference.get();var target=roomReference.get();
                if(active!=null&&target!=null)active.onResultCommit(target,pending,error);
            });}catch(java.util.concurrent.RejectedExecutionException stopped){/* 停机无终局承诺，原 broker 结局由消费者恢复。 */}
        });
    }

    private void onResultCommit(BattleRoom room,BattleRoom.PendingCompletion pending,Throwable error){
        scheduler.assertInLoop();
        if(outcomeCommitsStopped||!isCurrent(room)||room.pendingCompletion!=pending)return;
        pending.inFlight=false;
        Throwable actual=error;
        while(actual instanceof java.util.concurrent.CompletionException&&actual.getCause()!=null)actual=actual.getCause();
        if(actual instanceof com.game.battle.port.BattleResultSink.OutcomeAborted){
            // SQL围栏已胜出。不得个人直投、公开奖励或重算结果；房间可以安全摘除。
            if(shutdown==null)notifySpectateEndAndClose(room,eSpectateEndReason.SPECTATE_END_BATTLE_ABORTED,eBattleOutcome.BATTLE_OUTCOME_ONGOING,Disconnect.BATTLE_CLOSED);
            else if(room.spectateRelayEnabled)publishSpectateFrame(room,com.game.proto.contracts.kafka.eSpectateFrameKind.SPECTATE_FRAME_END,room.lastSpectateRound,
                    outbound.frame(Notify.SPECTATE_END,SpectateEndS2C.newBuilder().setBattleId(room.battleId).setOutcome(eBattleOutcome.BATTLE_OUTCOME_ONGOING)
                            .setReason(eSpectateEndReason.SPECTATE_END_BATTLE_ABORTED).build()));
            closeDirectConnections(room,Disconnect.BATTLE_CLOSED);eraseRoom(room,pending.endReason);
            if(shutdown!=null&&outcomesFlushed())finishShutdown();return;
        }
        if(error!=null){
            // 只在第一次失败时记日志：之后转滞留、放弃各有一行 ERROR，滞留期间另有周期汇总
            if(pending.failures++==0)log.warn("Battle outcome not confirmed yet, replaying the same payload battle_id={} error={}",
                    Long.toUnsignedString(room.battleId),String.valueOf(actual));
            long delayMs=shutdown!=null?RoomConstants.OUTCOME_SHUTDOWN_RETRY_MS
                    :pending.stuck?RoomConstants.OUTCOME_SLOW_RETRY_MS:RoomConstants.OUTCOME_RETRY_MS;
            var selfReference=new WeakReference<>(this);var roomReference=new WeakReference<>(room);
            pending.retryTimer=scheduler.after(delayMs,()->{
                var self=selfReference.get();var target=roomReference.get();
                if(self!=null&&target!=null)self.attemptResultCommit(target,pending);
            });return;
        }
        if(shutdown==null){
            if(pending.finalTurn!=null)broadcastTurnResult(room,pending.finalTurn);
            finishBattle(room,pending.event.getOutcome(),pending.spectateReason,pending.event);
        }else{
            if(room.spectateRelayEnabled){
                if(pending.finalTurn!=null){
                    MessageContent spectateTurn=outbound.frame(Notify.SPECTATE_TURN_RESULT,
                            BattleViews.forObserver(pending.finalTurn.getState()).toTurnResult(pending.finalTurn));
                    publishSpectateFrame(room,com.game.proto.contracts.kafka.eSpectateFrameKind.SPECTATE_FRAME_TURN,
                            pending.finalTurn.getRoundIndex(),spectateTurn);
                }
                publishSpectateFrame(room,com.game.proto.contracts.kafka.eSpectateFrameKind.SPECTATE_FRAME_END,room.lastSpectateRound,
                        outbound.frame(Notify.SPECTATE_END,SpectateEndS2C.newBuilder().setBattleId(room.battleId).setOutcome(pending.event.getOutcome())
                                .setReason(pending.spectateReason).build()));
            }
            log.info("停服原终局已获SQL COMPLETE battle_id={}，个人奖励由权威Inbox继续投递",Long.toUnsignedString(room.battleId));
        }
        eraseRoom(room,pending.endReason);
        if(shutdown!=null&&outcomesFlushed())finishShutdown();
    }

    /**
     * 正常收尾（{@code FinishBattle}，{@code room.cpp:1130-1221}）：全球模式只在 broker 确认之后调用。顺序固定（R6）：
     * 取消计时器 → 按 player_id 升序逐人「150 → 结算端口」→ 观众 166 + 关闭 → 关参战者直连 → 结果事件。
     */
    private void finishBattle(BattleRoom room, eBattleOutcome outcome, eSpectateEndReason spectateReason) {
        finishBattle(room,outcome,spectateReason,null);
    }
    private void finishBattle(BattleRoom room,eBattleOutcome outcome,eSpectateEndReason spectateReason,BattleResultEvent committedEvent){
        room.cancelTimers();
        long finishedAtMs = clock.epochMillis();
        List<BattleSettlementData> settlements = new ArrayList<>(room.routingByPlayer.size());
        for (Map.Entry<Long, BattleRouting> entry : room.routingByPlayer.entrySet()) {
            long playerId = entry.getKey();
            // 强制平局路径引擎结算里还是 ONGOING：以节点判定为准统一盖章
            BattleSettlementData settlement = committedEvent == null
                    ? room.engine.buildSettlement(playerId).toBuilder().setOutcome(outcome).setBattleId(room.battleId)
                            .setMatchMode(room.matchMode).setBattleConfigId(room.battleConfigId).setFinishedAtMs(finishedAtMs).build()
                    : committedEvent.getSettlementsList().stream().filter(value -> value.getPlayerId() == playerId)
                            .findFirst().orElseThrow(() -> new IllegalStateException("已提交原件缺少玩家结算"));
            settlements.add(settlement);
            BattleEndS2C end = BattleEndS2C.newBuilder().setBattleId(room.battleId).setOutcome(outcome).setSettlement(settlement).build();
            if(room.originalCreate.getOutcomeProtocolVersion()!=1){
                outbound.pushBattleFrame(room.battleId, playerId, room.directOf(playerId), Notify.BATTLE_END, outbound.frame(Notify.BATTLE_END, end));
                dispatchSettlement(room, playerId, entry.getValue(), settlement);
            }
        }
        notifySpectateEndAndClose(room, spectateReason, outcome, Disconnect.BATTLE_CLOSED);
        // 终局包已全部写出：关直连（应答 → FIN 由直连面保证，R3）
        closeDirectConnections(room, Disconnect.BATTLE_CLOSED);
        BattleResultEvent event;
        if (committedEvent != null) {
            event = committedEvent;
        } else {
            BattleResultEvent.Builder eventBuilder = BattleResultAssembler.assemble(room.battleId, room.matchMode, room.battleConfigId, room.activityContext,
                    outcome, settlements, finishedAtMs).toBuilder();
            attachRankedResultFacts(room, eventBuilder);
            event = eventBuilder.build();
        }
        if(committedEvent==null)dispatchResult(room,event);
        else if(room.originalCreate.getOutcomeProtocolVersion()!=1&&BattleResultAssembler.isActivity(room.activityContext)){
            try{deps.activityResults().dispatchCommitted(event);}catch(RuntimeException failure){log.error("已提交结果的兼容补拉投影失败",failure);}
        }
        log.info("战斗结束 battle_id={} outcome={} players={} teams={} total_rounds={} fled={} dead={} origin={} activity_kind={}",
                Long.toUnsignedString(room.battleId), outcome, room.routingByPlayer.size(), event.getTeamsCount(), event.getTotalRounds(),
                event.getFledPlayerIdsCount(), event.getDeadPlayerIdsCount(), room.origin, room.activityContext.getKindValue());
    }

    private static void attachRankedResultFacts(BattleRoom room, BattleResultEvent.Builder eventBuilder) {
        if (room.originalCreate != null && room.originalCreate.hasJianghuDuelContext()) {
            eventBuilder.setJianghuDuelContext(room.originalCreate.getJianghuDuelContext());
        }
        if (room.originalCreate != null && room.originalCreate.hasRankedContext()
                && room.originalCreate.getRankedContext().getSeasonId() != 0) {
            eventBuilder.setRankedContext(room.originalCreate.getRankedContext());
            for (long playerId : room.routingByPlayer.keySet()) {
                eventBuilder.addParticipationFacts(room.engine.buildParticipationFact(playerId));
            }
        }
    }

    /**
     * 观众收 166 后关其直连，然后清空观众表（{@code room.cpp:1297-1325}）；166 每次只构造一帧、客户端帧字节只编码一次。
     * 先给全部观众写出 166、再逐个优雅关闭：每条连接上仍是「166 → FIN」，关闭之后的直连不再收帧。
     */
    private void notifySpectateEndAndClose(BattleRoom room, eSpectateEndReason reason, eBattleOutcome outcome, Disconnect disconnect) {
        for(long observer:List.copyOf(room.observerOperations.keySet()))cancelObserverOperation(room,observer);
        if (room.routingByObserver.isEmpty() && !room.spectateRelayEnabled) {
            return;
        }
        MessageContent end = outbound.frame(Notify.SPECTATE_END, SpectateEndS2C.newBuilder()
                .setBattleId(room.battleId)
                .setOutcome(outcome)
                .setReason(reason)
                .build());
        // 与直连观众同一处收口：停机且结果未落定的房间不走这里，中继观众靠 gate 的空闲超时收尾（§15.4）
        if (room.spectateRelayEnabled) {
            publishSpectateFrame(room, com.game.proto.contracts.kafka.eSpectateFrameKind.SPECTATE_FRAME_END, room.lastSpectateRound, end);
        }
        if (room.routingByObserver.isEmpty()) {
            return;
        }
        outbound.pushBattleFrameToAll(room.battleId, observerRecipients(room), Notify.SPECTATE_END, end);
        for (long observerId : room.routingByObserver.keySet()) {
            room.minorPlayLimits.remove(observerId);
            closeDirectOf(room, observerId, disconnect);
        }
        log.info("观战清退 battle_id={} observers={} reason={}", Long.toUnsignedString(room.battleId), room.routingByObserver.size(), reason);
        room.routingByObserver.clear();
        room.observerNames.clear();
    }

    /** 挂载未成年人防沉迷到点断直连一次性定时器（仅房内存在未到点的未成年人时挂；全成年人房间零定时器）。 */
    private void armMinorPlayDeadlineTimer(BattleRoom room) {
        room.minorPlayDeadlineTimer.cancel();
        room.minorPlayDeadlineTimer = Cancellable.NONE;
        if (!isCurrent(room) || room.minorPlayLimits.isEmpty()) {
            return;
        }
        boolean found = false;
        long earliestCloseAtMs = 0L;
        for (BattleRoom.MinorPlayLimit limit : room.minorPlayLimits.values()) {
            if (limit.ended) {
                continue;
            }
            long closeAtMs = BattleMinorPlayDeadline.directCloseAtMs(limit.deadlineMs);
            if (!found || Long.compareUnsigned(closeAtMs, earliestCloseAtMs) < 0) {
                earliestCloseAtMs = closeAtMs;
                found = true;
            }
        }
        if (!found) {
            return;
        }
        long nowMs = clock.epochMillis();
        long delayMs;
        if (Long.compareUnsigned(earliestCloseAtMs, nowMs) <= 0) {
            delayMs = 0L;
        } else {
            long diff = earliestCloseAtMs - nowMs;
            delayMs = diff < 0L ? Long.MAX_VALUE : diff;
        }
        room.minorPlayDeadlineTimer = scheduler.after(delayMs, () -> enforceMinorPlayDeadlines(room, clock.epochMillis()));
    }

    /** 到点关掉该未成年人的战斗直连（不摘名单、不改战斗状态，后续按掉线处置）；ended 单调置位，重复触发或早到均无害。 */
    void enforceMinorPlayDeadlines(long battleId, long nowMs) {
        scheduler.assertInLoop();
        BattleRoom room = rooms.find(battleId);
        if (room == null || room.closed) {
            return;
        }
        enforceMinorPlayDeadlines(room, nowMs);
    }

    private void enforceMinorPlayDeadlines(BattleRoom room, long nowMs) {
        if (!isCurrent(room)) {
            return;
        }
        for (Map.Entry<Long, BattleRoom.MinorPlayLimit> entry : room.minorPlayLimits.entrySet()) {
            long playerId = entry.getKey();
            BattleRoom.MinorPlayLimit limit = entry.getValue();
            if (limit.ended || !BattleMinorPlayDeadline.reached(limit.deadlineMs, nowMs)) {
                continue;
            }
            limit.ended = true;
            DirectLink link = room.directOf(playerId);
            boolean closing = link != null && link.isLive();
            if (closing) {
                link.closeNow(Disconnect.BATTLE_CLOSED);
            }
            log.info("metric=battle_minor_play_deadline_reached battle_id={} player_id={} role={} play_deadline_ms={} direct_connection_closed={}",
                    Long.toUnsignedString(room.battleId), Long.toUnsignedString(playerId),
                    room.isParticipant(playerId) ? "participant" : "observer",
                    Long.toUnsignedString(limit.deadlineMs), closing ? 1 : 0);
        }
        armMinorPlayDeadlineTimer(room);
    }

    /** 立刻摘槽，再优雅关闭（应答 → FIN，1 s 强关兜底；{@code room.cpp:1618-1636}）。 */
    private void closeDirectOf(BattleRoom room, long playerId, Disconnect reason) {
        DirectLink link = room.directByPlayer.remove(playerId);
        if (link != null) {
            link.closeGracefully(reason);
        }
    }

    /** 关房间里剩下的全部直连（按 player_id 升序；先清槽再关）。 */
    private void closeDirectConnections(BattleRoom room, Disconnect reason) {
        for(long observer:List.copyOf(room.observerOperations.keySet()))cancelObserverOperation(room,observer);
        if (room.directByPlayer.isEmpty()) {
            return;
        }
        List<DirectLink> links = new ArrayList<>(room.directByPlayer.values());
        room.directByPlayer.clear();
        for (DirectLink link : links) {
            link.closeGracefully(reason);
        }
    }

    /** 撤掉计时器、置 closed 后经唯一删除口移除（恰好一次 onRemoved），计房间结局。 */
    private void eraseRoom(BattleRoom room, RoomEnd reason) {
        room.cancelTimers();
        room.cancelSpectateKeepalive();
        for(long observer:List.copyOf(room.observerOperations.keySet()))cancelObserverOperation(room,observer);
        room.closed = true;
        if (rooms.find(room.battleId) == room && rooms.erase(room.battleId)) {
            metrics.roomEnd(reason);
            if (room.pendingCompletion != null && room.pendingCompletion.stuck) {
                stuckOutcomeRooms.decrementAndGet();
            }
        }
    }

    @Override
    public String instanceId() {
        return deps.identity().instanceId();
    }

    /** 全知快照 + battle_id + 各时刻（未裁剪：只能交给 {@link BattleViews}）。 */
    private BattleStateS2C fullState(BattleRoom room) {
        if(room.pendingCompletion!=null)return room.pendingCompletion.visibleBefore;
        BattleStateS2C.Builder state = room.engine.buildStateSnapshot().toBuilder().setBattleId(room.battleId);
        fillRoundTimes(room, state);
        return state.build();
    }

    /** 161 观战快照（全员冷却清空、无道具、action_deadline_ms = 房间值、变阵期仅带倒计时、观众数 = 有活直连的观众数）。 */
    private void pushSpectateState(BattleRoom room, long observerId) {
        ViewerState view = observerView(room, fullState(room));
        outbound.pushBattleFrame(room.battleId, observerId, room.directOf(observerId), Notify.SPECTATE_STATE,
                outbound.frame(Notify.SPECTATE_STATE, view.toSpectateState(liveObserverCount(room))));
    }

    /** 参战者视角，建房 143、亮牌 143、每回合 139、补拉 140 四处共用（对齐 C++ {@code RedactStateForViewer} + {@code FillSelfItems}）。 */
    private static ViewerState participantView(BattleRoom room, BattleStateS2C full, long playerId) {
        TurnBattleEngine engine = room.engine;
        BattlePrepState prep = room.pendingCompletion == null ? engine.prepStateForViewer(playerId, room.prepDeadlineMs) : null;
        return BattleViews.forParticipant(full, playerId, engine.selfItems(playerId), engine.autoCommands(playerId),
                engine.surrenderVoteForViewer(playerId), prep,
                engine.teamPingsForViewer(playerId), engine.standbyPetsForViewer(playerId), engine.summonPetRemaining(playerId),
                state -> engine.fillSkillCastStateForViewer(state, playerId));
    }

    private static ViewerState observerView(BattleRoom room, BattleStateS2C full) {
        BattlePrepState observerPrep = room.pendingCompletion == null
                ? room.engine.prepStateForViewer(0L, room.prepDeadlineMs)
                : null;
        return BattleViews.forObserver(full, observerPrep);
    }

    /** 在场观众数：只数有活直连的观众；登记了还没连上、或已断线在宽限里的不算（他们收不到任何战斗帧）。 */
    private static int liveObserverCount(BattleRoom room) {
        int live = 0;
        for (long observerId : room.routingByObserver.keySet()) {
            DirectLink link = room.directOf(observerId);
            if (link != null && link.isLive()) {
                live++;
            }
        }
        return live;
    }

    /** 177 落点分配（大厅公告：有活直连直写，否则经 gate 回落）。 */
    private void pushAssignment(BattleRoom room, long playerId, BattleAssignedS2C assigned) {
        outbound.pushLobby(room.battleId, playerId, room.directOf(playerId),
                List.of(outbound.announcement(Notify.BATTLE_ASSIGNED, assigned)));
    }

    // ===================================================================================== 出站端口（异步、不阻塞；异常吞掉）

    private void confirm(BattleRoom room, long playerId, BattleRouting routing) {
        try {
            deps.sceneEvents().confirm(routing, playerId, room.battleId, room.deadlineMs);
        } catch (RuntimeException e) {
            log.error("确认事件端口抛出异常（已吞掉，由下一次补发覆盖） battle_id={} player_id={}", Long.toUnsignedString(room.battleId),
                    Long.toUnsignedString(playerId), e);
        }
    }

    private void dispatchSettlement(BattleRoom room, long playerId, BattleRouting routing, BattleSettlementData settlement) {
        if (!room.origin.settles()) {
            // dev 房间永不结算（§7.9、§7.12）：dev 接口不能变成发奖口子；dev gather 的房间快照来自 scene，照常结算（scene-battle-spec §7.18）
            metrics.sceneEvent(SceneEventKind.SETTLEMENT, SceneEventResult.SKIPPED);
            log.info("dev 房间不投递结算 battle_id={} player_id={} outcome={}", Long.toUnsignedString(room.battleId),
                    Long.toUnsignedString(playerId), settlement.getOutcome());
            return;
        }
        try {
            deps.settlements().dispatch(routing, playerId, settlement);
        } catch (RuntimeException e) {
            log.error("结算端口抛出异常（已吞掉） battle_id={} player_id={}", Long.toUnsignedString(room.battleId),
                    Long.toUnsignedString(playerId), e);
        }
    }

    private void dispatchResult(BattleRoom room, BattleResultEvent event) {
        if (!room.origin.publishesResult()) {
            // dev / dev gather 的房间没有 match，不投递对局结果（scene-battle-spec §7.18）
            log.info("dev 房间不投递对局结果 battle_id={} outcome={} origin={}", Long.toUnsignedString(room.battleId), event.getOutcome(),
                    room.origin);
            return;
        }
        try {
            if (BattleResultAssembler.isActivity(room.activityContext)) {
                deps.activityResults().dispatch(event);
            } else {
                deps.results().publish(event);
            }
        } catch (RuntimeException e) {
            log.error("对局结果端口抛出异常（已吞掉） battle_id={}", Long.toUnsignedString(room.battleId), e);
        }
    }

    private static TipInfoMessage tip(int id) {
        return TipInfoMessage.newBuilder().setId(id).build();
    }
}
