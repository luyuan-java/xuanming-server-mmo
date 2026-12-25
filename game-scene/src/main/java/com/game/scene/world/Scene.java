package com.game.scene.world;

import com.game.proto.SceneInfoComp;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一个场景实例：主世界的一条频道，或批次 5.3 起节点自有的镜像 / 副本实例（{@link #kind()}，dungeon-mirror-spec §6.4）。只在场景逻辑线程上读写。
 *
 * <p><b>种类</b>：频道（{@link SceneKind#WORLD}）按频道计划建；实例（{@link SceneKind#MIRROR} / {@link SceneKind#DUNGEON}）不在计划里，
 * 按地图选频道、计划外排空、频道指标都不碰它们（R1–R4），只能按 scene_id 进入。镜像的配置号就是源频道的世界地图，所以凡是「按配置号挑场景」
 * 的地方都必须先看种类。
 *
 * <p>玩家按进场顺序保存（帧内外推与属性同步按这个顺序遍历，结果可复现）；视野由本场景的 {@link ViewIndex} 维护。
 * 玩家的进出与位置变化只能经本类（{@link #add} / {@link #remove} / {@link #relocate} / {@link #teleport}），格子与兴趣列表才不会与位置脱节。
 *
 * <p><b>频道状态</b>（批次 5.1，scene-channels-spec §4.10.2）：承载中 / 排空中，由 {@link SceneWorld#applyChannelPlan} 按频道计划切换。
 * 排空中的场景不接受显式进入（63 指定它回 3023，D11）、不被组队跟随跟进（§4.13）、进场加载完成时改进兄弟频道（§4.10.4），
 * 在场玩家由 {@link SceneWorld#drainStep} 同节点改派，空了即销毁（对应基线 C++ DestroyScene 的「先排空再销毁」，
 * cpp/nodes/scene/handler/grpc/scene_node_service.cpp:68-125）。
 *
 * <p><b>实例的生命周期</b>（批次 5.3，dungeon-mirror-spec §6.10、§6.11）：排空的原因见 {@link DrainCause}——实例空置满超时进入回收宽限（IDLE，
 * 宽限内有在途进场到达即复活）、源频道销毁后级联（CASCADE）、管理口显式销毁（ADMIN）；空置起点 {@link #emptySinceNanos()} 由
 * {@link SceneWorld} 在人数变化与每秒维护时更新。
 */
public final class Scene {

    private final long sceneId;
    private final int configId;
    /**
     * 进场时整体拷给客户端（79 的 scene_info）。主世界频道 mirror / dungeon 为 0、creators 为空；构造收完整的 {@link SceneInfoComp}
     * （同基线 HandleCreateScene 挂的 SceneInfoComp，scene_node_service.cpp:39-52），5.3 的副本 / 镜像从这里填。
     */
    private final SceneInfoComp info;
    private final SceneKind kind;
    /** 镜像的源（同节点上的主世界频道）；其它种类为 0。 */
    private final long sourceSceneId;
    private final Map<Long, ScenePlayer> players = new LinkedHashMap<>();
    /** 只读视图建一次复用：帧内每帧要遍历两遍（外推、属性同步），不为每次遍历新建包装对象。 */
    private final Collection<ScenePlayer> playersView = Collections.unmodifiableCollection(players.values());
    private final ViewIndex view = new ViewIndex();
    /**
     * 本场景里的战斗交手（互相关注与脱战计时）。大世界实时技能眼下只放得到自己身上，扣血与治疗没有产生方，所以还没人登记；
     * 接上实时命中时经它登记（{@code docs/design/architecture.md} §4.9 的接入条件第 3 条）。
     */
    private final CombatEngagementTracker engagements = new CombatEngagementTracker();
    private boolean draining;
    /** 为什么在排空中（不在排空中为 {@link DrainCause#NONE}）。 */
    private DrainCause drainCause = DrainCause.NONE;
    /** 进入排空的单调时刻（纳秒；回收宽限据此计）。不在排空中无意义。 */
    private long drainingSinceNanos;
    /**
     * 实例最近一次变空（或创建）的单调时刻（纳秒）；有人在场或有指向它的在途进场时为 {@link #NOT_EMPTY}。只对实例有意义（频道不回收）。
     */
    private long emptySinceNanos = NOT_EMPTY;

    /** {@link #emptySinceNanos()} 的「不空」取值（单调时钟可以取任意值，所以不用 0 作哨兵）。 */
    static final long NOT_EMPTY = Long.MIN_VALUE;

    /** 主世界频道。@param info scene_id 与 scene_config_id 都非 0（调用方校验） */
    Scene(SceneInfoComp info) {
        this(info, SceneKind.WORLD, 0);
    }

    /**
     * @param info          scene_id 与 scene_config_id 都非 0（调用方校验）
     * @param kind          种类
     * @param sourceSceneId 镜像必须非 0（源频道），其它种类必须为 0
     */
    Scene(SceneInfoComp info, SceneKind kind, long sourceSceneId) {
        if ((kind == SceneKind.MIRROR) != (sourceSceneId != 0)) {
            throw new IllegalArgumentException("镜像必须带源、其它种类不能带源 kind=" + kind + " source="
                    + Long.toUnsignedString(sourceSceneId));
        }
        this.sceneId = info.getSceneId();
        this.configId = info.getSceneConfigId();
        this.info = info;
        this.kind = kind;
        this.sourceSceneId = sourceSceneId;
    }

    public long sceneId() {
        return sceneId;
    }

    public int configId() {
        return configId;
    }

    public SceneKind kind() {
        return kind;
    }

    /** 是不是主世界频道（按地图选频道、计划外排空、频道指标只认它）。 */
    public boolean isWorldChannel() {
        return kind == SceneKind.WORLD;
    }

    /** 镜像的源频道 scene_id；其它种类为 0。 */
    public long sourceSceneId() {
        return sourceSceneId;
    }

    public SceneInfoComp info() {
        return info;
    }

    public int playerCount() {
        return players.size();
    }

    /** 是否在排空中（逻辑线程）。 */
    public boolean draining() {
        return draining;
    }

    /** 为什么在排空中；不在排空中为 {@link DrainCause#NONE}。 */
    public DrainCause drainCause() {
        return drainCause;
    }

    long drainingSinceNanos() {
        return drainingSinceNanos;
    }

    /**
     * 频道计划的排空 / 改回承载中（5.1 的入口，原因记 {@link DrainCause#PLAN}；已在排空中的不改原因与起点）。
     * 单测也用它直接把场景置为排空中。
     */
    void setDraining(boolean draining) {
        if (draining) {
            if (!this.draining) {
                beginDrain(DrainCause.PLAN, 0);
            }
        } else {
            stopDraining();
        }
    }

    /** 进入排空（或改换排空原因，例如回收宽限中的镜像因源销毁转级联）：起点记为 {@code nowNanos}。 */
    void beginDrain(DrainCause cause, long nowNanos) {
        if (cause == DrainCause.NONE) {
            throw new IllegalArgumentException("排空原因不能是 NONE");
        }
        this.draining = true;
        this.drainCause = cause;
        this.drainingSinceNanos = nowNanos;
    }

    /** 改回承载中（计划改回 / 回收宽限中复活）。 */
    void stopDraining() {
        this.draining = false;
        this.drainCause = DrainCause.NONE;
        this.drainingSinceNanos = 0;
    }

    /** 实例最近一次变空的单调时刻；不空为 {@link #NOT_EMPTY}。 */
    long emptySinceNanos() {
        return emptySinceNanos;
    }

    boolean emptySinceKnown() {
        return emptySinceNanos != NOT_EMPTY;
    }

    void markEmptySince(long nowNanos) {
        this.emptySinceNanos = nowNanos;
    }

    void markOccupied() {
        this.emptySinceNanos = NOT_EMPTY;
    }

    /** 镜像的创建者（{@code creators} 里的键；79 / 31 原样带出，不做准入，同基线）。 */
    boolean createdBy(long playerId) {
        return info.getCreatorsMap().containsKey(playerId);
    }

    /** 本场景的玩家（只读、按进场顺序）。遍历期间不得进出场景（外推与同步都不会）。 */
    Collection<ScenePlayer> players() {
        return playersView;
    }

    /** 玩家进入本场景（位置已定）：登记并按当前位置建立视野。返回双方各自新看见了谁。 */
    ViewIndex.Entered add(ScenePlayer player) {
        players.put(player.playerId(), player);
        return view.enter(player);
    }

    /** 刚从这里让出归属的人回到原处；{@code stillShowing} 是客户端还显示着他的人，见 {@link ViewIndex#enter(ScenePlayer, Collection)}。 */
    ViewIndex.Entered add(ScenePlayer player, Collection<ScenePlayer> stillShowing) {
        players.put(player.playerId(), player);
        return view.enter(player, stillShowing);
    }

    /** 玩家离开本场景：从视野里彻底清掉。返回离开前看得见它的玩家（51 的收件人）。不在本场景返回空列表。 */
    List<ScenePlayer> remove(ScenePlayer player) {
        if (!players.remove(player.playerId(), player)) {
            return List.of();
        }
        List<ScenePlayer> watchers = view.leave(player);
        engagements.onEntityDied(player, view, null); // 离场同死亡：立即结束交手；视野关系上一行已清，这里只剩登记
        return watchers;
    }

    /**
     * 本场景内玩家的位置变化（移动输入、外推）：更新坐标与格子，之后的视野刷新重新判定它。
     * 非有限坐标是上游校验的漏洞（移动输入在裁决前已丢弃）：抛 {@link IllegalArgumentException}，位置保持原样——
     * 先检查再写，NaN / ±Inf 不会进 Transform、66、137 与写回。
     */
    void relocate(ScenePlayer player, Vec3 position) {
        if (!position.isFinite()) {
            throw new IllegalArgumentException("位置必须有限 player=" + player.playerId() + " position=" + position);
        }
        player.setPosition(position);
        view.moved(player);
    }

    /** 同场景瞬移：先校验全部前置再动位置，同步重建视野，玩家表与人数保持不变。 */
    ViewIndex.Reentered teleport(ScenePlayer player, Vec3 target) {
        if (!target.isFinite()) throw new IllegalArgumentException("瞬移目标必须有限: " + target);
        if (players.get(player.playerId()) != player) throw new IllegalStateException("玩家不在本场景");
        player.setPosition(target);
        return view.reenter(player);
    }

    /** 本帧的视野刷新：重判位置变过的玩家（节奏见 {@link ViewIndex}），变化记进 {@code out}。 */
    void refreshViews(ViewChanges out) {
        view.refresh(out);
    }

    /** 服务器压力给的每人最多显示人数（{@link AoiLoadMonitor#serverCapacity()}）；没变化什么都不做。返回裁掉的条数。 */
    int applyServerCapacity(int serverCapacity, ViewChanges out) {
        return view.setEffectiveCapacity(serverCapacity, out);
    }

    /** 本帧的脱战计时：到时的交手撤销双方关注，变化记进 {@code out}。 */
    void tickEngagements(long nowMs, ViewChanges out) {
        engagements.tickDecay(nowMs, view, out);
    }

    CombatEngagementTracker engagements() {
        return engagements;
    }

    /** 成员关系刷新后立即补齐双向兴趣，容量与距离仍由同一个索引裁决。 */
    void refreshTeamView(ScenePlayer player, ViewChanges out) {
        view.refreshTeam(player, out);
    }

    /** 看得见 {@code player} 的玩家（只读）。 */
    Set<ScenePlayer> watchers(ScenePlayer player) {
        return view.watchers(player);
    }

    /** {@code player} 看得见的玩家（只读）。 */
    Set<ScenePlayer> watching(ScenePlayer player) {
        return view.watching(player);
    }

    void clear() {
        players.clear();
        view.clear();
    }
}
