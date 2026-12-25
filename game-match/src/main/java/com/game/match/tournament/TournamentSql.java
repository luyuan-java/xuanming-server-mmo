package com.game.match.tournament;

import com.game.common.deadline.Deadline;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.match.feature.MatchFeatureTables;
import com.game.match.feature.pb.MatchTournamentMatchGameRow;
import com.game.match.feature.pb.MatchTournamentMatchRow;
import com.game.match.feature.pb.MatchTournamentMemberRow;
import com.game.match.feature.pb.MatchTournamentSeasonRow;
import com.game.match.feature.pb.MatchTournamentSquadRow;
import com.game.pbmysql.PbMysql;
import com.game.proto.match.TournamentMatchPhase;
import com.game.proto.match.TournamentMatchState;
import com.game.proto.match.TournamentMemberRole;
import com.game.proto.match.TournamentSquadState;
import com.game.proto.match.TournamentStage;
import com.game.table.MatchErrorTip;
import com.google.protobuf.Message;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javax.sql.DataSource;

/**
 * 群仙问道赛各写路径共用的 SQL 底座：事务（死锁整笔重跑）、按行类读写、分片计数与两种闸。
 *
 * <p><b>锁序</b>（防死锁，加锁都照此）：玩家角色行（邀请连对方一起、按玩家号升序；成局侧锁参战者）→ 成局侧的意图、票、成局行 →
 * 赛季 → 闸（配对闸或观赛闸，一个事务只锁一种）→ 战队（号升序）→ 对局（号升序）→ 小局 → 预测行、助威行 → 竞猜者行 →
 * 分片计数（先 A 后 B，热点放最后）。成局侧只锁对局与小局，从不锁赛季与战队；赛季侧从不锁成局侧的行。
 * 切淘汰赛、超时裁决和分批扫尾一条语句锁一批战队，先锁哪支不由我们定，所以要锁两支战队的事务都先和它们排开：淘汰赛结果、局间开局先锁赛季，
 * 海选配对先锁一条配对闸；热身跟谁都排不开，它不改战队行，只读不锁。
 *
 * <p>对局行的 {@code updated_ms} 每写一次都严格变大（{@link #nextStamp}），既是时刻也是行版本：配对、撤单按它做条件写。
 */
final class TournamentSql {

    static final PbMysql DB = MatchFeatureTables.registry();

    static final int REGISTRATION = TournamentStage.TOURNAMENT_STAGE_REGISTRATION_VALUE;
    static final int QUALIFIER = TournamentStage.TOURNAMENT_STAGE_QUALIFIER_VALUE;
    static final int KNOCKOUT = TournamentStage.TOURNAMENT_STAGE_KNOCKOUT_VALUE;
    static final int SETTLED = TournamentStage.TOURNAMENT_STAGE_SETTLED_VALUE;

    static final int DRAFT = TournamentSquadState.TOURNAMENT_SQUAD_STATE_DRAFT_VALUE;
    static final int REGISTERED = TournamentSquadState.TOURNAMENT_SQUAD_STATE_REGISTERED_VALUE;
    static final int ELIMINATED = TournamentSquadState.TOURNAMENT_SQUAD_STATE_ELIMINATED_VALUE;
    static final int CHAMPION = TournamentSquadState.TOURNAMENT_SQUAD_STATE_CHAMPION_VALUE;
    static final int DISBANDED = TournamentSquadState.TOURNAMENT_SQUAD_STATE_DISBANDED_VALUE;

    static final int CAPTAIN = TournamentMemberRole.TOURNAMENT_MEMBER_ROLE_CAPTAIN_VALUE;
    static final int STARTER = TournamentMemberRole.TOURNAMENT_MEMBER_ROLE_STARTER_VALUE;
    static final int SUBSTITUTE = TournamentMemberRole.TOURNAMENT_MEMBER_ROLE_SUBSTITUTE_VALUE;

