package com.game.scene.team;

import com.game.discovery.proto.TeamInfo;
import com.game.discovery.team.TeamMembership;
import com.game.proto.Rotation;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.metrics.SceneMetrics.TeamFollowResult;
import com.game.scene.metrics.SceneMetrics.TeleportReason;
import com.game.scene.metrics.SceneMetrics.TeleportResult;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

/**
 * 组队跟随与成员关系提示（4.3b）：SQL 是权威，提示只触发强读；所有判定与 AOI 变化在场景逻辑线程。
 * 每个进场实例同时只有一次读取。读取期间又收到提示时标脏，丢弃旧结果再读，避免同 epoch 的队长转让旧结果倒灌。
 * 入队 / 显式归队只跟随，保留 / 离队仅刷新；进场的队长才扇出，战斗解冻后的检查不扇出。
 * 同节点换场景沿用原通道，跨节点请 scene-manager 选；到了同一场景由 {@link TeamFollowCoordinator} 接到队长身后。
 * 没声明跟随的旧客户端不接，水平距离超过 {@value #REGROUP_DISTANCE} m 或双向不可见时瞬移到队长脚下并保留落位等待。
 *
 * <p>提示只发一次、会丢，缓存的成员关系靠重读收敛到权威（主仓 {@code MembershipReadScheduleComp}，docs/design/team-system.md §F.2 末）：
 * 没读成按 1、2、4、8、16、30 秒一直重试并补做没做成的跟随，读成了隔约 5 分钟再对一次账（只刷新、不拉人）。
 * 读取按玩家单飞，所以读成的那次一定比之前没读成的更晚发出，不会拿更旧的权威去结清。
 */
public final class TeamFollowService implements TeamFollow {

    private static final Logger log = LoggerFactory.getLogger(TeamFollowService.class);
    /** 2026-11-19 对齐主仓定案：同场景归队瞬移阈值 24.0 m（原 8.0 m）。 */
    static final double REGROUP_DISTANCE = 24.0;
    /** 连续第 1、2、3…次没读成之后，隔几秒再读；超出的按最后一档，不放弃。 */
    private static final int[] RETRY_DELAY_SECONDS = {1, 2, 4, 8, 16, 30};
    private static final int RECONCILE_SECONDS = 300;
    /** 连续第几次没读成起日志升到 WARN：到第 8 次已过约一分半，短暂故障早该恢复了。 */
    private static final int WARN_FAILURES = 8;

    /** 生产读取 SQL 权威成员索引与队伍投影；不得阻塞逻辑线程。 */
    @FunctionalInterface
    public interface MembershipReads {
        CompletionStage<TeamMembership> readAsync(long playerId);
    }

    @FunctionalInterface
    public interface BattleLockProbe {
        CompletionStage<Boolean> lockedAsync(long playerId);
        BattleLockProbe NONE = playerId -> CompletableFuture.completedFuture(false);
    }

    /** 不在本节点的队长此刻在哪；他的场景归哪个节点由 scene-manager 认，不信这里记的。 */
    public record LeaderLocation(int zoneId, long sceneId, int sceneConfigId) {
    }

    /** 跨节点读取队长所在位置（不得阻塞逻辑线程）。 */
    @FunctionalInterface
    public interface LeaderLocationReader {
        CompletionStage<Optional<LeaderLocation>> readAsync(long leaderId);
        LeaderLocationReader NONE = leaderId -> CompletableFuture.completedFuture(Optional.empty());
    }

    /** 由弱到强；RECONCILE 是定期对账，做的事同 REFRESH_ONLY，只是没有提示触发它。 */
    private enum Mode { RECONCILE, REFRESH_ONLY, FOLLOW_ONLY, FOLLOW_AND_FANOUT }

    /** 只由逻辑线程读写；等待队长补读时也保留令牌，新提示会使旧归队决定失效。 */
    private static final class ReadState {
        final long ownerEpoch;
        final List<Consumer<Boolean>> completions = new ArrayList<>();
        Mode mode;
        boolean reading = true;
        boolean dirty;

        ReadState(ScenePlayer player, Mode mode) {
            this.ownerEpoch = player.ownerEpoch();
            this.mode = mode;
        }
    }

