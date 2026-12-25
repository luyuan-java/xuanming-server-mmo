package com.game.scene.team;

import com.game.proto.Rotation;
import com.game.proto.TeamFollowStateS2C;
import com.game.proto.TeamFollowStopReason;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.metrics.SceneMetrics.TeamFollowEvent;
import com.game.scene.metrics.SceneMetrics.TeamFollowPlacement;
import com.game.scene.metrics.SceneMetrics.TeleportReason;
import com.game.scene.metrics.SceneMetrics.TeleportResult;
import com.game.scene.skill.SkillService;
import com.game.scene.world.CurrentMapNavigation;
import com.game.scene.world.Scene;
import com.game.scene.world.SceneNavigation;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.scene.world.Vec3;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 服务器驱动组队跟随的运行时协调器（对齐 C++ {@code TeamFollowSystem}，单逻辑线程独占；流程见
 * {@code docs/design/afk-follow-ws-and-clockcheck.md} §8）。
 *
 * <ul>
 *   <li>最后一名随从离开 / 暂离 / 被踢后立即回收空队形，不留 0 随从队长每帧喂轨迹；</li>
 *   <li>离线托管实体（已摘除活会话）照常在队形内推进走位，发给本人的消息静默跳过；</li>
 *   <li>与 {@link SkillService} 状态互斥表联动：接上时置 {@code STATE_TEAM_FOLLOW}，被施法 / 进入战斗打断时经退出钩子退跟。</li>
 * </ul>
 */
public final class TeamFollowCoordinator {

    private static final Logger log = LoggerFactory.getLogger(TeamFollowCoordinator.class);

    /** 加入时离队长走过的路不超过这个水平距离（米），就地接上，不挪人。 */
    static final double SNAP_TO_TRAIL_RADIUS = 0.75;
    /** 加入时走到队尾的路超过这么长（米）就直接放进槽位：能走的前提是两人相距不超过 24，绕到两倍以上说明中间隔着墙。 */
    static final double MAX_APPROACH_PATH = 48.0;
    /** 寻路终点离队尾超过它（米）说明走不到，不能拿直线把它连到队尾。 */
    static final double APPROACH_END_TOLERANCE = 0.5;
    /** 队长一帧挪了这么远（米）就不是走过去的（被瞬移、被拉回远处），轨迹从新位置重来。正常行走一帧不到 0.5。 */
    static final double MAX_LEADER_JUMP = 4.0;
    /** 队长正在离开本节点时，原来跟着他的人最多等这么久。 */
    static final long AWAIT_LEADER_NANOS = TimeUnit.SECONDS.toNanos(90);

    private static final class FormationEntry {
        TeamFollowFormation formation;
        final long teamId;
        final long sceneId;

        FormationEntry(TeamFollowFormation formation, long teamId, long sceneId) {
            this.formation = formation;
            this.teamId = teamId;
            this.sceneId = sceneId;
        }
    }

    /** 被带着走的人，以及旁人手里他的最后一条移动广播。 */
    private static final class FollowerEntry {
        final long leaderPlayerId;
        boolean broadcastMoving;
        double broadcastVx;
        double broadcastVy;
        long broadcastFrame;

        FollowerEntry(long leaderPlayerId, long frame) {
            this.leaderPlayerId = leaderPlayerId;
            this.broadcastFrame = frame;
        }

        void broadcast(boolean moving, double vx, double vy, long frame) {
            broadcastMoving = moving;
            broadcastVx = vx;
            broadcastVy = vy;
            broadcastFrame = frame;
        }
    }

    private record AwaitedLeader(long leaderPlayerId, long deadlineNanos) {
    }

