package com.game.battle.room;

import com.game.proto.AddObserverRequest;
import com.game.proto.AddObserverResponse;
import com.game.proto.BattleStateS2C;
import com.game.proto.CreateBattleRequest;
import com.game.proto.CreateBattleResponse;
import com.game.proto.DestroyBattleRequest;
import com.game.proto.GetBattleStateRequest;
import com.game.proto.IssueBattleTicketRequest;
import com.game.proto.IssueBattleTicketResponse;
import com.game.proto.RemoveObserverRequest;
import com.game.proto.RemoveObserverResponse;
import com.game.proto.SendBattlePingRequest;
import com.game.proto.SendBattlePingResponse;
import com.game.proto.SetAutoBattleRequest;
import com.game.proto.SetAutoBattleResponse;
import com.game.proto.StopWatchBattleRequest;
import com.game.proto.StopWatchBattleResponse;
import com.game.proto.SubmitBattleActionRequest;
import com.game.proto.SubmitBattleActionResponse;
import com.game.proto.SurrenderBattleRequest;
import com.game.proto.SurrenderBattleResponse;
import com.game.proto.UpdateBattlePrepRequest;
import com.game.proto.UpdateBattlePrepResponse;
import com.game.proto.eBattleTicketRole;
import java.util.OptionalInt;

/**
 * 房间服务：全部房间的唯一入口（基线 {@code BattleRoomManager}，{@code room.cpp:486-1653}、{@code :2033-2081}；battle-node-spec §4、§5、§7.6）。
 * 实现 {@link BattleRoomServiceImpl}，依赖见 {@link RoomDependencies}。
 *
 * <p><b>线程</b>：除 {@link #roomCount()} 外，全部方法<b>只在逻辑线程上调用</b>，实现在方法开头 {@link BattleScheduler#assertInLoop()}；
 * 内部无锁。调用方：
 * <ul>
 *   <li>控制面（{@code com.game.battle.rpc} / {@code admin} / {@code BattleNode}）：Dubbo / Tomcat 线程经 {@link BattleScheduler#execute}
 *       投递进逻辑线程再调；createBattle 之前由调用方在同一个逻辑任务里复核准入闸（{@code closed_in_loop}）。</li>
 *   <li>直连面（{@code com.game.battle.edge}）：直连 I/O 就在逻辑线程上，直接调。</li>
 * </ul>
 *
 * <p><b>写出顺序</b>：处理器内部的推送经 {@link DirectLink#send} 立刻写出；直连面在处理器返回之后才写应答（R2）。收尾时房间先摘槽、
 * 再 {@link DirectLink#closeGracefully}（R3）。回合结算一律由回合计时器发起，不在上行方法里发生，所以促成它的应答先到、139 后到；
 * 只有投降通过会在处理器里收尾并删房（R8）：实现必须在收尾之前填完应答、之后不再碰房间。
 *
 * <p><b>身份</b>：直连上行的 {@code playerId} 一律来自已验证的票据（直连面传入），请求体里没有、也不信任 player_id；房间按请求体里的
 * {@code battle_id} 查。业务错误一律放在应答的 {@code error_message} 里（成功时<b>不填</b>，应答体 0 字节），方法本身不因业务原因抛异常。
 *
 * <p><b>关直连的原因</b>（{@code BattleMetrics.Disconnect}，计入 {@code game_battle_disconnects_total}）：重连顶替 {@code REPLACED}
 * （{@link DirectLink#closeNow}）；{@link #abortAll} 的 {@code SHUTDOWN}；其余（收尾、整场期限、销毁、退出观战、观众被清退、幂等重签失败摘除）
 * 一律 {@code BATTLE_CLOSED}（{@link DirectLink#closeGracefully}）。
 *
 * <p><b>指标</b>：房间实现负责计 {@code room_creates}（除 {@code NOT_ALLOCATABLE}，那是控制面计的）、{@code room_ends}、{@code fingerprint_mismatch}、
 * {@code rounds}、{@code round_resolve}、{@code pushes}、{@code tickets}、{@code observer_reclaimed}；{@link #roomCount()} 由装配方绑定到 {@code BattleMetrics#bindRooms}。
 */