    /** 下一次重读的排程：一次检查做完时要么结清（排对账）、要么排重试，所以在本节点的玩家总有一次读排着或在途。 */
    private static final class ReadSchedule {
        long nextReadNanos;
        /** 连续没读成的次数；非零时排着的一定是重试。 */
        int consecutiveFailures;
        /** 没读成的读本来要做到哪一步，取最强的一种，由结清它们的那次补做。 */
        Mode unfinishedMode = Mode.RECONCILE;
        /** 上次读到的队长（0 = 没在队）与跟随队形。 */
        long leaderId;
        TeamFollowFormation.Style style = TeamFollowFormation.Style.COLUMN;
    }

    private final MembershipReads reads;
    private final BattleLockProbe battleLocks;
    private final Executor logic;
    private final SceneMetrics metrics;
    private final Map<ScenePlayer, ReadState> pending = new IdentityHashMap<>();
    private final Map<ScenePlayer, ReadSchedule> schedules = new IdentityHashMap<>();
    private LeaderLocationReader leaderLocations = LeaderLocationReader.NONE;
    private int localZoneId;
    /** switchScene 同步触发的进场只能跟随，不能重新扇出。 */
    private boolean following;

    public TeamFollowService(MembershipReads reads, Executor logic, SceneMetrics metrics) {
        this(reads, BattleLockProbe.NONE, logic, metrics);
    }

    public TeamFollowService(MembershipReads reads, BattleLockProbe battleLocks, Executor logic, SceneMetrics metrics) {
        this.reads = reads;
        this.battleLocks = battleLocks;
        this.logic = logic;
        this.metrics = metrics;
    }

    /**
     * 组队读用的存储执行器：排队超过 {@code maxBacklog} 就当场拒收，当作没读成、留给下一次重试。
     * 组队读会一直重试，库长时间不可用时不能把存取档挤出同一条队列（队列满了写回会被丢）。
     */
    public static Executor yieldingReads(ThreadPoolExecutor storage, int maxBacklog) {
        return task -> {
            if (storage.getQueue().size() > maxBacklog) {
                throw new RejectedExecutionException("storage queue backed up, team read yields");
            }
            storage.execute(task);
        };
    }

    public TeamFollowService withCrossNodeFollow(int localZoneId, LeaderLocationReader leaderLocations) {
        this.localZoneId = localZoneId;
        this.leaderLocations = leaderLocations == null ? LeaderLocationReader.NONE : leaderLocations;
        return this;
    }

    @Override
    public void onEnteredScene(SceneWorld world, ScenePlayer player) {
        check(world, player, following ? Mode.FOLLOW_ONLY : Mode.FOLLOW_AND_FANOUT, null);
    }

    @Override
    public void onBattleFreezeCleared(SceneWorld world, ScenePlayer player) {
        if (player.pendingAutoReturnCity()) {
            world.tryAutoReturnHostedPlayerToMainCity(player);
        }
        check(world, player, Mode.FOLLOW_ONLY, null);
    }

    @Override
    public void onRefresh(SceneWorld world, ScenePlayer player, boolean follow) {
        check(world, player, follow ? Mode.FOLLOW_ONLY : Mode.REFRESH_ONLY, null);
    }

    @Override
    public void sweepScheduledReads(SceneWorld world) {
        schedules.keySet().removeIf(player -> world.playerById(player.playerId()) != player);
        long now = world.nanoTime();
        List<ScenePlayer> due = new ArrayList<>();
        schedules.forEach((player, schedule) -> {
            if (now - schedule.nextReadNanos >= 0 && !pending.containsKey(player)) due.add(player);
        });
        for (ScenePlayer player : due) check(world, player, Mode.RECONCILE, null);
    }

    private void check(SceneWorld world, ScenePlayer player, Mode requested, Consumer<Boolean> completion) {
        Mode mode = stronger(requested, scheduleOf(player).unfinishedMode);
        ReadState active = pending.get(player);
        if (active != null && active.reading) {
            active.dirty = true;
            active.mode = stronger(active.mode, mode);
            if (completion != null) active.completions.add(completion);
            return;
        }
        // 已读完但在等队长提示：旧的跟随决定不再允许执行，它没做成的那一步并进这次重读。
        if (active != null) {
            mode = stronger(active.mode, mode);
            finish(world, player, active, false);
        }
        ReadState state = new ReadState(player, mode);
        if (completion != null) state.completions.add(completion);
        pending.put(player, state);
        read(world, player, state);
    }

