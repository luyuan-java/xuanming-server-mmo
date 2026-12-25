package com.game.team.store;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.common.deadline.Deadline.DependencyException;
import com.game.common.workshard.WorkShard;
import com.game.common.zone.MergedZoneResolver;
import com.game.discovery.proto.TeamInfo;
import com.game.proto.team.TeamResponse;
import com.game.proto.team.TeamView;
import com.game.team.proto.TeamLaunchSubmission;
import com.game.team.proto.TeamRecord;
import com.game.team.rules.Op;
import com.game.team.rules.RuleConfig;
import com.game.team.rules.TeamRules;
import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.sql.DataSource;

/**
 * 组队存储（基线 go/match/internal/team/store.go，team-spec §1.6-§1.10、§6.4、§6.5）。权威数据只在 SQL：原会话、全员角色锁、永久的
 * 版本 / epoch / 开战原件和请求回执都在 {@link SqlTeamAuthority} 里，本类是它对服务层的接口，外加清开战锁的退避循环。
 *
 * <p>负责「读 → 调纯函数规则（{@link TeamRules}）→ 按版本提交 → 冲突重试」；不做推送、不打指标——这些副作用由服务层按返回值完成。
 *
 * <p><b>线程</b>：无可变状态，可被多个工作线程共享。所有方法都在调用线程上阻塞（上界是请求预算），只能在工作线程上调用，
 * 不得在 Netty I/O 线程、场景逻辑线程或 Redisson 回调线程上调用（AGENTS.md §3）。
 *
 * <p><b>故障约定</b>（服务层的映射，team-spec §6.4）：数据库故障、超出预算、会话已换主、记录解不开、提交集合违反契约（程序缺陷）
 * 一律抛 {@link DependencyException}，服务层回 4030。
 *
 * <p><b>整队开战</b>（team-spec §1.7.6）：开战锁用 {@link #commitMatchLock} 钉版本提交，不走 {@link #mutate} 的「重读重算」；清锁用
 * {@link #endMatch}（后台、自带由锁时长推出的单调截止与退避，不受任何请求预算约束）或单轮的 {@link #releaseMatchLockOnce}。
 */
public final class TeamStore {

    /** 队伍闲置多久由后台解散（24 h），每次提交或续期重新起算。 */
    public static final long IDLE_TTL_SECONDS = 86_400;
    /** 离闲置解散不足它（12 h）时 GetMyTeam 顺手续期。 */
    public static final long TOUCH_THRESHOLD_SECONDS = 43_200;
    /** 版本冲突的重试上限；用尽回 4029。 */
    public static final int COMMIT_RETRIES = 3;

    /** EndMatch 每一轮（读 + 核对终局 + 提交）的独立预算，不继承任何请求预算。 */
    public static final long END_MATCH_ROUND_TIMEOUT_MS = 2_000;
    /** EndMatch 冲突 / 故障的退避：50 ms 起翻倍、上限 1 s、±20% 均匀抖动。 */
    public static final long END_MATCH_BACKOFF_INITIAL_MS = 50;
    public static final long END_MATCH_BACKOFF_MAX_MS = 1_000;
    public static final double END_MATCH_BACKOFF_JITTER = 0.2;
    /** 一次退避最长等多久（毫秒）= 退避上限上浮到抖动上沿（{@link #jittered} 的系数 &lt; 1 + 抖动）：1200。 */
    public static final long END_MATCH_MAX_BACKOFF_MS = (long) Math.ceil(END_MATCH_BACKOFF_MAX_MS * (1 + END_MATCH_BACKOFF_JITTER));

    /** 一支闲置到期的队伍，兼作翻页游标（上一页的最后一支）。 */
    public record IdleTeam(long expiresMs, long teamId) {
        public static final IdleTeam START = new IdleTeam(0, 0);
    }

    private final SqlTeamAuthority authority;

    /** @param mergedZones 当前的合服映射（生产传 {@code MergedZoneCache::current}） */
    public TeamStore(DataSource source, Supplier<MergedZoneResolver> mergedZones) {
        this(new SqlTeamAuthority(source, mergedZones));
    }

    private TeamStore(SqlTeamAuthority authority) {
        this.authority = authority;
    }