    private final SceneMetrics metrics;
    private final Map<Long, FormationEntry> formations = new HashMap<>();
    private final Map<Long, FollowerEntry> followers = new HashMap<>();
    private final Set<Long> followIntents = new HashSet<>();
    private final Map<Long, Integer> joinSeqs = new HashMap<>();
    private final Map<Long, TeamFollowFormation.Style> formationStyles = new HashMap<>();
    /** 随从 → 他在等去留的队长（队形因为队长正在离开本节点而解散）。 */
    private final Map<Long, AwaitedLeader> awaitedLeaders = new HashMap<>();
    private SkillService skills;

    public TeamFollowCoordinator(SceneMetrics metrics) {
        this.metrics = metrics;
    }

    public void attachSkills(SkillService skills) {
        this.skills = skills;
    }

    public boolean isDriven(long playerId) {
        return followers.containsKey(playerId);
    }

    public boolean isDriven(ScenePlayer player) {
        return player != null && followers.containsKey(player.playerId());
    }

    public boolean wantsFollow(long playerId) {
        return followIntents.contains(playerId);
    }

    public int activeFormationCount() {
        return formations.size();
    }

    public void rememberJoinSeq(long playerId, int joinSeq) {
        joinSeqs.put(playerId, joinSeq);
    }

    /** 记录队长/队伍的跑图跟随阵型样式；若该玩家当前正领队则实时切换队形样式。 */
    public void rememberFormationStyle(long playerId, TeamFollowFormation.Style style) {
        TeamFollowFormation.Style effective = style == null ? TeamFollowFormation.Style.COLUMN : style;
        formationStyles.put(playerId, effective);
        FormationEntry active = formations.get(playerId);
        if (active != null) {
            active.formation.setStyle(effective);
        }
    }

    /** 声明跟随（follow=true）或暂离（follow=false，立即退跟并通知客户端）。 */
    public void setFollowIntent(SceneWorld world, ScenePlayer player, boolean follow) {
        if (player == null) {
            return;
        }
        if (follow) {
            followIntents.add(player.playerId());
            return;
        }
        followIntents.remove(player.playerId());
        awaitedLeaders.remove(player.playerId());
        detach(world, player, TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEFT_FOLLOW);
    }

    /** 尝试将 {@code follower} 接到 {@code leader} 身后进入服务器驱动；成功返回 true。 */
    public boolean tryAttach(SceneWorld world, ScenePlayer follower, ScenePlayer leader, boolean walkAllowed) {
        if (follower == null || leader == null || follower == leader || !wantsFollow(follower.playerId())) {
            return false;
        }
        if (follower.scene() == null || leader.scene() == null || follower.scene() != leader.scene()) {
            return false;
        }
        long teamId = leader.teamId();
        if (teamId == 0 || follower.teamId() != teamId) {
            return false;
        }
        if (isLeavingNode(follower) || isLeavingNode(leader)) {
            return false;
        }
        // 行为互斥表：还在「战斗」的不接上（一个包都还没动，零副作用）
        if (skills != null && !skills.canJoinFollow(follower)) {
            return false;
        }
        long followerId = follower.playerId();
        long leaderId = leader.playerId();
        // 已接在同一队长身后：幂等补推状态通知
        FollowerEntry existing = followers.get(followerId);
        if (existing != null && existing.leaderPlayerId == leaderId) {
            FormationEntry entry = formations.get(leaderId);
            if (entry != null) {
                OptionalInt rank = entry.formation.rankOf(followerId);
                if (rank.isPresent()) {
                    sendFollowState(world, follower, true, leader.entity(), rank.getAsInt() + 1,
                            TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_UNSPECIFIED);
                    return true;
                }
            }
        }

        detach(world, follower, TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEADER_CHANGED);
        dissolveFormation(world, followerId, TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEADER_CHANGED);
        detach(world, leader, TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_BECAME_LEADER);

        FormationEntry comp = formations.get(leaderId);
        if (comp != null && (comp.teamId != teamId || comp.sceneId != leader.scene().sceneId())) {
            dissolveFormation(world, leaderId, TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEADER_CHANGED);
            comp = null;
        }
        if (comp == null) {
            TeamFollowFormation.Style style = formationStyles.getOrDefault(leaderId, TeamFollowFormation.Style.COLUMN);
            comp = new FormationEntry(new TeamFollowFormation(leader.position(), TeamFollowFormation.DEFAULT_SPACING, style),
                    teamId, leader.scene().sceneId());
            formations.put(leaderId, comp);
        }
        if (comp.formation.members().size() >= TeamFollowFormation.MAX_MEMBERS) {
            metrics.teamFollowEvent(TeamFollowEvent.SKIPPED_FORMATION_FULL);
            log.warn("[TeamFollow] metric=team_follow_skipped reason=formation_full player_id={} leader_id={}",
                    Long.toUnsignedString(followerId), Long.toUnsignedString(leaderId));
            return false;
        }

        // 已经重新接上：不再等上一个队长的去留
        awaitedLeaders.remove(followerId);
        if (!placeMember(world, leader, comp, follower, walkAllowed)) {
            if (comp.formation.isEmpty()) {
                formations.remove(leaderId);
            }
            return false;
        }
        if (skills != null) {
            skills.tryPerformAction(world, follower, SkillService.ACTION_JOIN_FOLLOW, SkillService.STATE_TEAM_FOLLOW);
        }
        return true;
    }