    private void read(SceneWorld world, ScenePlayer player, ReadState state) {
        state.reading = true;
        state.dirty = false;
        try {
            // 两项并行，超时保证断线实例不会因为一个悬挂 future 永久留在 pending 中。
            CompletableFuture<TeamMembership> membership = reads.readAsync(player.playerId()).toCompletableFuture()
                    .orTimeout(5, TimeUnit.SECONDS);
            CompletableFuture<Boolean> locked = follows(state.mode)
                    ? lockRead(player.playerId()) : CompletableFuture.completedFuture(false);
            membership.whenComplete((value, failure) -> locked.whenComplete((isLocked, ignored) -> post(player.playerId(),
                    () -> onRead(world, player, state, value, failure, isLocked == null || isLocked))));
        } catch (RuntimeException error) {
            notRead(world, player, state, TeamFollowResult.READ_ERROR, error.toString());
        }
    }

    private CompletableFuture<Boolean> lockRead(long playerId) {
        try {
            return battleLocks.lockedAsync(playerId).toCompletableFuture().orTimeout(5, TimeUnit.SECONDS)
                    .handle((locked, error) -> error != null || locked == null || locked);
        } catch (RuntimeException error) {
            return CompletableFuture.completedFuture(true);
        }
    }

    private void post(long playerId, Runnable task) {
        try {
            logic.execute(task);
        } catch (RejectedExecutionException error) {
            // 逻辑执行器关闭后不从 I/O 线程触碰它所有的 map / 玩家 / 指标。
            log.debug("逻辑线程已停止，丢弃组队检查 player={}", Long.toUnsignedString(playerId));
        }
    }

    private void onRead(SceneWorld world, ScenePlayer player, ReadState state, TeamMembership membership,
                        Throwable failure, boolean locked) {
        if (pending.get(player) != state) return;
        if (!current(world, player, state)) {
            metrics.teamFollow(TeamFollowResult.STALE);
            finish(world, player, state, false);
            return;
        }
        if (state.dirty) {
            // 旧结果连 AOI 提示也不应用；新读取在旧读取完成后才发起，同 epoch 变更有确定先后。
            read(world, player, state);
            return;
        }
        state.reading = false;
        try {
            if (failure != null || membership == null) {
                notRead(world, player, state, TeamFollowResult.READ_ERROR, failure == null ? "empty membership" : failure.toString());
                return;
            }
            TeamInfo info = membership.info();
            if (membership.inTeam()) {
                if (membership.epoch() == 0 || info == null || info.getTeamId() != membership.teamId() || info.getLeaderId() == 0
                        || !info.getMembersList().contains(info.getLeaderId()) || info.getMembersCount() > 5
                        || new HashSet<>(info.getMembersList()).size() != info.getMembersCount()) {
                    notRead(world, player, state, TeamFollowResult.PROJECTION_MISSING, "team projection missing or inconsistent");
                    return;
                }
                if (!info.getMembersList().contains(player.playerId())) {
                    notRead(world, player, state, TeamFollowResult.NOT_MEMBER, "player not in the member list");
                    return;
                }
            }
            boolean isLeader = membership.inTeam() && info.getLeaderId() == player.playerId();
            boolean known = player.teamMembershipKnown();
            long oldTeamId = player.teamId();
            if (!world.applyTeamMembership(player, membership.teamId(), membership.epoch(), isLeader)) {
                notRead(world, player, state, TeamFollowResult.STALE, "older than the applied one, or two teams under the same member epoch");
                return;
            }
            if (state.mode == Mode.RECONCILE && known && oldTeamId != membership.teamId()) {
                // 对账才发现换了队伍：通知这次变化的提示丢了或还在路上，丢得多不多看这一行。
                log.info("team membership corrected by reconcile player={} old_team={} new_team={}", Long.toUnsignedString(player.playerId()),
                        Long.toUnsignedString(oldTeamId), Long.toUnsignedString(membership.teamId()));
            }
            ReadSchedule schedule = scheduleOf(player);
            long oldLeaderId = schedule.leaderId;
            schedule.leaderId = membership.inTeam() ? info.getLeaderId() : 0;
            if (!membership.inTeam()) {
                world.teamFollowCoordinator().onTeamChanged(world, player);
                metrics.teamFollow(TeamFollowResult.NOT_IN_TEAM);
                finish(world, player, state, true);
            } else {
                TeamFollowFormation.Style oldStyle = schedule.style;
                TeamFollowFormation.Style style = TeamFollowFormation.Style.fromProtoValue(info.getFollowFormation());
                schedule.style = style;
                world.teamFollowCoordinator().rememberFormationStyle(info.getLeaderId(), style);
                world.teamFollowCoordinator().rememberFormationStyle(player.playerId(), style);
                // 名次、自己是不是队长与 mode 无关：队长换人后，新队长在这里停止被带着走，旧队长在这里解散队形。
                world.teamFollowCoordinator().rememberJoinSeq(player.playerId(),
                        info.getMembersList().indexOf(player.playerId()) + 1);
                if (isLeader) {
                    world.teamFollowCoordinator().onBecameLeader(world, player);
                } else {
                    world.teamFollowCoordinator().onNotLeader(world, player);
                }
                if (!follows(state.mode)) {
                    metrics.teamFollow(TeamFollowResult.REFRESHED);
                    finish(world, player, state, true);
                    // 队伍没变、队长换了人或换了跟随队形：留队的都要接到队长身后
                    //（主仓 Decision.LeaderChanged / FormationChanged 给留队全员发跟随刷新）。
                    // 只刷新的读没查战斗锁，所以重读一次再跟；没有提示的对账不拉人。
                    if (state.mode == Mode.REFRESH_ONLY && !isLeader && oldTeamId == membership.teamId()
                            && oldLeaderId != 0 && (oldLeaderId != info.getLeaderId() || oldStyle != style)) {
                        check(world, player, Mode.FOLLOW_ONLY, null);
                    }
                } else if (isLeader) {
                    metrics.teamFollow(TeamFollowResult.IS_LEADER);
                    finish(world, player, state, true);
                    if (state.mode == Mode.FOLLOW_AND_FANOUT) {
                        for (long memberId : info.getMembersList()) {
                            ScenePlayer member = world.playerById(memberId);
                            if (memberId != player.playerId() && member != null) check(world, member, Mode.FOLLOW_ONLY, null);
                        }
                    }
                } else if (!followLeader(world, player, state, info.getLeaderId(), locked)) {
                    finish(world, player, state, true);
                }
            }
        } catch (RuntimeException error) {
            checkFailed(world, player, state, error);
        }
    }