public interface BattleRoomService {
    /** 每次直连上行重核原连接和原操作；关闭排队尚未执行也不能使用被替换的槽。 */
    default boolean currentDirect(com.game.proto.BattleTicketPayload payload,DirectLink link){return false;}
    default com.game.proto.QueryObserverResponse queryObserver(com.game.proto.QueryObserverRequest request){return com.game.proto.QueryObserverResponse.getDefaultInstance();}
    /** 已验签的完整票据；生产实现还须核当前观战操作，不能把旧票换成同角色新槽。 */
    default OptionalInt attachDirect(com.game.proto.BattleTicketPayload payload,DirectLink link){
        if(payload.getRole()==eBattleTicketRole.BATTLE_TICKET_ROLE_OBSERVER&&payload.getSpectatorOperationId().isEmpty())return OptionalInt.empty();
        return attachDirect(payload.getBattleId(),payload.getPlayerId(),payload.getRole(),link);
    }
    /** 固定执行实例内的房间存在性，只在逻辑线程查询。旧替身保守返回 false。 */
    default boolean containsBattle(long battleId){return false;}

    // ---------------------------------------------------------------- 控制面（逻辑线程）

    /**
     * 建房（§4.3.3 判定顺序、§4.3.4 插表后的副作用顺序）。{@code response.battle_id} 每条路径都回填。
     * 幂等命中 → 无 error_message、零副作用；拒绝（1005 / 1006 / 1002 / 1003）→ 零副作用（不插表、不触发 hooks、不装计时器、不推送、不发确认）。
     *
     * @param origin {@link RoomOrigin#DEV} 的房间永不投递结算与结果事件
     */
    CreateBattleResponse createBattle(CreateBattleRequest request, RoomOrigin origin);

    /**
     * 作废一间房（§4.7）：观众收 166 {ABORTED, ONGOING} 后关直连；参战者不收任何帧、只看到 FIN；不结算、不发结果事件。房间不在时幂等。
     * 带原建房操作（{@code placement_operation_id}）的活房间不销毁：它只由 match 的持久决定收尾。
     */
    void destroyBattle(DestroyBattleRequest request);

    /**
     * 停机作废全部房间（§4.7 AbortAllRooms）：先拷 id 再逐间处理，每间触发一次 onRemoved。调用方必须在<b>同一个</b>逻辑任务里先关准入闸。
     *
     * @param reason 日志用（如 {@code node_shutdown}）
     */
    void abortAll(String reason);

    /** 停服有界补交已算出的 SQL v1 原终局；在逻辑线程启动，调用方在逻辑线程外等待。 */
    default java.util.concurrent.CompletableFuture<ShutdownReport> beginShutdown(String reason,java.time.Duration budget){
        return java.util.concurrent.CompletableFuture.completedFuture(new ShutdownReport(java.util.List.of()));
    }

    /** 常规 PvE 房间自动装配类玩家怪物 AI 开关（缺省开启，支持 MMORPG_PVE_MONSTER_AI_ENABLED=0 关闭）。 */
    default void setAutoHumanLikePveAiEnabled(boolean enabled) {
    }

    /** 故障演练：新建房间成功、应答返回之前执行一次（幂等命中与拒绝都不到这里）；缺省什么都不做。 */
    default void setBeforeCreateBattleReply(java.util.function.LongConsumer action) {
    }

    /** 注入节点级可选异步 PvE LLM 慢脑导演（缺省 null = 纯本地快脑）。 */
    default void setPveLlmDirector(com.game.battle.ai.PveLlmDirector director) {
    }

    /** 预算耗尽只说明仍未知，不能伪造 COMPLETE/ABORT；保留原身份供 SQL 对账。 */
    record UnconfirmedOutcome(long battleId,String operationId,String instanceId,int failures,boolean inFlight) { }
    record ShutdownReport(java.util.List<UnconfirmedOutcome> unconfirmed){
        public ShutdownReport { unconfirmed=java.util.List.copyOf(unconfirmed); }
    }