    /** 停止驱动指定队员；若其所属队形变空则立即回收队形。 */
    public void detach(SceneWorld world, ScenePlayer follower, TeamFollowStopReason reason) {
        if (follower == null) {
            return;
        }
        long followerId = follower.playerId();
        FollowerEntry driven = followers.get(followerId);
        if (driven == null) {
            return;
        }
        FormationEntry comp = formations.get(driven.leaderPlayerId);
        if (comp != null) {
            comp.formation.remove(followerId);
            if (comp.formation.isEmpty()) {
                formations.remove(driven.leaderPlayerId);
            }
        }
        releaseFollower(world, follower, reason);
    }

    public void onTeamChanged(SceneWorld world, ScenePlayer player) {
        if (player == null) {
            return;
        }
        detach(world, player, TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_TEAM_CHANGED);
        dissolveFormation(world, player.playerId(), TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEADER_CHANGED);
    }

    public void onBecameLeader(SceneWorld world, ScenePlayer player) {
        detach(world, player, TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_BECAME_LEADER);
    }

    public void onNotLeader(SceneWorld world, ScenePlayer player) {
        if (player != null) {
            dissolveFormation(world, player.playerId(), TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEADER_CHANGED);
        }
    }

    /** 玩家彻底离开节点时清理其意图、随从状态与所领导的队形；原来跟着他的人在下一帧再查一次跟随。 */
    public void onPlayerRemoved(SceneWorld world, ScenePlayer player) {
        if (player == null) {
            return;
        }
        long id = player.playerId();
        followIntents.remove(id);
        awaitedLeaders.remove(id);
        joinSeqs.remove(id);
        formationStyles.remove(id);
        detach(world, player, TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEAVING);
        dissolveFormation(world, id, TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEADER_GONE);
    }

    /** 每逻辑帧调用（紧随外推之后，读的是队长这一帧的最终位置）：推进所有队形，再看等着的队长有没有结论。 */
    public void tick(SceneWorld world, double deltaSeconds, long currentFrame) {
        for (long leaderId : List.copyOf(formations.keySet())) {
            tickFormation(world, leaderId, deltaSeconds, currentFrame);
        }
        releaseOrphans(world);
        followAfterLeaderSettled(world);
    }