    private boolean current(SceneWorld world, ScenePlayer player, ReadState state) {
        return world.playerById(player.playerId()) == player && player.ownerEpoch() == state.ownerEpoch;
    }

    /** 返回 true 表示在等队长补读；调用方保留令牌直到回调或新提示使它失效。 */
    private boolean followLeader(SceneWorld world, ScenePlayer player, ReadState state, long leaderId,
                                 boolean battleLocked) {
        if (world.switchInFlight(player)) {
            metrics.teamFollow(TeamFollowResult.SWITCHING);
            return false;
        }
        if (player.inBattle()) {
            metrics.teamFollow(TeamFollowResult.IN_BATTLE);
            return false;
        }
        if (battleLocked) {
            metrics.teamFollow(TeamFollowResult.BATTLE_LOCK);
            return false;
        }
        ScenePlayer leader = world.playerById(leaderId);
        if (leader == null) {
            if (leaderLocations == LeaderLocationReader.NONE) {
                metrics.teamFollow(TeamFollowResult.LEADER_NOT_ON_NODE);
                return false;
            }
            // 普通断线保留（未确认挂机月卡托管或临近到期）绝不换场景；只有在线或已确认托管的队员才跨节点跟随
            if (!canChangeSceneForFollow(world, player)) {
                metrics.teamFollow(TeamFollowResult.LEADER_NOT_ON_NODE);
                return false;
            }
            try {
                leaderLocations.readAsync(leaderId).toCompletableFuture()
                        .orTimeout(5, TimeUnit.SECONDS)
                        .whenComplete((locOpt, err) -> post(player.playerId(),
                                () -> onCrossNodeLeaderLocation(world, player, state, leaderId, locOpt, err)));
                return true;
            } catch (RuntimeException error) {
                log.warn("跨节点跟随读队长位置失败 player={} leader={}: {}",
                        Long.toUnsignedString(player.playerId()), Long.toUnsignedString(leaderId), error.toString());
                metrics.teamFollow(TeamFollowResult.LEADER_NOT_ON_NODE);
                return false;
            }
        }
        // 队长 PRECHECK / RESOLVING 尚未失去可跟随性；只检查已进入冻结的归属交接。
        if (leader.frozen()) {
            metrics.teamFollow(TeamFollowResult.LEADER_FROZEN);
            return false;
        }
        if (leader.teamId() != player.teamId()) {
            check(world, leader, Mode.REFRESH_ONLY, success -> {
                if (pending.get(player) != state) return;
                if (!success || !current(world, player, state)) {
                    notRead(world, player, state, TeamFollowResult.STALE, "leader membership not read");
                    return;
                }
                try {
                    if (world.playerById(leaderId) != leader || leader.teamId() != player.teamId()) {
                        notRead(world, player, state, TeamFollowResult.PROJECTION_MISSING, "leader is in a different team");
                        return;
                    }
                    // 补读队长可能跨过离队 / 转让 / 战斗锁变化。重新读自己，不能继续使用等待前的决定。
                    finish(world, player, state, true);
                    check(world, player, state.mode, null);
                } catch (RuntimeException error) {
                    checkFailed(world, player, state, error);
                }
            });
            return true;
        }
        if (leader.scene() == player.scene()) {
            boolean walkAllowed = !shouldRegroup(player.position().horizontalDistance(leader.position()), world.mutuallyVisible(player, leader));
            // 声明了跟随却没接上的（还在「战斗」等）留在原地等下一次检查，否则会把正在打怪的队员一次次拽到队长脚下。
            // 瞬移到队长脚下只给没声明的旧客户端，排队靠它自己，所以离线的也不动（主仓 PlayerTeamSystem::RegroupToLeader）。
            if (world.teamFollowCoordinator().tryAttach(world, player, leader, walkAllowed) || walkAllowed
                    || world.teamFollowCoordinator().wantsFollow(player.playerId()) || player.session() == null) {
                metrics.teamFollow(TeamFollowResult.SAME_SCENE);
                return false;
            }
            Rotation facing = leader.rotation() == null ? Rotation.getDefaultInstance() : leader.rotation();
            TeleportResult result = world.teleportWithinScene(player, leader.position(), facing, TeleportReason.TEAM_REGROUP);
            metrics.teamFollow(result == TeleportResult.TELEPORTED ? TeamFollowResult.REGROUPED : TeamFollowResult.REGROUP_REJECTED);
            return false;
        }
        if (leader.scene().draining()) {
            metrics.teamFollow(TeamFollowResult.LEADER_SCENE_DRAINING);
            return false;
        }
        if (!canChangeSceneForFollow(world, player)) {
            metrics.teamFollow(TeamFollowResult.SAME_SCENE);
            return false;
        }
        // 换场景会同步进入下一次检查；旧状态必须先退休，不能把新场景检查合进已完成的读取。
        finish(world, player, state, true);
        boolean outer = following;
        following = true;
        try {
            world.switchScene(player, leader.scene());
        } finally {
            following = outer;
        }
        metrics.teamFollow(TeamFollowResult.FOLLOWED);
        return false;
    }