    /** 当前的合服映射：记录里存原始区，给客户端看的区都用它解析。一次构建视图只取一次。 */
    public MergedZoneResolver mergedZones() {
        return authority.mergedZones();
    }

    /**
     * 绑定一次请求的原会话与请求号；名册写、开战与清锁只能经它返回的实例调用。
     *
     * @throws SecurityException        请求没有会话身份
     * @throws IllegalArgumentException 写请求的 {@code request_id} 不是规范的非空 UUID
     */
    public TeamStore forActor(SessionContext actor, String method, Message request) {
        return new TeamStore(authority.forActor(actor, method, request));
    }

    // ================================================================ 请求回执（同一请求号重放）

    /** 这个请求号已经提交过的变更；没有为 null。 */
    public MutateResult replay(Deadline deadline) {
        return authority.replay(deadline);
    }

    /** 这个请求号已经定下的回包；没有为 null。 */
    public TeamResponse replayResponse(Deadline deadline) {
        return authority.response(deadline);
    }

    public void completeResponse(TeamResponse response, Deadline deadline) {
        authority.completeResponse(response, deadline);
    }

    // ================================================================ 名册写

    /**
     * 名册写操作的唯一入口（team-spec §1.7.2）。每一轮：事务外预读记录与成员会话 → 事务里锁全员角色、再锁队伍 → 版本与预读不同就重来 →
     * 绑定校验 → 规则 → 按版本提交。
     * <ul>
     *   <li>CALLER 绑定且调用者索引不是这支队伍（含 teamId=0）→ {@link Outcome#NOT_BOUND}；非建队且记录不存在 → {@link Outcome#RECORD_MISSING}；</li>
     *   <li>规则拒绝 → REJECTED(code, param)；无变化 → {@link Outcome#UNCHANGED}；</li>
     *   <li>要加入的人已在别队 → REJECTED(4003, 那个人)；被邀请人待处理邀请已满 → REJECTED(4022, 那个人)；</li>
     *   <li>版本冲突立即重读、不退避，{@link #COMMIT_RETRIES} 次用尽 → REJECTED(4029)。</li>
     * </ul>
     * 每轮都重做绑定校验：重试不会换队，也不会在已解散的队伍上重建。
     *
     * @param sessions 成员会话读取（null = 全员 UNKNOWN）
     * @throws DependencyException 数据库 / 数据 / 程序缺陷类故障
     */
    public MutateResult mutate(Bind bind, Op op, SessionLoader sessions, RuleConfig cfg, Deadline deadline) {
        return authority.mutate(bind, op, sessions, cfg, deadline);
    }

    // ================================================================ 整队开战

    /** 请求号的开战原件是角色过户前的主人留下的：现主人不能沿它提交，也不能拿它重开。 */
    public static final class ForeignLaunchException extends IllegalArgumentException {
        ForeignLaunchException() {
            super("the match request was made by the role's previous owner");
        }
    }

    /**
     * 本请求已经落库的加锁提交；没有为 null。
     *
     * @throws ForeignLaunchException   原件属于角色过户前的主人
     * @throws IllegalArgumentException 请求号用过，但那次的请求内容不同
     */
    public CommitResult resumeLaunch(Deadline deadline) {
        return authority.resumeLaunch(deadline);
    }

    /** 本请求开战原件里的每人原始区与锁时长。 */
    public TeamLaunchSubmission launchSubmission(Deadline deadline) {
        return authority.submission(deadline);
    }

    /** 本请求的开战原件：交给匹配建票，此后放锁也凭它核对。 */
    public ByteString launchOriginal(Deadline deadline) {
        return authority.original(deadline);
    }