    private void tickFormation(SceneWorld world, long leaderId, double deltaSeconds, long currentFrame) {
        FormationEntry comp = formations.get(leaderId);
        if (comp == null) {
            return;
        }
        ScenePlayer leader = world.playerById(leaderId);
        TeamFollowStopReason dissolveReason = formationStopReason(leader, comp);
        if (dissolveReason != null) {
            dissolveFormation(world, leaderId, dissolveReason);
            return;
        }
        // 同一队形这一帧的移动合成一批发出，每个接收者只收一条
        List<ScenePlayer> moves = new ArrayList<>(TeamFollowFormation.MAX_MEMBERS);
        if (leader.inBattle()) {
            // 整队原地不动，战后接着走，不用重新排队；进战那一刻还在走的补一条停步
            for (TeamFollowFormation.Member m : comp.formation.members()) {
                ScenePlayer f = world.playerById(m.playerId);
                FollowerEntry d = followers.get(m.playerId);
                if (f != null && d != null && stopMotion(f, d, currentFrame)) {
                    moves.add(f);
                }
            }
            world.broadcastTeamFollowMoves(moves);
            return;
        }
        for (TeamFollowFormation.Member m : List.copyOf(comp.formation.members())) {
            TeamFollowStopReason memberReason = memberStopReason(world.playerById(m.playerId), leaderId, comp);
            if (memberReason != null) {
                comp.formation.remove(m.playerId);
                releaseFromLeader(world, m.playerId, leaderId, memberReason);
            }
        }
        if (comp.formation.isEmpty()) {
            formations.remove(leaderId);
            return;
        }
        Vec3 leaderPos = leader.position();
        if (TeamFollowTrail.horizontalDistance(comp.formation.trail().head(), leaderPos) > MAX_LEADER_JUMP) {
            restartFormation(world, leader, comp, currentFrame, moves);
            world.broadcastTeamFollowMoves(moves);
            if (comp.formation.isEmpty()) {
                formations.remove(leaderId);
            }
            return;
        }
        for (TeamFollowFormation.Member m : comp.formation.members()) {
            ScenePlayer f = world.playerById(m.playerId);
            m.suspended = f == null || f.inBattle();
        }
        for (TeamFollowFormation.Step step : comp.formation.tick(leaderPos, deltaSeconds, walkableIn(world, leader))) {
            ScenePlayer f = world.playerById(step.playerId());
            FollowerEntry d = followers.get(step.playerId());
            if (f == null || d == null) {
                continue;
            }
            if (step.suspended()) {
                if (stopMotion(f, d, currentFrame)) {
                    moves.add(f);
                }
            } else if (step.placed()) {
                metrics.teamFollowEvent(TeamFollowEvent.PLACED_FELL_BEHIND);
                log.info("[TeamFollow] metric=team_follow_placed reason=fell_behind player_id={} leader_id={}",
                        Long.toUnsignedString(step.playerId()), Long.toUnsignedString(leaderId));
                if (!teleportIntoSlot(world, f, d, leader, step.position())) {
                    detach(world, f, TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEFT_FOLLOW);
                }
            } else if (!applyWalkStep(world, f, d, step, deltaSeconds, currentFrame, moves)) {
                detach(world, f, TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEFT_FOLLOW);
            }
        }
        world.broadcastTeamFollowMoves(moves);
    }

    /** 兜底：身上挂着驱动、队形却不在了（或名单里没有他）的摘掉，否则他的客户端一直不能自己走。 */
    private void releaseOrphans(SceneWorld world) {
        List<Long> orphans = null;
        for (Map.Entry<Long, FollowerEntry> entry : followers.entrySet()) {
            FormationEntry comp = formations.get(entry.getValue().leaderPlayerId);
            if (comp == null || comp.formation.find(entry.getKey()) == null) {
                if (orphans == null) {
                    orphans = new ArrayList<>();
                }
                orphans.add(entry.getKey());
            }
        }
        if (orphans != null) {
            for (long orphanId : orphans) {
                releaseFromLeader(world, orphanId, followers.get(orphanId).leaderPlayerId,
                        TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEADER_GONE);
            }
        }
    }