    /** 只有在线玩家和离线托管中的角色能跟着换场景；普通 25s 断线保留不换。 */
    private static boolean canChangeSceneForFollow(SceneWorld world, ScenePlayer player) {
        return player.connectionLostHold() == null || player.offlineHosted(world.epochMillis());
    }

    private void onCrossNodeLeaderLocation(SceneWorld world, ScenePlayer player, ReadState state, long leaderId,
                                           Optional<LeaderLocation> locOpt, Throwable err) {
        if (pending.get(player) != state) {
            return;
        }
        if (err != null) {
            notRead(world, player, state, TeamFollowResult.LEADER_NOT_ON_NODE, "leader location not read: " + err);
            return;
        }
        if (locOpt != null && locOpt.isPresent() && world.hostsScene(locOpt.get().sceneId())) {
            // 记录还指着本节点的场景，人却不在这里：他刚交出去，新节点还没写下新位置。按退避再读；没人续的记录 60 秒内失效，不会一直重试
            notRead(world, player, state, TeamFollowResult.LEADER_NOT_ON_NODE, "leader location still points at this node");
            return;
        }
        finish(world, player, state, true);
        if (!current(world, player, state) || world.switchInFlight(player) || player.inBattle()
                || !canChangeSceneForFollow(world, player)) {
            return;
        }
        if (locOpt == null || locOpt.isEmpty()) {
            metrics.teamFollow(TeamFollowResult.LEADER_NOT_ON_NODE);
            return;
        }
        LeaderLocation loc = locOpt.get();
        // 跨 zone 仍不跟随
        if (localZoneId != 0 && loc.zoneId() != 0 && loc.zoneId() != localZoneId) {
            metrics.teamFollow(TeamFollowResult.LEADER_NOT_ON_NODE);
            return;
        }
        boolean initiated = world.followLeaderTo(player, loc.sceneId(), loc.sceneConfigId());
        metrics.teamFollow(initiated ? TeamFollowResult.FOLLOWED : TeamFollowResult.LEADER_NOT_ON_NODE);
    }