    static final int PHASE_QUALIFIER = TournamentMatchPhase.TOURNAMENT_MATCH_PHASE_QUALIFIER_VALUE;
    static final int PHASE_KNOCKOUT = TournamentMatchPhase.TOURNAMENT_MATCH_PHASE_KNOCKOUT_VALUE;
    static final int PHASE_WARMUP = TournamentMatchPhase.TOURNAMENT_MATCH_PHASE_WARMUP_VALUE;

    static final int WAITING = TournamentMatchState.TOURNAMENT_MATCH_STATE_WAITING_OPPONENT_VALUE;
    static final int READY = TournamentMatchState.TOURNAMENT_MATCH_STATE_READY_VALUE;
    static final int IN_BATTLE = TournamentMatchState.TOURNAMENT_MATCH_STATE_IN_BATTLE_VALUE;
    static final int FINISHED = TournamentMatchState.TOURNAMENT_MATCH_STATE_FINISHED_VALUE;
    static final int BYE = TournamentMatchState.TOURNAMENT_MATCH_STATE_BYE_VALUE;
    static final int FORFEIT = TournamentMatchState.TOURNAMENT_MATCH_STATE_FORFEIT_VALUE;
    static final int INTERMISSION = TournamentMatchState.TOURNAMENT_MATCH_STATE_INTERMISSION_VALUE;

    static final int INVITE_PENDING = 1;
    static final int INVITE_ACCEPTED = 2;
    static final int INVITE_DECLINED = 3;
    /** 不再作数：队报名、解散或满期作废，或本人已入别的队。 */
    static final int INVITE_EXPIRED = 4;

    /** 分片计数的种类；对象分别是战队号、对局号、对局号、赛季号。 */
    static final int TALLY_CHEER = 1;
    static final int TALLY_PREDICT_A = 2;
    static final int TALLY_PREDICT_B = 3;
    static final int TALLY_REGISTERED = 4;
    /** 热点计数拆成这么多片：决赛前几百万人助威、预测，一行（一个键）的锁一次占几毫秒，每秒只过一两百个事务。 */
    private static final int TALLY_SHARD_BITS = Integer.numberOfTrailingZeros(MatchFeatureTables.TOURNAMENT_TALLY_SHARDS);

    /** 海选配对、挂单 ↔ 切淘汰赛。 */
    static final int GATE_PAIRING = 1;
    /** 助威、预测 ↔ 结算开工。 */
    static final int GATE_SPECTATOR = 2;
    private static final int GATE_STRIPES = MatchFeatureTables.TOURNAMENT_GATE_STRIPES;
    private static final int GATE_STRIPE_BITS = Integer.numberOfTrailingZeros(GATE_STRIPES);

    /** 一笔写事务连重跑在内至多这么久：库卡住时不一直占着线程。 */
    private static final long TX_BUDGET_MS = 5_000;
    private static final String ALL_SHARDS =
            IntStream.range(0, 1 << TALLY_SHARD_BITS).mapToObj(Integer::toString).collect(Collectors.joining(","));

    @FunctionalInterface
    interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    private final DataSource dataSource;
    private final AuthorityJdbc transactions;
    private final LongSupplier clockMs;