    /**
     * 队长已不在本节点（交出去了、退出了），或者还在但不再冻结（交出没成、原地解冻），就算有了结论：原来跟着他的人再查一次跟随，
     * 去他的新位置，或在原地重新接上。
     */
    private void followAfterLeaderSettled(SceneWorld world) {
        if (awaitedLeaders.isEmpty()) {
            return;
        }
        List<ScenePlayer> settled = new ArrayList<>();
        for (Iterator<Map.Entry<Long, AwaitedLeader>> it = awaitedLeaders.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, AwaitedLeader> entry = it.next();
            long followerId = entry.getKey();
            AwaitedLeader awaited = entry.getValue();
            ScenePlayer leader = world.playerById(awaited.leaderPlayerId());
            if (leader != null && isLeavingNode(leader)) {
                if (world.nanoTime() - awaited.deadlineNanos() >= 0) {
                    it.remove();
                    metrics.teamFollowEvent(TeamFollowEvent.AWAIT_LEADER_EXPIRED);
                    log.info("[TeamFollow] metric=team_follow_await_leader_expired player_id={} leader_id={}",
                            Long.toUnsignedString(followerId), Long.toUnsignedString(awaited.leaderPlayerId()));
                }
                continue;
            }
            it.remove();
            ScenePlayer follower = world.playerById(followerId);
            if (follower != null && wantsFollow(followerId) && !isLeavingNode(follower)) {
                settled.add(follower);
            }
        }
        for (ScenePlayer follower : settled) {
            metrics.teamFollowEvent(TeamFollowEvent.RECHECK_LEADER_SETTLED);
            log.info("[PlayerTeam] metric=team_follow_recheck reason=leader_settled player_id={}",
                    Long.toUnsignedString(follower.playerId()));
            world.recheckTeamFollow(follower);
        }
    }

    /** 把 {@code follower} 放进队形；调用方已确认他不在名单里、队形没满。直接放进槽位被拒时返回 false，他也不再被驱动。 */
    private boolean placeMember(SceneWorld world, ScenePlayer leader, FormationEntry comp, ScenePlayer follower,
                                boolean walkAllowed) {
        long followerId = follower.playerId();
        long leaderId = leader.playerId();
        TeamFollowFormation formation = comp.formation;
        int joinSeq = joinSeqs.getOrDefault(followerId, 0);
        int rank = formation.rankFor(joinSeq, followerId);
        TeamFollowPlacement placement;
        TeamFollowFormation.Member member;
        Vec3 slot = null;
        OptionalDouble onTrail = formation.trail().nearestOdo(follower.position(), SNAP_TO_TRAIL_RADIUS);
        if (onTrail.isPresent()) {
            // 已经站在队长走过的路上（例如整队打完一场战斗）：原地接上，槽位靠前就沿路赶过去，靠后就等
            placement = TeamFollowPlacement.SNAP;
            member = new TeamFollowFormation.Member(followerId, joinSeq, onTrail.getAsDouble());
        } else if (walkAllowed && prependApproachPath(world, follower, formation, rank)) {
            // 到队尾的那段路已接在轨迹尾部，他自己就站在新的尾部
            placement = TeamFollowPlacement.WALK;
            member = new TeamFollowFormation.Member(followerId, joinSeq, formation.trail().tailOdo());
        } else {
            placement = TeamFollowPlacement.TELEPORT;
            member = new TeamFollowFormation.Member(followerId, joinSeq, formation.slotOdo(rank));
            slot = formation.placeInSlot(member, rank, walkableIn(world, leader));
        }
        formation.add(member);
        FollowerEntry driven = followers.get(followerId);
        if (driven == null || driven.leaderPlayerId != leaderId) {
            driven = new FollowerEntry(leaderId, world.currentFrame());
            followers.put(followerId, driven);
        }
        if (slot != null && !teleportIntoSlot(world, follower, driven, leader, slot)) {
            log.warn("[TeamFollow] placement rejected player_id={} leader_id={}", Long.toUnsignedString(followerId),
                    Long.toUnsignedString(leaderId));
            formation.remove(followerId);
            releaseFollower(world, follower, TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEFT_FOLLOW);
            return false;
        }
        sendFollowState(world, follower, true, leader.entity(), rank + 1,
                TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_UNSPECIFIED);
        metrics.teamFollowAttached(placement);
        log.info("[TeamFollow] metric=team_follow_attached placement={} player_id={} leader_id={} slot={} trail_points={}",
                placement, Long.toUnsignedString(followerId), Long.toUnsignedString(leaderId), rank + 1,
                formation.trail().pointCount());
        return true;
    }