    static boolean shouldRegroup(double horizontalDistance, boolean mutuallyVisible) {
        return horizontalDistance > REGROUP_DISTANCE || !mutuallyVisible;
    }

    private static Mode stronger(Mode a, Mode b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    private static boolean follows(Mode mode) {
        return mode.compareTo(Mode.FOLLOW_ONLY) >= 0;
    }

    private ReadSchedule scheduleOf(ScenePlayer player) {
        return schedules.computeIfAbsent(player, ignored -> new ReadSchedule());
    }

    /** 这次检查到此为止：做完了就结清、排下一次对账；没做完的由调用方接着重读，或者玩家已经不在。 */
    private void finish(SceneWorld world, ScenePlayer player, ReadState state, boolean success) {
        if (!pending.remove(player, state)) return;
        if (success) {
            ReadSchedule schedule = scheduleOf(player);
            if (schedule.consecutiveFailures >= WARN_FAILURES) {
                log.info("team membership read recovered player={} failures_before={}", Long.toUnsignedString(player.playerId()),
                        schedule.consecutiveFailures);
            }
            schedule.consecutiveFailures = 0;
            schedule.unfinishedMode = Mode.RECONCILE;
            // 按玩家号错开最多 59 秒，同一批进场的人不会同时去读。
            schedule.nextReadNanos = world.nanoTime()
                    + TimeUnit.SECONDS.toNanos(RECONCILE_SECONDS + Long.remainderUnsigned(player.playerId(), 60));
        }
        for (Consumer<Boolean> completion : state.completions) completion.accept(success);
    }

    /** 这次检查没读成（没读到，或读到的不能用）：不跟随，按退避重读，由之后读成的那次补做。玩家已不在就不排。 */
    private void notRead(SceneWorld world, ScenePlayer player, ReadState state, TeamFollowResult result, String reason) {
        metrics.teamFollow(result);
        if (pending.get(player) == state && current(world, player, state)) {
            retryLater(world, player, state.mode, reason);
        }
        finish(world, player, state, false);
    }

    private void retryLater(SceneWorld world, ScenePlayer player, Mode mode, String reason) {
        ReadSchedule schedule = scheduleOf(player);
        schedule.unfinishedMode = stronger(schedule.unfinishedMode, mode);
        long now = world.nanoTime();
        if (schedule.consecutiveFailures != 0 && now - schedule.nextReadNanos < 0) {
            return; // 已排着一次还没到点的重试：到点读到的就是那时的权威
        }
        int failures = ++schedule.consecutiveFailures;
        int delaySeconds = RETRY_DELAY_SECONDS[Math.min(failures, RETRY_DELAY_SECONDS.length) - 1];
        schedule.nextReadNanos = now + TimeUnit.SECONDS.toNanos(delaySeconds);
        // 只在第 1、2、4、8…次记一行：权威长时间不可用时，每名玩家的日志条数只按对数涨。
        if (Integer.bitCount(failures) == 1) {
            log.atLevel(failures >= WARN_FAILURES ? Level.WARN : Level.INFO).log(
                    "team membership not read player={} consecutive_failures={} retry_in_s={}: {}",
                    Long.toUnsignedString(player.playerId()), failures, delaySeconds, reason);
        }
    }

    /** 处理读回来的结果时出错（程序问题，不是读不到）。已经结清的检查不再排重试。 */
    private void checkFailed(SceneWorld world, ScenePlayer player, ReadState state, RuntimeException error) {
        log.warn("team follow check failed player={}", Long.toUnsignedString(player.playerId()), error);
        notRead(world, player, state, TeamFollowResult.READ_ERROR, "error while handling the result");
    }
}