    /** 补签票据（§2.6）：player 为 0 / 房间不在 / 非成员 → 1005；参战者优先；签不出 → 1003 且不带 assignment。 */
    IssueBattleTicketResponse issueBattleTicket(IssueBattleTicketRequest request);

    /**
     * 登记观众（§5.5，Q1 放进 6.2）：判定顺序 1004 → 1005 → 1005 → 幂等重签 / 重推 → 房间可见性不是 PUBLIC 回 1005（第二道闸；
     * 可见性随建房原件冻结，不回 1004）→ 满员码 {@code MatchErrorTip.kMatchSpectateFull}（每房满 20，或全节点已登记观众席达到
     * {@code RoomDependencies.observerSeatQuota}；拒绝留墓碑，同一原操作迟到的 Add 有空位后也不准入）→ 新观众签票、登记、推 177。
     * 新登记起算 {@code RoomConstants.OBSERVER_ATTACH_GRACE_MS}：到期仍未建直连即回收座位（不推 166）；幂等重试与补签票不延长。
     */
    AddObserverResponse addObserver(AddObserverRequest request);

    /** 原UUID/固定实例取消：先写管理器墓碑，再清原操作槽；房间不存在也留墓碑，未知不回成功证明。 */
    RemoveObserverResponse removeObserver(RemoveObserverRequest request);

    /**
     * 观战中继（mmorpg battle-spectate-tiered-fanout.md §15.4、§15.7）：校验 {@code target_instance_id} 是本实例（否则 1005）→ 房间存在（否则 1004）→ 房间公开（否则 1005）后，
     * 幂等地打开本场的中继开关（只升不降），第一次打开时发布一帧 STATE；回本实例 UUID 与战斗期限。开关打开后每回合把观众版 158 发布一次，
     * 收尾发布 166。旧替身回 1003。
     */
    default com.game.proto.AttachRelayGateResponse attachRelayGate(com.game.proto.AttachRelayGateRequest request) {
        return com.game.proto.AttachRelayGateResponse.newBuilder().setErrorMessage(com.game.proto.TipInfoMessage.newBuilder()
                .setId(com.game.table.CommonErrorTip.common_error.kServiceUnavailable_VALUE)).build();
    }

    /** 升全服广播：Java 版与中继同一个开关（见 {@link #attachRelayGate}），校验与回包同它。 */
    default com.game.proto.PromoteSpectateBroadcastResponse promoteSpectateBroadcast(com.game.proto.PromoteSpectateBroadcastRequest request) {
        return com.game.proto.PromoteSpectateBroadcastResponse.newBuilder().setErrorMessage(com.game.proto.TipInfoMessage.newBuilder()
                .setId(com.game.table.CommonErrorTip.common_error.kServiceUnavailable_VALUE)).build();
    }

    // ---------------------------------------------------------------- 直连面（逻辑线程）

    /**
     * 握手第 5 步：挂接直连（§3.4、R7）。房间存在、且该玩家<b>按票上的角色</b>在对应名单上（参战票只认参战名单、观众票只认观众名单）才成功。
     * 同一玩家已有直连时先把旧的移出槽并 {@link DirectLink#closeNow}（不给旧连接发任何帧），再放入新的。
     * <b>不得</b>经 {@code link} 写任何帧（握手应答必须是直连上的第一帧，R1）。
     *
     * @return 成功时返回该玩家在快照路由里的大厅会话号（只进日志）；失败时 empty（直连面回 {@code battle not found or player not in this battle}）
     */
    OptionalInt attachDirect(long battleId, long playerId, eBattleTicketRole role, DirectLink link);

    /**
     * 握手成功、应答已写出之后调用（R1、O2）：只对观众推 161 {@code SpectateStateS2C} 首帧（观众数 = 有活直连的观众数，登记了未连上、
     * 断线在宽限里的不算），参战者什么也不推。
     */
    void onDirectVerified(long battleId, long playerId, eBattleTicketRole role);