    /** 剪掉谁都不需要的旧历史，寻路到队尾，把这段路接在轨迹尾部；走不过去返回 false。 */
    private static boolean prependApproachPath(SceneWorld world, ScenePlayer follower, TeamFollowFormation formation, int rank) {
        formation.trimTailForNewcomer(rank);
        TeamFollowTrail trail = formation.trail();
        List<Vec3> path = world.navigationFor(follower.scene()).findPath(follower.position(), trail.tail());
        if (path.isEmpty() || TeamFollowTrail.horizontalDistance(path.getLast(), trail.tail()) > APPROACH_END_TOLERANCE) {
            return false;
        }
        double length = 0;
        for (int i = 1; i < path.size(); i++) {
            length += TeamFollowTrail.horizontalDistance(path.get(i - 1), path.get(i));
        }
        if (length > MAX_APPROACH_PATH) {
            return false;
        }
        trail.prependPath(path);
        return true;
    }

    /** 队长不是走过去的：轨迹从他的新位置重来，全体按加入的规则重新落位。 */
    private void restartFormation(SceneWorld world, ScenePlayer leader, FormationEntry comp, long currentFrame,
                                  List<ScenePlayer> moves) {
        List<TeamFollowFormation.Member> old = comp.formation.members();
        Vec3 leaderPos = leader.position();
        comp.formation = new TeamFollowFormation(leaderPos, comp.formation.spacing(), comp.formation.style());
        for (TeamFollowFormation.Member m : old) {
            ScenePlayer f = world.playerById(m.playerId);
            FollowerEntry d = followers.get(m.playerId);
            if (f == null || d == null) {
                continue;
            }
            if (f.inBattle()) {
                // 战斗中的原地留名次，绝不在战斗中瞬移；战后下一帧直接放进槽位
                if (stopMotion(f, d, currentFrame)) {
                    moves.add(f);
                }
                TeamFollowFormation.Member held = new TeamFollowFormation.Member(m.playerId, m.joinSeq, 0.0);
                held.suspended = true;
                held.needsPlacement = true;
                comp.formation.add(held);
                continue;
            }
            placeMember(world, leader, comp, f,
                    TeamFollowTrail.horizontalDistance(f.position(), leaderPos) <= MAX_APPROACH_PATH * 0.5);
        }
        metrics.teamFollowEvent(TeamFollowEvent.RESTARTED);
        log.info("[TeamFollow] metric=team_follow_restarted leader_id={} members={}",
                Long.toUnsignedString(leader.playerId()), old.size());
    }