    TournamentSql(DataSource dataSource, LongSupplier clockMs) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.transactions = new AuthorityJdbc(dataSource);
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    }

    long now() {
        return clockMs.getAsLong();
    }

    /**
     * 一笔写事务。撞死锁、等锁超时、写冲突或提交前断线时整笔都没写进去，由 {@link AuthorityJdbc} 按原因计数并整笔重跑，所以 {@code work} 里不留跨次的状态；
     * COMMIT 发出以后出的错不重跑：可能已经写进去了。
     */
    <T> T inTx(Work<T> work) throws SQLException {
        return transactions.tx(Deadline.after(TX_BUDGET_MS), session -> work.run(session.connection()));
    }

    /** 一条连接、不开事务：每条语句各读最新提交；只有单条就完整的写（撤单、回填名册）才放在这里，各自提交。 */
    <T> T read(Work<T> work) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            return work.run(c);
        }
    }

    // ---- 裸 SQL ----

    /** Long 按无符号 64 位绑定（要绑负数就传 int），集合就地摊平给 {@code IN (…)}。 */
    private static Object[] bind(Object... args) {
        List<Object> out = new ArrayList<>(args.length);
        for (Object arg : args) {
            for (Object value : arg instanceof Collection<?> many ? many : List.of(arg)) {
                out.add(value instanceof Long bits ? PbMysql.uint64(bits) : value);
            }
        }
        return out.toArray();
    }

    static String marks(int n) {
        return "?" + ",?".repeat(n - 1);
    }

    /** {@code rows} 行、每行 {@code columns} 列的多行 VALUES 占位符。 */
    static String rowMarks(int rows, int columns) {
        String row = "(" + marks(columns) + ")";
        return row + ("," + row).repeat(rows - 1);
    }

    static int exec(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = prepare(c, sql, args)) {
            return ps.executeUpdate();
        }
    }

    private static PreparedStatement prepare(Connection c, String sql, Object... args) throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql);
        try {
            Object[] bound = bind(args);
            for (int i = 0; i < bound.length; i++) {
                ps.setObject(i + 1, bound[i]);
            }
            return ps;
        } catch (SQLException | RuntimeException e) {
            ps.close();
            throw e;
        }
    }

    /** 第一列的整数列表（无符号按位模式）。 */
    static List<Long> numbers(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = prepare(c, sql, args); ResultSet rs = ps.executeQuery()) {
            List<Long> out = new ArrayList<>();
            while (rs.next()) {
                var value = rs.getBigDecimal(1);
                out.add(value == null ? 0L : value.longValue());
            }
            return out;
        }
    }

    /** 单个整数；没有行为 0（号都非零，计数恒有一行）。 */
    static long number(Connection c, String sql, Object... args) throws SQLException {
        List<Long> rows = numbers(c, sql, args);
        return rows.isEmpty() ? 0L : rows.getFirst();
    }

    /** 按条件读一行；没有为 null。{@code where} 之后可以接 ORDER BY / LIMIT / FOR UPDATE。 */
    static <T extends Message> T one(Connection c, Class<T> type, String where, Object... args) throws SQLException {
        return DB.findOne(c, type, where, bind(args)).orElse(null);
    }

    static <T extends Message> List<T> list(Connection c, Class<T> type, String where, Object... args) throws SQLException {
        return DB.findAll(c, type, where, bind(args));
    }

    // ---- 常用的行 ----

    static MatchTournamentSeasonRow season(Connection c, int seasonId) throws SQLException {
        return DB.findOneByPk(c, MatchTournamentSeasonRow.newBuilder().setSeasonId(seasonId).build()).orElse(null);
    }

    static MatchTournamentSeasonRow latestSeason(Connection c) throws SQLException {
        return one(c, MatchTournamentSeasonRow.class, "1=1 ORDER BY season_id DESC LIMIT 1");
    }

    static MatchTournamentSeasonRow lockSeason(Connection c, int seasonId) throws SQLException {
        return DB.findOneByPkForUpdate(c, MatchTournamentSeasonRow.newBuilder().setSeasonId(seasonId).build())
                .orElseThrow(() -> new SQLException("tournament season row is missing season=" + seasonId));
    }

    static MatchTournamentSquadRow squad(Connection c, long squadId) throws SQLException {
        return DB.findOneByPk(c, MatchTournamentSquadRow.newBuilder().setSquadId(squadId).build()).orElse(null);
    }

    static MatchTournamentSquadRow lockSquad(Connection c, long squadId) throws SQLException {
        return DB.findOneByPkForUpdate(c, MatchTournamentSquadRow.newBuilder().setSquadId(squadId).build()).orElse(null);
    }

    static Map<Long, MatchTournamentSquadRow> squadsById(Connection c, Collection<Long> ids) throws SQLException {
        Map<Long, MatchTournamentSquadRow> out = new HashMap<>();
        for (MatchTournamentSquadRow row : DB.findAllByKvIn(c, MatchTournamentSquadRow.class, "squad_id", ids)) {
            out.put(row.getSquadId(), row);
        }
        return out;
    }

    /** 一场对局的两队（A、B），号升序加锁；没有的那一方为 null。热身只读不锁（见类注释的锁序）。 */
    static MatchTournamentSquadRow[] lockSides(Connection c, int phase, long squadAId, long squadBId) throws SQLException {
        Map<Long, MatchTournamentSquadRow> squads = new HashMap<>();
        for (long id : Stream.of(squadAId, squadBId).filter(id -> id != 0L).sorted(Long::compareUnsigned).toList()) {
            squads.put(id, phase == PHASE_WARMUP ? squad(c, id) : lockSquad(c, id));
        }
        return new MatchTournamentSquadRow[] {squads.get(squadAId), squads.get(squadBId)};
    }

    /** 进了对阵树的队（第一轮对局里的，至多 16 支），号升序。 */
    static List<Long> bracketSquadIds(Connection c, int seasonId) throws SQLException {
        return list(c, MatchTournamentMatchRow.class, "season_id=? AND phase=? AND round_index=1 AND is_third_place=0", seasonId, PHASE_KNOCKOUT)
                .stream().flatMap(m -> Stream.of(m.getSquadAId(), m.getSquadBId())).filter(id -> id != 0L)
                .distinct().sorted(Long::compareUnsigned).toList();
    }

    static MatchTournamentMatchRow lockMatch(Connection c, long matchId) throws SQLException {
        return DB.findOneByPkForUpdate(c, MatchTournamentMatchRow.newBuilder().setMatchId(matchId).build()).orElse(null);
    }

    /** 名单一律按角色（队长、首发、替补）、首发位、入队时间排。 */
    static List<MatchTournamentMemberRow> members(Connection c, long squadId) throws SQLException {
        return list(c, MatchTournamentMemberRow.class, "squad_id=? ORDER BY role, starter_slot, joined_ms", squadId);
    }

    /** 这名玩家本季所在的队；没有为 0。 */
    static long squadIdOf(Connection c, int seasonId, long playerId) throws SQLException {
        return number(c, "SELECT squad_id FROM match_tournament_member WHERE season_id=? AND player_id=?", seasonId, playerId);
    }

    /** 各局的 battle_id，下标是局序减一；判负没开打的那一局留 0 占位，回放按局序对得上。 */
    static List<Long> gameBattleIds(Connection c, long matchId) throws SQLException {
        List<Long> out = new ArrayList<>();
        for (MatchTournamentMatchGameRow game : list(c, MatchTournamentMatchGameRow.class,
                "match_id=? AND battle_id>0 ORDER BY game_index", matchId)) {
            while (out.size() + 1 < game.getGameIndex()) {
                out.add(0L);
            }
            out.add(game.getBattleId());
        }
        return out;
    }

    /** 写对局行时的新版本号：取时钟，但严格大于这一行上一次写入（只改 SQL 的写法是 {@code GREATEST(?,updated_ms+1)}）。 */
    static long nextStamp(long now, long previousUpdatedMs) {
        return Math.max(now, previousUpdatedMs + 1);
    }

    /** 作废一支队还没应答的邀请。 */
    static void expireInvites(Connection c, Collection<Long> squadIds) throws SQLException {
        exec(c, "UPDATE match_tournament_invite SET state=? WHERE squad_id IN(" + marks(squadIds.size()) + ") AND state=?",
                INVITE_EXPIRED, squadIds, INVITE_PENDING);
    }

    // ---- 玩家角色行 ----

    /**
     * 玩家的每一笔写入都先锁本人的角色行、一直持有到提交：删角先删这一行、再清他的锦标赛数据（{@link TournamentPurge}），
     * 锁到了就一定排在清理之前；行没了说明已删角，拒绝，不再给他留下新的一行。
     */
    static void lockRole(Connection c, long playerId) throws SQLException {
        if (!roleLocked(c, playerId)) {
            throw new TournamentStore.DomainException(MatchErrorTip.match_error.kMatchInternal_VALUE);
        }
    }

    static boolean roleLocked(Connection c, long playerId) throws SQLException {
        return !numbers(c, "SELECT player_id FROM player WHERE player_id=? FOR UPDATE", playerId).isEmpty();
    }

    // ---- 分片计数 ----

    /** 把一个号均匀落到 2 的 {@code bits} 次方片里。先乘再取高位，不依赖号本身哪几位是均匀的。 */
    private static int spread(long id, int bits) {
        return (int) (id * 0x9E3779B97F4A7C15L >>> 64 - bits);
    }

    /**
     * 一项计数加减，按发起者的玩家号落片：同一人前后两次改动落在同一片，片内不会减成负数。与它对应的明细在同一事务里改。
     * 片行是热点，放在事务的最后几条语句里改。
     */
    static void addTally(Connection c, int seasonId, int kind, long subjectId, long actorId, int delta, long now) throws SQLException {
        exec(c, "INSERT INTO match_tournament_tally(shard_id,season_id,tally_kind,subject_id,tally_count,updated_ms) VALUES(?,?,?,?,?,?)"
                        + " ON DUPLICATE KEY UPDATE tally_count=tally_count+VALUES(tally_count),updated_ms=VALUES(updated_ms)",
                spread(actorId, TALLY_SHARD_BITS), seasonId, kind, subjectId, delta, now);
    }

    /** 一批对象的计数（各片之和）；没有计数的不在结果里，按 0 算。片号打头的主键逐片点查，不扫整季。 */
    static Map<Long, Integer> tallySums(Connection c, int seasonId, int kind, Collection<Long> subjectIds) throws SQLException {
        if (subjectIds.isEmpty()) {
            return Map.of();
        }
        try (PreparedStatement ps = prepare(c, "SELECT subject_id,SUM(tally_count) FROM match_tournament_tally WHERE shard_id IN(" + ALL_SHARDS
                + ") AND season_id=? AND tally_kind=? AND subject_id IN(" + marks(subjectIds.size()) + ") GROUP BY subject_id",
                seasonId, kind, subjectIds); ResultSet rs = ps.executeQuery()) {
            Map<Long, Integer> out = new HashMap<>();
            while (rs.next()) {
                int sum = rs.getInt(2);
                if (sum > 0) {
                    out.put(rs.getBigDecimal(1).longValue(), sum);
                }
            }
            return out;
        }
    }

    // ---- 闸 ----

    /** 锁 {@code key}（战队号或玩家号）落到的那一条闸。闸行第一次用到时插上、之后不删：行不存在时 FOR UPDATE 什么都锁不住。 */
    static void lockGate(Connection c, int seasonId, int kind, long key) throws SQLException {
        int stripe = spread(key, GATE_STRIPE_BITS);
        String lock = "SELECT stripe_id FROM match_tournament_gate WHERE stripe_id=? AND season_id=? AND gate_kind=? FOR UPDATE";
        if (numbers(c, lock, stripe, seasonId, kind).isEmpty()) {
            exec(c, "INSERT INTO match_tournament_gate(stripe_id,season_id,gate_kind) VALUES(?,?,?) ON DUPLICATE KEY UPDATE gate_kind=VALUES(gate_kind)",
                    stripe, seasonId, kind);
            numbers(c, lock, stripe, seasonId, kind);
        }
    }

    /**
     * 锁一种闸的全部条：正在做的事务提交了才拿得到，之后来的锁住自己那一条以后读到新状态就不做。一季每种只做一次（切淘汰赛、结算开工）。
     * 先把没用过的条补齐，再一条语句全锁上。
     */
    static void lockAllGates(Connection c, int seasonId, int kind) throws SQLException {
        List<Object> rows = new ArrayList<>(GATE_STRIPES * 3);
        for (int stripe = 0; stripe < GATE_STRIPES; stripe++) {
            rows.addAll(List.of(stripe, seasonId, kind));
        }
        exec(c, "INSERT INTO match_tournament_gate(stripe_id,season_id,gate_kind) VALUES" + rowMarks(GATE_STRIPES, 3)
                + " ON DUPLICATE KEY UPDATE gate_kind=VALUES(gate_kind)", rows);
        numbers(c, "SELECT stripe_id FROM match_tournament_gate WHERE stripe_id<? AND season_id=? AND gate_kind=? FOR UPDATE",
                GATE_STRIPES, seasonId, kind);
    }
}