    /**
     * 已验证的直连断开（直连面的 {@code channelInactive}）：只在槽里仍是<b>同一个</b> {@code link}（引用相等）时摘除；
     * 房间已不在或槽里已是别的连接时什么也不做（R7）。摘掉的是观众的槽、且他仍在观众名单上时，起算
     * {@code RoomConstants.OBSERVER_RECONNECT_GRACE_MS} 的重连宽限：宽限内重连由 {@link #attachDirect} 撤销计时器；到期仍未重连即回收座位
     * （墓碑先写，不推 166，计 {@code observer_reclaimed}）。
     */
    void detachDirect(long battleId, long playerId, DirectLink link);

    /**
     * 149 提交行动（§5.2）：1012 → 1005（房间不在）→ 1005（非参战者，观众也算）→ 引擎 tip 原样（0 兜底成 1005）→ 收下并重排开打时刻：
     * 指令齐了就在收集阶段开始时开打（已经开始则马上），没齐等到截止。成功时 error_message 不填（应答体 0 字节）。
     */
    SubmitBattleActionResponse submit(long playerId, SubmitBattleActionRequest request);

    /**
     * 140 补拉状态（§5.3）：房间不在 / player 为 0 / 既不是参战者也不是观众 → 默认值（battle_id = 0，0 字节，不回错误码）；
     * 否则返回<b>已按视角裁剪</b>的快照（参战者：只留本人与本人宝宝的冷却 + self_items；观众：全清冷却、无 self_items）。
     */
    BattleStateS2C getState(long playerId, GetBattleStateRequest request);

    /**
     * 162 自动战斗开关（§5.4）：1012 → 1005 → 1005（观众不能切）→ 引擎 tip（成功码 1000）→ 开启时把本人与宝宝当前的指令存成自动指令、
     * 关闭时删掉 → 重排开打时刻（同 {@link #submit}，本回合的三个时刻不变）。成功时 error_message 不填，回填本回合的窗口与本人的自动指令。
     */
    SetAutoBattleResponse setAuto(long playerId, SetAutoBattleRequest request);

    /**
     * 165 退出观战（§5.5）：房间不在、不是观众都回成功；是观众则移出名单并 {@link DirectLink#closeGracefully}（应答写出之后才 FIN，O8）。
     * 不推 166。
     */
    StopWatchBattleResponse stopWatch(long playerId, StopWatchBattleRequest request);

    /** 479 PVP 延迟投降 / 表决（第 5 回合解锁；表决状态仅同队可见）。 */
    SurrenderBattleResponse surrender(long playerId, SurrenderBattleRequest request);

    /** 504 论剑 V3 战前 15 秒明牌变阵提交（换赛季印 / 换首发灵宠 / 锁定；仅同队同步）。 */
    default UpdateBattlePrepResponse updateBattlePrep(long playerId, UpdateBattlePrepRequest request) {
        return UpdateBattlePrepResponse.newBuilder()
                .setErrorMessage(com.game.proto.TipInfoMessage.newBuilder()
                        .setId(com.game.table.CommonErrorTip.common_error.kServiceUnavailable_VALUE))
                .build();
    }

    /** 532 论剑 V4 队内一键战术标点提交（零文字战术信号；严格仅向同队推送）。 */
    default SendBattlePingResponse sendBattlePing(long playerId, SendBattlePingRequest request) {
        return SendBattlePingResponse.newBuilder()
                .setErrorMessage(com.game.proto.TipInfoMessage.newBuilder()
                        .setId(com.game.table.CommonErrorTip.common_error.kServiceUnavailable_VALUE))
                .build();
    }

    // ---------------------------------------------------------------- 任意线程

    /** 当前房间数（房间表 hooks 维护的原子量；目录发布与指标从别的线程读）。 */
    int roomCount();

    /** 本 battle 节点进程实例 id（不可变，dev 管理接口补全 {@code target_instance_id} 时读）。 */
    default String instanceId() {
        return "";
    }
}