    /** 把一步走位写进位置与速度，按节流规则把要广播的登记进 {@code moves}；走不过去返回 false。 */
    private static boolean applyWalkStep(SceneWorld world, ScenePlayer follower, FollowerEntry driven,
                                         TeamFollowFormation.Step step, double deltaSeconds, long currentFrame,
                                         List<ScenePlayer> moves) {
        if (step.moved() <= 0.0 || deltaSeconds <= 0.0) {
            if (stopMotion(follower, driven, currentFrame)) {
                moves.add(follower);
            }
            return true;
        }
        Vec3 from = follower.position();
        Vec3 target = step.position();
        SceneNavigation navigation = world.navigationFor(follower.scene());
        if (navigation instanceof CurrentMapNavigation) {
            // 矩形掩码逐格严格，写位置前最后再验一次；侧翼走不通时往路上退由队形层决定，它要记住人实际站在哪。
            // 寻路网格在转角有舍入误差、会误报撞墙，而轨迹本来就是可走的，不再验
            SceneNavigation.Move move = navigation.trace(from, target);
            if (move.blocked()) {
                return false;
            }
            target = move.position();
        }
        double dx = target.x() - from.x();
        double dy = target.y() - from.y();
        double dz = target.z() - from.z();
        // 两帧之间被别处停过（断线保留进场清了速度）：旁人手里最后一条已经是「停」，这一帧当作重新起步立刻补发
        boolean stoppedElsewhere = driven.broadcastMoving && !follower.isMoving();

        world.relocateTeamFollower(follower, target);
        if (Math.hypot(dx, dy) > 1e-6) {
            follower.setRotation(Rotation.newBuilder().setZ(Math.toDegrees(Math.atan2(dy, dx))).build());
        }
        Vec3 velocity = new Vec3(dx / deltaSeconds, dy / deltaSeconds, dz / deltaSeconds);
        follower.setVelocity(velocity);
        follower.markTransformAndVelocityDirty();

        TeamFollowFormation.BroadcastState last = new TeamFollowFormation.BroadcastState(
                driven.broadcastMoving && !stoppedElsewhere, driven.broadcastVx, driven.broadcastVy);
        TeamFollowFormation.BroadcastState now = new TeamFollowFormation.BroadcastState(true, velocity.x(), velocity.y());
        if (TeamFollowFormation.shouldBroadcast(last, now, currentFrame - driven.broadcastFrame)) {
            driven.broadcast(true, velocity.x(), velocity.y(), currentFrame);
            moves.add(follower);
        }
        return true;
    }

    /** 停在原地；旁人手里最后一条还带着行走速度时返回 true，由调用方补一条停步。 */
    private static boolean stopMotion(ScenePlayer follower, FollowerEntry driven, long currentFrame) {
        if (follower.isMoving()) {
            follower.stopMotion();
            follower.markVelocityDirty();
        }
        if (!driven.broadcastMoving) {
            return false;
        }
        driven.broadcast(false, 0, 0, currentFrame);
        return true;
    }

    /** 同场景瞬移进槽位，朝向取队长的。瞬移已清零速度并广播过新位置。 */
    private static boolean teleportIntoSlot(SceneWorld world, ScenePlayer follower, FollowerEntry driven, ScenePlayer leader,
                                            Vec3 slot) {
        Rotation facing = leader.rotation() == null ? Rotation.getDefaultInstance() : leader.rotation();
        if (world.teleportWithinScene(follower, slot, facing, TeleportReason.TEAM_REGROUP) != TeleportResult.TELEPORTED) {
            return false;
        }
        driven.broadcast(false, 0, 0, world.currentFrame());
        return true;
    }

    /** 摘掉驱动；不碰队形，调用方已把他移出名单，或队形已经不在。 */
    private void releaseFollower(SceneWorld world, ScenePlayer follower, TeamFollowStopReason reason) {
        long followerId = follower.playerId();
        FollowerEntry driven = followers.remove(followerId);
        if (driven == null) {
            return;
        }
        // 停步就地发出，赶在下面的「停止驱动」之前
        if (stopMotion(follower, driven, world.currentFrame())) {
            world.broadcastTeamFollowMoves(List.of(follower));
        }
        if (skills != null) {
            skills.removeActionState(world, follower, SkillService.STATE_TEAM_FOLLOW);
        }
        // 暂离中的不记：他本来就不想跟
        if (reason == TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEADER_GONE && wantsFollow(followerId)) {
            awaitedLeaders.put(followerId, new AwaitedLeader(driven.leaderPlayerId, world.nanoTime() + AWAIT_LEADER_NANOS));
        }
        world.resumeClientMovement(follower);
        sendFollowState(world, follower, false, 0L, 0, reason);
        metrics.teamFollowDetached(reason);
        log.info("[TeamFollow] metric=team_follow_detached reason={} player_id={}", reason, Long.toUnsignedString(followerId));
    }