    /** 由请求号推出的票号：同一请求号重放时每人的票号不变，建票因此幂等。 */
    public static String ticketId(String requestId, long player) {
        return UUID.nameUUIDFromBytes((requestId + ":" + Long.toUnsignedString(player)).getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * 开战锁提交入口（team-spec §1.7.6）：在 {@code snap} 的记录上加锁并把开战原件同事务落库，版本钉死为 {@code snap.version}，
     * <b>不</b>走 {@link #mutate} 的「重读并重算规则」——那种循环会在新名单上加锁、却按旧名单建票，破坏整队不可拆分。
     * <ul>
     *   <li>规则拒绝 → {@code code}，不写；</li>
     *   <li>已提交 → {@code commit}（本请求号之前已经提交过也算）；</li>
     *   <li>版本已变 → {@code retry}，什么都没写：调用方必须<b>整轮重来</b>。</li>
     * </ul>
     *
     * @param snap       本轮读到的快照（记录必须存在）
     * @param roster     参战名单（必须与记录成员集合相等，否则 4029）
     * @param expireAtMs 锁截止（数据库时钟毫秒）= {@code snap.nowMs + 锁时长}
     * @param zones      预检给出的每人所在区（只作在线可达的凭据，原件里写的是原始区）
     * @throws DependencyException 数据库故障：提交结果未知，不回滚；同一请求号重试会从已落库的原件接着办，没人重试时由后台恢复接手
     */
    public PinnedResult commitMatchLock(Snapshot snap, long caller, String token, List<Long> roster, long expireAtMs, Deadline deadline,
                                        Map<Long, Integer> zones, int lockSeconds, RuleConfig cfg) {
        return authority.lockMatch(snap, caller, token, roster, expireAtMs, zones, lockSeconds, cfg, deadline);
    }

    /**
     * {@link #endMatch} 的进程内单调截止（毫秒），由这把锁的时长推出（基线 store.go {@code endMatchDeadline}）：再加一轮
     * {@link #END_MATCH_ROUND_TIMEOUT_MS} 与一次最长退避 {@link #END_MATCH_MAX_BACKOFF_MS} 的余量。
     *
     * @param lockTtlSeconds 这把锁加锁时用的时长（秒）
     * @throws IllegalArgumentException {@code lockTtlSeconds < 1}
     */
    public static long endMatchDeadlineMs(int lockTtlSeconds) {
        if (lockTtlSeconds < 1) {
            throw new IllegalArgumentException("match lock seconds must be >= 1: " + lockTtlSeconds);
        }
        return lockTtlSeconds * 1000L + END_MATCH_ROUND_TIMEOUT_MS + END_MATCH_MAX_BACKOFF_MS;
    }

    /**
     * 清开战锁的专用循环（team-spec §1.7.6）。不复用 {@link #mutate} 的 3 次冲突上限：锁期间队外玩家的申请持续让版本 +1，数量不受本队控制。
     *
     * <p>每轮见 {@link #releaseMatchLockOnce}：有结局就停；版本已变或数据库故障就退避后重来，直到 {@link #endMatchDeadlineMs}。
     * 没清掉的锁和开战原件留在库里，由后台恢复接着办。
     *
     * <p>同步阻塞直到结局（最坏 = 锁时长 + 3.2 s），调用方放在后台执行器（{@code team-match-end}）上，<b>不得</b>在请求工作线程上调；
     * 不推送、不打指标（服务层按结果处理）。退避被中断（停机）→ {@link EndMatchStop#INTERRUPTED}，线程的中断标志保持置位。从不抛依赖故障。
     *
     * @param lockTtlSeconds 这把锁加锁时用的时长（秒，≥ 1；{@code checkTeamMatch} 回包的 {@code lock_ttl_seconds}），单调截止由它推出
     * @throws IllegalArgumentException {@code lockTtlSeconds < 1}（调用方缺陷）
     */
    public EndMatchResult endMatch(long teamId, String token, int lockTtlSeconds) {
        long maxNanos = TimeUnit.MILLISECONDS.toNanos(endMatchDeadlineMs(lockTtlSeconds));
        int conflicts = 0;
        DependencyException lastError = null;
        long start = System.nanoTime();
        long backoff = END_MATCH_BACKOFF_INITIAL_MS;
        while (System.nanoTime() - start < maxNanos) {
            try {
                LockRelease round = releaseMatchLockOnce(teamId, token, Deadline.after(END_MATCH_ROUND_TIMEOUT_MS));
                if (round.stop() != null) {
                    return new EndMatchResult(round.stop(), null, conflicts, lastError);
                }
                if (round.pinned().commit() != null) {
                    return new EndMatchResult(EndMatchStop.RELEASED, round.pinned().commit(), conflicts, lastError);
                }
                conflicts++;
            } catch (DependencyException e) {
                lastError = e;
            }
            try {
                Thread.sleep(jittered(backoff));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new EndMatchResult(EndMatchStop.INTERRUPTED, null, conflicts, lastError);
            }
            backoff = Math.min(backoff * 2, END_MATCH_BACKOFF_MAX_MS);
        }
        return new EndMatchResult(EndMatchStop.DEADLINE, null, conflicts, lastError);
    }

    /**
     * 按 token 清开战锁的单轮：不退避、不重试，受调用方预算约束。开局成没成只认匹配已经落库的终局，没有终局就不写。
     *
     * @throws DependencyException 数据库故障
     */
    public LockRelease releaseMatchLockOnce(long teamId, String token, Deadline deadline) {
        return authority.release(teamId, token, deadline);
    }

    /** 给退避加 ±{@link #END_MATCH_BACKOFF_JITTER} 的均匀抖动（选时不要求确定性）。 */
    private static long jittered(long millis) {
        double factor = 1 + END_MATCH_BACKOFF_JITTER * (2 * ThreadLocalRandom.current().nextDouble() - 1);
        return Math.max(1, Math.round(millis * factor));
    }

    // ================================================================ 读

    /** 自由读（team-spec §1.7.5）：一个快照里读玩家索引和它指向的队伍。GetMyTeam、各 RPC 的前置检查与失败回包的视图用。 */
    public Snapshot readFree(long playerId, Deadline deadline) {
        return authority.readFree(playerId, deadline);
    }

    /** 一个快照里读 playerId 的索引与 teamId 的记录；playerId 传 0 只关心记录。 */
    public Snapshot read(long playerId, long teamId, Deadline deadline) {
        return authority.read(playerId, teamId, deadline);
    }

    /** 记录与每名成员的索引；记录不存在回 {@code record == null}（不是错误）。 */
    public MembersSnapshot readMembers(long teamId, Deadline deadline) {
        return authority.readMembers(teamId, deadline);
    }

    /** 给视图补上匹配状态（排队中 / 目标人数 / 排队时刻）与能力位；记录已不是视图那一版时只补能力位。 */
    public TeamView projectMatchView(TeamView view, Deadline deadline) {
        return authority.projectMatchView(view, deadline);
    }

    // ================================================================ 续期与闲置解散

    /** 离闲置解散不足 12 h 时需要续期。 */
    public static boolean needsTouch(Snapshot snap) {
        return snap != null && snap.record() != null && snap.recordTtlSeconds() < TOUCH_THRESHOLD_SECONDS;
    }

    /** 续期；版本已变、已解散或已到期回 false（不是错误）。不改版本。 */
    public boolean touch(Snapshot snap, Deadline deadline) {
        return snap != null && snap.record() != null && authority.touch(snap, deadline);
    }

    /** 后台解散用：闲置到期的一页队伍（{@link IdleTeam#START} 起头，空页 = 扫到末尾）。 */
    public List<IdleTeam> idleTeams(IdleTeam after, WorkShard.SqlFilter owned, int limit, Deadline deadline) {
        return authority.idleTeams(after, owned, limit, deadline);
    }

    /** 后台解散用：解散一支闲置到期的队伍；null = 现在不该解散。 */
    public CommitResult expireIdle(IdleTeam idle, Deadline deadline) {
        return authority.expireIdle(idle, deadline);
    }

    // ================================================================ 邀请反查索引

    public InviteList listInvites(long playerId, Deadline deadline) {
        return authority.invites(playerId, deadline);
    }

    /** 截止时刻仍等于 {@link #listInvites} 看到的那个且已经过期才删（不会误删队长刚重邀写入的新项）。 */
    public boolean pruneInvite(long playerId, long teamId, String score, Deadline deadline) {
        return authority.pruneInvite(playerId, teamId, score, deadline);
    }

    // ================================================================ 投影

    /** 由记录生成 game-scene 读的投影：members 是集合语义，这里按 join_seq 升序只为确定性。 */
    public static TeamInfo projectionOf(TeamRecord rec) {
        return TeamInfo.newBuilder()
                .setTeamId(rec.getTeamId())
                .setLeaderId(rec.getLeaderId())
                .addAllMembers(TeamRules.memberIds(rec))
                .setFollowFormation(rec.getFollowFormation())
                .build();
    }
}