    /** 他还跟在 {@code leaderId} 身后才摘；人已不在本节点的只清记录。 */
    private void releaseFromLeader(SceneWorld world, long followerId, long leaderId, TeamFollowStopReason reason) {
        FollowerEntry driven = followers.get(followerId);
        if (driven == null || driven.leaderPlayerId != leaderId) {
            return;
        }
        ScenePlayer follower = world.playerById(followerId);
        if (follower == null) {
            followers.remove(followerId);
        } else {
            releaseFollower(world, follower, reason);
        }
    }

    private void dissolveFormation(SceneWorld world, long leaderId, TeamFollowStopReason reason) {
        FormationEntry comp = formations.remove(leaderId);
        if (comp == null) {
            return;
        }
        List<TeamFollowFormation.Member> members = comp.formation.members();
        for (TeamFollowFormation.Member m : members) {
            releaseFromLeader(world, m.playerId, leaderId, reason);
        }
        metrics.teamFollowDissolved(reason);
        log.info("[TeamFollow] metric=team_follow_dissolved reason={} leader_id={} members={}", reason,
                Long.toUnsignedString(leaderId), members.size());
    }

    /** 队形还能不能用；不能用时给出队员看到的原因。 */
    private TeamFollowStopReason formationStopReason(ScenePlayer leader, FormationEntry comp) {
        if (leader == null || isLeavingNode(leader)) {
            return TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEADER_GONE;
        }
        Scene scene = leader.scene();
        if (scene == null || scene.sceneId() != comp.sceneId) {
            return TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_SCENE_CHANGED;
        }
        if (leader.teamId() != comp.teamId || followers.containsKey(leader.playerId())) {
            return TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEADER_CHANGED;
        }
        return null;
    }

    /** 这名队员还能不能留在队形里。 */
    private TeamFollowStopReason memberStopReason(ScenePlayer follower, long leaderId, FormationEntry comp) {
        if (follower == null) {
            return TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEAVING;
        }
        FollowerEntry driven = followers.get(follower.playerId());
        if (driven == null || driven.leaderPlayerId != leaderId) {
            return TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEADER_CHANGED;
        }
        if (!followIntents.contains(follower.playerId())) {
            return TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEFT_FOLLOW;
        }
        if (isLeavingNode(follower)) {
            return TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEAVING;
        }
        if (follower.teamId() != comp.teamId) {
            return TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_TEAM_CHANGED;
        }
        if (follower.scene() == null || follower.scene().sceneId() != comp.sceneId) {
            return TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_SCENE_CHANGED;
        }
        return null;
    }

    /** 归属交接已经冻结：此刻的状态已经或即将落盘交出去，不能再写。还在选目标的换图不算，多半没成或就在本节点。 */
    private static boolean isLeavingNode(ScenePlayer player) {
        return player.frozen();
    }

    private static TeamFollowTrail.WalkableCheck walkableIn(SceneWorld world, ScenePlayer leader) {
        SceneNavigation navigation = world.navigationFor(leader.scene());
        return (from, to) -> !navigation.trace(from, to).blocked();
    }

    private static void sendFollowState(SceneWorld world, ScenePlayer follower, boolean driven, long leaderEntity,
                                        int slot, TeamFollowStopReason reason) {
        if (follower.session() == null) {
            return; // 断线保留 / 离线托管中已摘除活会话，静默跳过
        }
        TeamFollowStateS2C.Builder msg = TeamFollowStateS2C.newBuilder().setDriven(driven);
        if (driven) {
            msg.setLeaderEntity(leaderEntity).setSlot(slot);
        } else {
            msg.setReason(reason);
        }
        world.sendTeamFollowState(follower, msg.build());
    }
}
