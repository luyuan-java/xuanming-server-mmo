package com.game.rank;

import static com.game.discovery.sql.AuthorityJdbc.u64;

import com.game.api.asset.MailGrants;
import com.game.common.deadline.Deadline;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.discovery.sql.AuthorityIds;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.proto.rank.*;
import com.game.table.CommonErrorTip;
import com.game.table.RankErrorTip;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.function.IntPredicate;
import java.util.function.LongSupplier;

/**
 * 生产者游标、分数、封榜快照、发信意图同一TiDB权威；不从Redis排序推导资产奖励。
 *
 * <p>锁序只有一条：榜行 → 片行（按片号升序）→ 分数行（docs/design/leaderboard.md）。写分先锁自己那一片的行、不碰榜行，
 * 本片还没有行时才锁榜行、在榜行锁里建。封榜、摘榜、隐藏整代先锁榜行，再按片号升序锁本代全部片行：建片行要先拿榜行锁，
 * 所以它们锁住的就是本代此刻全部的片行，之后不会冒出新的。
 */
public final class RankStore {
    public static final class Reject extends RuntimeException {
        final int tip;
        Reject(int tip) {
            this.tip = tip;
        }
    }
    static final int INVALID = CommonErrorTip.common_error.kInvalidParameter_VALUE;
    static final int NOT_FOUND = RankErrorTip.rank_error.kRankBoardNotFound_VALUE;
    static final int CLOSED = RankErrorTip.rank_error.kRankGenerationClosed_VALUE;
    static final int CONFLICT = RankErrorTip.rank_error.kRankRequestConflict_VALUE;
    static final int CURSOR = RankErrorTip.rank_error.kRankSettlementPending_VALUE;
    private static final int OPEN = RankGenerationState.RANK_GENERATION_OPEN_VALUE;
    private static final int SEALED = RankGenerationState.RANK_GENERATION_SEALED_VALUE;
    /** 来源片号的上限（不含）。封榜、摘榜、隐藏整代要锁住本代全部片行，片数必须有界；现有生产者 match 用 64 片。 */
    static final int MAX_SOURCE_SHARDS = 1024;
    /** 别的片抢先插入了同一个新实体时，整笔最多跑几遍。 */
    private static final int MAX_SUBMIT_ATTEMPTS = 3;
    /** 精确名次上限：翻页与范围计数只数到第 N 名，之后显示「N+」（rank=0, beyond_rank_limit=true）。 */
    public static final long RANK_EXACT_LIMIT = 10_000L;
    private static final String RANK_INDEX_ORDER = "order_key,achieved_ms,entity_id";
    private static final String RANK_INDEX_ORDER_REVERSE = "order_key DESC,achieved_ms DESC,entity_id DESC";
    private static final String AHEAD_OF_TUPLE =
            "(order_key<? OR (order_key=? AND achieved_ms<?) OR (order_key=? AND achieved_ms=? AND entity_id<?))";
    private static final String BEHIND_OF_TUPLE =
            "(order_key>? OR (order_key=? AND achieved_ms>?) OR (order_key=? AND achieved_ms=? AND entity_id>?))";
    private final AuthorityJdbc sql;
    private final AuthorityIds ids;
    private final IntPredicate items;
    private final LongSupplier clock;
    private final long rankLimit;
    public RankStore(AuthorityJdbc sql, AuthorityIds ids, IntPredicate items, LongSupplier clock) {
        this(sql, ids, items, clock, RANK_EXACT_LIMIT);
    }
    RankStore(AuthorityJdbc sql, AuthorityIds ids, IntPredicate items, LongSupplier clock, long rankLimit) {
        if (rankLimit <= 0)
            throw new IllegalArgumentException("rankLimit must be positive");
        this.sql = sql;
        this.ids = ids;
        this.items = items;
        this.clock = clock;
        this.rankLimit = rankLimit;
    }
    /** 升序榜原值，降序榜按位取反（~score = -score-1，覆盖全部 int64 无溢出），统一与名次索引同向。 */
    static long orderKey(boolean ascending, long score) {
        return ascending ? score : ~score;
    }
    private static Object U(long v) {
        return u64(v);
    }
    private static void require(boolean condition, int tip) {
        if (!condition)
            throw new Reject(tip);
    }
    private static final String BC = "board_id,board_type,scope,scope_id,period,generation,producer,source_epoch,"
                                     + "ascending,state,settlement_id,open_request_hash,deleted_ms";
    private record Board(long id, int type, int scope, long scopeId, String period, long generation, String producer, long epoch,
            boolean ascending, int state, long settlement, String openHash, long deleted) {
        RankBoardKey key() {
            return RankBoardKey.newBuilder()
                    .setBoardType(type)
                    .setScopeValue(scope)
                    .setScopeId(scopeId)
                    .setPeriod(period)
                    .setGeneration(generation)
                    .build();
        }
    }
    private static Board board(ResultSet r) throws SQLException {
        return new Board(u64(r, 1), r.getInt(2), r.getInt(3), u64(r, 4), r.getString(5), u64(r, 6), r.getString(7), u64(r, 8),
                r.getBoolean(9), r.getInt(10), u64(r, 11), r.getString(12), u64(r, 13));
    }
    private static boolean valid(RankBoardKey key, boolean open) {
        return key.getBoardType() != 0 && key.getScopeValue() >= 1 && key.getScopeValue() <= 4 && key.getPeriodBytes().size() <= 64
                && (!open || (!key.getPeriod().isEmpty() && key.getGeneration() != 0));
    }
    private static Board lockBoard(AuthorityJdbc.Session s, long id) throws SQLException {
        return s.one("SELECT " + BC + " FROM rank_board WHERE board_id=? FOR UPDATE", RankStore::board, U(id));
    }
    /** 写分与封榜共用的前提：榜在、调用方是开榜方、代次与来源纪元对得上、没有被隐藏。 */
    private static void requireCurrent(Board b, String caller, long generation, long epoch) {
        require(b != null, NOT_FOUND);
        require(b.producer.equals(caller), INVALID);
        require(b.generation == generation && b.epoch == epoch && b.deleted == 0, CONFLICT);
    }
    /** 一片的行：{@code committed} 是本片已落账到的游标，{@code entries} 是记在本片名下的实体数。 */
    private record Shard(int number, long committed, long entries) {}
    private static final String SHARD = "SELECT source_shard,committed_cursor,entries FROM rank_board_shard WHERE board_id=? AND generation=?";
    private static Shard shard(ResultSet r) throws SQLException {
        return new Shard(r.getInt(1), u64(r, 2), u64(r, 3));
    }
    /** @return 锁住的本片行；本片还没有行时为 null */
    private static Shard lockShard(AuthorityJdbc.Session s, long board, long generation, int number) throws SQLException {
        return s.one(SHARD + " AND source_shard=? FOR UPDATE", RankStore::shard, U(board), U(generation), number);
    }
    /** 按片号升序锁住本代全部片行。调用方必须已持榜行锁。 */
    private static List<Shard> lockAllShards(AuthorityJdbc.Session s, Board b) throws SQLException {
        return s.list(SHARD + " ORDER BY source_shard FOR UPDATE", RankStore::shard, U(b.id), U(b.generation));
    }
    /** 一条多行 INSERT；{@code args} 按列序逐行排好，没有行就什么都不做。 */
    private static void insertRows(AuthorityJdbc.Session s, String table, String columns, List<Object> args, String onDuplicate)
            throws SQLException {
        if (args.isEmpty())
            return;
        int width = columns.split(",").length;
        String row = "(" + String.join(",", Collections.nCopies(width, "?")) + ")";
        s.update("INSERT INTO " + table + " (" + columns + ") VALUES "
                         + String.join(",", Collections.nCopies(args.size() / width, row)) + onDuplicate,
                args.toArray());
    }
    public OpenRankGenerationResponse open(String caller, OpenRankGenerationRequest in, Deadline d) throws SQLException {
        require(valid(in.getBoard(), true) && caller.equals(in.getProducer()) && in.getSourceEpoch() != 0 && in.getRequestId() != 0,
                INVALID);
        long id = ids.next(d);
        String hash = ServiceCallSignatures.digest(in);
        var k = in.getBoard();
        return sql.tx(d, s -> {
            s.update("INSERT IGNORE INTO rank_board "
                     + "(board_id,board_type,scope,scope_id,period,generation,producer,source_epoch,ascending,state,"
                     + "settlement_id,open_request_id,open_request_hash,created_ms,sealed_ms,deleted_ms) VALUES "
                     + "(?,?,?,?,?,?,?,?,?,1,0,?,?,?,0,0)",
                    U(id), k.getBoardType(), k.getScopeValue(), U(k.getScopeId()), k.getPeriod(), U(k.getGeneration()), caller,
                    U(in.getSourceEpoch()), in.getAscending() ? 1 : 0, U(in.getRequestId()), hash, clock.getAsLong());
            var b = s.one("SELECT " + BC
                            + " FROM rank_board WHERE board_type=? AND scope=? AND scope_id=? AND period=? AND generation=? FOR UPDATE",
                    RankStore::board, k.getBoardType(), k.getScopeValue(), U(k.getScopeId()), k.getPeriod(), U(k.getGeneration()));
            require(b != null && b.openHash.equals(hash) && b.deleted == 0, CONFLICT);
            return OpenRankGenerationResponse.newBuilder().setBoardId(b.id).setDuplicated(b.id != id).build();
        });
    }

    /** 一个实体在本代的分数行里合并时要用的列。 */
    private record Score(long entity, long score, long achieved, long version) {}
    private static final String SCORE_COLUMNS = "board_id,generation,entity_id,score,order_key,achieved_ms,source_cursor,score_version";

    /** 这一批要新插入的实体刚被别的片的批次抢先插入。整笔回滚重跑即可：重跑时那一行已经在，会被锁住再按现值合并。 */
    private static final class ScoreInsertRace extends SQLException {
        ScoreInsertRace(SQLException duplicate) {
            super("rank entity was inserted concurrently", duplicate);
        }
    }

    /**
     * 写一批分数。游标与幂等按来源片各自连续：同片的批次由本片的行串行，不同片互不等待；
     * 同一实体被两片同时改，靠分数行的行锁串行，两边都把它当新实体插入时后到的一笔重跑。
     */
    public SubmitRankScoresResponse submit(String caller, SubmitRankScoresRequest in, Deadline d) throws SQLException {
        require(in.getBoardId() != 0 && in.getGeneration() != 0 && in.getSourceEpoch() != 0 && in.getSourceCursor() != 0
                        && in.getRequestId() != 0 && in.getSourceShard() >= 0 && in.getSourceShard() < MAX_SOURCE_SHARDS
                        && in.getEntriesCount() > 0 && in.getEntriesCount() <= 128
                        && in.getModeValue() >= RankSubmitMode.RANK_SUBMIT_SET_IF_HIGHER_VALUE
                        && in.getModeValue() <= RankSubmitMode.RANK_SUBMIT_INCREMENT_VALUE,
                INVALID);
        var sorted = new ArrayList<>(in.getEntriesList());
        sorted.sort((a, b) -> Long.compareUnsigned(a.getEntityId(), b.getEntityId()));
        long prior = 0;
        for (var e : sorted) {
            require(e.getEntityId() != 0 && e.getEntityId() != prior && e.getAchievedMs() != 0, INVALID);
            prior = e.getEntityId();
        }
        String hash = ServiceCallSignatures.digest(in);
        for (int attempt = 1;; attempt++) {
            try {
                return sql.tx(d, s -> submitOnce(s, caller, in, sorted, hash));
            } catch (ScoreInsertRace race) {
                if (attempt == MAX_SUBMIT_ATTEMPTS)
                    throw race;
            }
        }
    }

    private SubmitRankScoresResponse submitOnce(AuthorityJdbc.Session s, String caller, SubmitRankScoresRequest in,
            List<RankScoreInput> sorted, String hash) throws SQLException {
        long id = in.getBoardId(), generation = in.getGeneration(), cursor = in.getSourceCursor();
        int number = in.getSourceShard();
        // 已有片行时榜行只普通读：事务是读已提交，封榜、摘榜要先拿到全部片行锁才能提交，持着片锁读到的就是提交点的榜行。
        // 还没有片行就要在榜行锁里建，才和它们互斥；拿到榜行锁再看一次，同一片的另一笔可能刚建好。
        Shard shard = lockShard(s, id, generation, number);
        boolean locked = shard == null;
        var b = locked ? lockBoard(s, id) : s.one("SELECT " + BC + " FROM rank_board WHERE board_id=?", RankStore::board, U(id));
        if (locked)
            shard = lockShard(s, id, generation, number);
        requireCurrent(b, caller, generation, in.getSourceEpoch());
        long committed = shard == null ? 0 : shard.committed;
        if (Long.compareUnsigned(cursor, committed) <= 0) {
            String accepted = s.one("SELECT request_hash FROM rank_input_receipt WHERE board_id=? AND generation=? AND source_shard=? AND source_cursor=?",
                    r -> r.getString(1), U(id), U(generation), number, U(cursor));
            if (accepted == null)
                throw new SQLException("rank input receipt is missing below the committed cursor");
            require(accepted.equals(hash), CONFLICT);
            return SubmitRankScoresResponse.newBuilder().setCommittedCursor(committed).setDuplicated(true).build();
        }
        require(b.state == OPEN, CLOSED);
        require(committed != -1L && cursor == committed + 1, CURSOR);

        // 摘榜在这一代内是终局：被摘的实体跳过，这一批照样推进游标，其他实体照常写
        var batch = new ArrayList<Object>(List.of(U(id), U(generation)));
        for (var e : sorted) batch.add(U(e.getEntityId()));
        String marks = String.join(",", Collections.nCopies(sorted.size(), "?"));
        var removed = new HashSet<>(s.list("SELECT entity_id FROM rank_removed_entry WHERE board_id=? AND generation=? AND entity_id IN (" + marks + ")",
                r -> u64(r, 1), batch.toArray()));
        // 锁住已有的行：读到的就是提交点的值，合并不会拿旧值盖掉别的片刚写的分数
        var existing = new HashMap<Long, Score>();
        for (var row : s.list("SELECT entity_id,score,achieved_ms,score_version FROM rank_score WHERE board_id=? AND generation=? AND entity_id IN (" + marks
                                + ") ORDER BY entity_id FOR UPDATE",
                     r -> new Score(u64(r, 1), r.getLong(2), u64(r, 3), u64(r, 4)), batch.toArray()))
            existing.put(row.entity, row);
        var merged = new ArrayList<Object>();
        var fresh = new ArrayList<Object>();
        long added = 0;
        for (var e : sorted) {
            if (removed.contains(e.getEntityId()))
                continue;
            Score old = existing.get(e.getEntityId());
            // 不同片的批次到达顺序不代表发生顺序：带版本时旧版本迟到直接跳过，否则榜分会退回旧值
            if (old != null && e.getScoreVersion() != 0 && Long.compareUnsigned(e.getScoreVersion(), old.version) <= 0)
                continue;
            long score = e.getScore();
            if (in.getMode() == RankSubmitMode.RANK_SUBMIT_INCREMENT) {
                try {
                    score = Math.addExact(old == null ? 0 : old.score, score);
                } catch (ArithmeticException overflow) {
                    throw new Reject(INVALID);
                }
            }
            if (in.getMode() == RankSubmitMode.RANK_SUBMIT_SET_IF_HIGHER && old != null
                    && (b.ascending ? score >= old.score : score <= old.score))
                continue;
            // 带版本的生产者自己定达成时刻，与到达顺序无关；不带版本的分数变了才更新
            long achieved = old == null || score != old.score || e.getScoreVersion() != 0 ? e.getAchievedMs() : old.achieved;
            Collections.addAll(old == null ? fresh : merged, U(id), U(generation), U(e.getEntityId()), score, orderKey(b.ascending, score),
                    U(achieved), U(cursor), U(e.getScoreVersion()));
            if (old == null)
                added++;
        }
        insertRows(s, "rank_score", SCORE_COLUMNS, merged,
                " ON DUPLICATE KEY UPDATE score=VALUES(score),order_key=VALUES(order_key),achieved_ms=VALUES(achieved_ms),"
                        + "source_cursor=VALUES(source_cursor),score_version=VALUES(score_version)");
        try {
            // 新实体不带 ON DUPLICATE KEY：别的片可能刚插入同一个实体，这里没锁住过它，盖上去就丢了对方的分数
            insertRows(s, "rank_score", SCORE_COLUMNS, fresh, "");
        } catch (SQLException e) {
            throw duplicateKey(e) ? new ScoreInsertRace(e) : e;
        }
        s.update("INSERT INTO rank_input_receipt (board_id,generation,source_shard,source_cursor,request_id,request_hash,committed_ms) VALUES "
                 + "(?,?,?,?,?,?,?)",
                U(id), U(generation), number, U(cursor), U(in.getRequestId()), hash, clock.getAsLong());
        if (shard == null)
            s.update("INSERT INTO rank_board_shard (board_id,generation,source_shard,committed_cursor,entries) VALUES (?,?,?,?,?)",
                    U(id), U(generation), number, U(cursor), added);
        else
            s.update("UPDATE rank_board_shard SET committed_cursor=?,entries=entries+? WHERE board_id=? AND generation=? AND source_shard=?",
                    U(cursor), added, U(id), U(generation), number);
        return SubmitRankScoresResponse.newBuilder().setCommittedCursor(cursor).build();
    }

    /** 1062 是 MySQL / TiDB 的错误号，23505 是 H2 的 SQLState（单测）。 */
    private static boolean duplicateKey(SQLException e) {
        return e.getErrorCode() == 1062 || "23505".equals(e.getSQLState());
    }

    /** 一笔事务内留下完整快照与全部发信意图，不靠事后补扫生成缺的奖励。 */
    public FreezeRankGenerationResponse freeze(String caller, FreezeRankGenerationRequest in, Deadline d) throws SQLException {
        int top = in.getTopN() == 0 ? 100 : in.getTopN();
        require(in.getBoardId() != 0 && in.getGeneration() != 0 && in.getSourceEpoch() != 0 && in.getRequestId() != 0 && top > 0
                        && top <= 1000 && in.getRewardsCount() <= 100,
                INVALID);
        var rewarded = new BitSet(top + 1);
        for (var tier : in.getRewardsList()) {
            require(tier.getFirstRank() > 0 && tier.getLastRank() >= tier.getFirstRank() && tier.getLastRank() <= top
                            && tier.hasAttachments(),
                    INVALID);
            var grants = MailGrants.bundle(tier.getAttachments(), items);
            require(grants.getCurrenciesCount() + grants.getItemsCount() > 0, INVALID);
            for (int p = tier.getFirstRank(); p <= tier.getLastRank(); p++) {
                require(!rewarded.get(p), INVALID);
                rewarded.set(p);
            }
        }
        String hash = ServiceCallSignatures.digest(in);
        long settlement = ids.next(d);
        long[] rewardIds = new long[top];
        for (int i = 0; i < top; i++)
            if (rewarded.get(i + 1))
                rewardIds[i] = ids.next(d);
        return sql.tx(d, s -> {
            var b = lockBoard(s, in.getBoardId());
            requireCurrent(b, caller, in.getGeneration(), in.getSourceEpoch());
            if (b.settlement != 0) {
                var old = s.one("SELECT request_hash,winner_count FROM rank_settlement WHERE settlement_id=?",
                        r -> new Object[] {r.getString(1), u64(r, 2)}, U(b.settlement));
                require(old != null && hash.equals(old[0]), CONFLICT);
                return FreezeRankGenerationResponse.newBuilder()
                        .setSettlementId(b.settlement)
                        .setWinnerCount((Long) old[1])
                        .setDuplicated(true)
                        .build();
            }
            require(b.state == OPEN, CLOSED);
            // 锁住全部片行：在途的批次都已提交或还没开始，之后的批次读到封榜状态被拒。
            // 生产者报的是各片最终游标之和，少一批都不能封：那一批的分数会永远丢在榜外
            long finalCursor = 0;
            for (var shard : lockAllShards(s, b)) finalCursor += shard.committed;
            require(finalCursor == in.getExpectedSourceCursor(), CURSOR);
            var winners = s.list("SELECT entity_id,score,achieved_ms FROM rank_score WHERE board_id=? AND generation=? ORDER BY "
                            + RANK_INDEX_ORDER + " LIMIT ?",
                    r -> new long[] {u64(r, 1), r.getLong(2), u64(r, 3)}, U(b.id), U(b.generation), top);
            long now = clock.getAsLong();
            s.update("INSERT INTO rank_settlement "
                     + "(settlement_id,board_id,generation,source_epoch,final_cursor,request_id,request_hash,winner_count,sealed_ms) "
                     + "VALUES (?,?,?,?,?,?,?,?,?)",
                    U(settlement), U(b.id), U(b.generation), U(b.epoch), U(finalCursor), U(in.getRequestId()), hash, winners.size(), now);
            var snapshots = new ArrayList<Object>();
            var rewards = new ArrayList<Object>();
            for (int place = 1; place <= winners.size(); place++) {
                var w = winners.get(place - 1);
                Collections.addAll(snapshots, U(settlement), place, U(w[0]), w[1], U(w[2]));
                for (var tier : in.getRewardsList())
                    if (place >= tier.getFirstRank() && place <= tier.getLastRank())
                        // 过期时刻在这里写定，之后每次重投原样带上：重启、换副本都不改变载荷摘要
                        Collections.addAll(rewards, U(rewardIds[place - 1]), U(settlement), U(w[0]), place, tier.getAttachments().toByteArray(),
                                REWARD_PENDING, 0L, now, 0L, 0L, 0, now, now, now + RankRewardPolicy.MAIL_WINDOW_MS);
            }
            // 前 N 名最多 1000 个：各一条多行语句写完，逐行写会在持着榜行与全部片行锁时跑上千次往返
            insertRows(s, "rank_snapshot", "settlement_id,`rank`,entity_id,score,achieved_ms", snapshots, "");
            insertRows(s, "rank_mail_reward", "reward_id,settlement_id,player_id,`rank`,attachments,status,mail_id,next_attempt_ms,"
                    + "lease_until_ms,lease_token,attempts,created_ms,updated_ms,expire_ms", rewards, "");
            s.update("UPDATE rank_board SET state=?,settlement_id=?,sealed_ms=? WHERE board_id=?", SEALED, U(settlement), now, U(b.id));
            return FreezeRankGenerationResponse.newBuilder().setSettlementId(settlement).setWinnerCount(winners.size()).build();
        });
    }
    /** 后台管理（经双人复核）的调用方名。 */
    public static final String ADMIN_CALLER = "admin";
    /**
     * 摘掉一个实体，或隐藏整代（{@code hide}）。开榜方可以摘自己榜上的、隐藏自己的整代；后台可以摘任意榜上的单个实体。
     * 整代隐藏只许开榜方：系统开的榜被隐藏之后，开榜方的提交会一直失败，这一步要它自己做。
     *
     * @return 同一请求的重放，这次什么都没做
     */
    public boolean remove(String caller, RemoveRankEntryRequest in, boolean hide, Deadline d) throws SQLException {
        require(in.getBoardId() != 0 && in.getGeneration() != 0 && in.getRequestId() != 0
                        && (hide ? in.getEntityId() == 0 : in.getEntityId() != 0),
                INVALID);
        String hash = (hide ? "hide:" : "remove:") + ServiceCallSignatures.digest(in);
        return sql.tx(d, s -> {
            var b = lockBoard(s, in.getBoardId());
            require(b != null, NOT_FOUND);
            require(b.producer.equals(caller) || (!hide && ADMIN_CALLER.equals(caller)), INVALID);
            require(b.generation == in.getGeneration(), CONFLICT);
            var old = s.one("SELECT request_hash FROM rank_mutation WHERE board_id=? AND generation=? AND request_id=?",
                    r -> r.getString(1), U(b.id), U(b.generation), U(in.getRequestId()));
            if (old != null) {
                require(old.equals(hash), CONFLICT);
                return true;
            }
            require(hide || (b.state == OPEN && b.deleted == 0), CLOSED);
            // 写分只锁自己那一片：不锁全部片行的话，在途的批次会把人写回榜上，或写进已隐藏的一代
            var shards = lockAllShards(s, b);
            long now = clock.getAsLong();
            if (hide) {
                s.update("UPDATE rank_board SET deleted_ms=? WHERE board_id=?", now, U(b.id));
            } else {
                // 墓碑与删分同一事务：批次的到达顺序不代表发生顺序，没有墓碑时迟到的旧批次会把人带回榜上
                s.update("INSERT INTO rank_removed_entry (board_id,generation,entity_id,removed_ms) VALUES (?,?,?,?) "
                         + "ON DUPLICATE KEY UPDATE removed_ms=removed_ms",
                        U(b.id), U(b.generation), U(in.getEntityId()), now);
                deleteScore(s, b, shards, in.getEntityId());
            }
            s.update("INSERT INTO rank_mutation (request_hash,board_id,generation,request_id,created_ms) VALUES (?,?,?,?,?)", hash, U(b.id),
                    U(b.generation), U(in.getRequestId()), now);
            return false;
        });
    }
    /** 删掉实体的分数行；真的删到时从片号最小、计数不为 0 的片行减一：只有各片之和有意义，全部片行都锁着，减哪一行都对。 */
    private static void deleteScore(AuthorityJdbc.Session s, Board b, List<Shard> shards, long entity) throws SQLException {
        if (s.update("DELETE FROM rank_score WHERE board_id=? AND generation=? AND entity_id=?", U(b.id), U(b.generation), U(entity)) == 0)
            return;
        for (var shard : shards)
            if (shard.entries != 0) {
                if (s.update("UPDATE rank_board_shard SET entries=entries-1 WHERE board_id=? AND generation=? AND source_shard=? AND entries>0",
                            U(b.id), U(b.generation), shard.number) == 1)
                    return;
                break;
            }
        // 计数与分数行对不上，只可能是数据被绕过本服务改过：整笔回滚，不把计数夹到 0 了事
        throw new SQLException("rank entry count does not match the scores");
    }
    private Board lookup(AuthorityJdbc.Session s, RankBoardKey key) throws SQLException {
        require(valid(key, false), INVALID);
        String query = "SELECT " + BC + " FROM rank_board WHERE board_type=? AND scope=? AND scope_id=? AND deleted_ms=0";
        var args = new ArrayList<Object>(List.of(key.getBoardType(), key.getScopeValue(), U(key.getScopeId())));
        if (!key.getPeriod().isEmpty()) {
            query += " AND period=?";
            args.add(key.getPeriod());
        }
        if (key.getGeneration() != 0) {
            query += " AND generation=?";
            args.add(U(key.getGeneration()));
        }
        query += key.getPeriod().isEmpty() ? " ORDER BY created_ms DESC,board_id DESC LIMIT 1" : " ORDER BY generation DESC LIMIT 1";
        var b = s.one(query, RankStore::board, args.toArray());
        require(b != null, NOT_FOUND);
        return b;
    }
    private static RankEntry.Builder rawEntry(ResultSet r) throws SQLException {
        return RankEntry.newBuilder().setEntityId(u64(r, 1)).setScore(r.getLong(2)).setAchievedMs(u64(r, 3));
    }
    private record RankedSelf(RankEntry.Builder entry, long orderKey, long ahead, boolean capped) {}
    record PageWindow(long page, long pages, long offset, long rows) {}

    /** 纯函数分页窗口：按 min(total, limit) 算总页数，末页截在第 limit 名为止。 */
    static PageWindow pageWindowFor(long total, long requestedPage, int size, long limit) {
        long ranked = Long.compareUnsigned(total, limit) < 0 ? total : limit;
        long pages = Math.max(1L, (ranked + size - 1L) / size);
        long selected = Math.min(Math.max(requestedPage, 1L), pages);
        long offset = (selected - 1L) * size;
        long rows = Math.max(0L, Math.min(size, ranked - offset));
        return new PageWindow(selected, pages, offset, rows);
    }

    static long positionAround(RankedSelf self, long delta) {
        return self.capped ? 0L : self.ahead + 1L + delta;
    }

    static RankEntry rankOrBeyond(RankEntry.Builder entry, long rank, long limit) {
        if (rank <= 0L || Long.compareUnsigned(rank, limit) > 0) {
            return entry.setRank(0L).setBeyondRankLimit(true).build();
        }
        return entry.setRank(rank).setBeyondRankLimit(false).build();
    }

    private static RankedSelf selfRank(AuthorityJdbc.Session s, Board b, long player, long countCap) throws SQLException {
        var row = s.one("SELECT score,order_key,achieved_ms FROM rank_score WHERE board_id=? AND generation=? AND entity_id=?",
                r -> new long[] {r.getLong(1), r.getLong(2), u64(r, 3)}, U(b.id), U(b.generation), U(player));
        if (row == null)
            return null;
        long score = row[0], key = row[1], achieved = row[2];
        long ahead = s.count("SELECT COUNT(*) FROM (SELECT 1 FROM rank_score WHERE board_id=? AND generation=? AND "
                        + AHEAD_OF_TUPLE + " LIMIT ?) AS ahead",
                U(b.id), U(b.generation), key, key, U(achieved), key, U(achieved), U(player), countCap);
        var entry = RankEntry.newBuilder().setEntityId(player).setScore(score).setAchievedMs(achieved);
        return new RankedSelf(entry, key, ahead, ahead >= countCap);
    }

    public GetRankPageResponse page(long player, GetRankPageRequest in, Deadline d) throws SQLException {
        require(player != 0, INVALID);
        int size = in.getPageSize() == 0 ? 20 : Math.min(in.getPageSize(), 50);
        long requested = in.getPage() == 0 ? 1 : Integer.toUnsignedLong(in.getPage());
        require(size > 0, INVALID);
        return sql.snapshot(d, s -> {
            var b = lookup(s, in.getBoard());
            long total = s.count("SELECT COALESCE(SUM(entries),0) FROM rank_board_shard WHERE board_id=? AND generation=?", U(b.id),
                    U(b.generation));
            PageWindow win = pageWindowFor(total, requested, size, rankLimit);
            var out = GetRankPageResponse.newBuilder()
                              .setBoard(b.key())
                              .setStateValue(b.state)
                              .setTotalCount(total)
                              .setPage((int) win.page)
                              .setPageSize(size)
                              .setPageCount(win.pages)
                              .setRankLimit(rankLimit);
            if (win.rows > 0) {
                var pageRows = s.list("SELECT entity_id,score,achieved_ms FROM rank_score WHERE board_id=? AND generation=? ORDER BY "
                                + RANK_INDEX_ORDER + " LIMIT ? OFFSET ?",
                        RankStore::rawEntry, U(b.id), U(b.generation), win.rows, win.offset);
                for (int i = 0; i < pageRows.size(); i++) {
                    RankEntry built = pageRows.get(i).setRank(win.offset + i + 1L).setBeyondRankLimit(false).build();
                    out.addEntries(built);
                    if (built.getEntityId() == player)
                        out.setSelf(built);
                }
            }
            if (!out.hasSelf()) {
                RankedSelf self = selfRank(s, b, player, rankLimit);
                if (self != null)
                    out.setSelf(rankOrBeyond(self.entry, positionAround(self, 0L), rankLimit));
            }
            return out.build();
        });
    }
    public GetRankAroundResponse around(long player, GetRankAroundRequest in, Deadline d) throws SQLException {
        require(player != 0, INVALID);
        int radius = in.getRadius() == 0 ? 10 : Math.min(in.getRadius(), 25);
        require(radius > 0, INVALID);
        return sql.snapshot(d, s -> {
            var b = lookup(s, in.getBoard());
            var out = GetRankAroundResponse.newBuilder().setBoard(b.key()).setRankLimit(rankLimit);
            RankedSelf self = selfRank(s, b, player, rankLimit + radius);
            if (self == null)
                return out.build();
            long key = self.orderKey, achieved = self.entry.getAchievedMs();
            var before = s.list("SELECT entity_id,score,achieved_ms FROM rank_score WHERE board_id=? AND generation=? AND "
                            + AHEAD_OF_TUPLE + " ORDER BY " + RANK_INDEX_ORDER_REVERSE + " LIMIT ?",
                    RankStore::rawEntry, U(b.id), U(b.generation), key, key, U(achieved), key, U(achieved), U(player), radius);
            var after = s.list("SELECT entity_id,score,achieved_ms FROM rank_score WHERE board_id=? AND generation=? AND "
                            + BEHIND_OF_TUPLE + " ORDER BY " + RANK_INDEX_ORDER + " LIMIT ?",
                    RankStore::rawEntry, U(b.id), U(b.generation), key, key, U(achieved), key, U(achieved), U(player), radius);
            for (int i = before.size() - 1; i >= 0; i--) {
                out.addEntries(rankOrBeyond(before.get(i), positionAround(self, -(i + 1L)), rankLimit));
            }
            RankEntry selfBuilt = rankOrBeyond(self.entry, positionAround(self, 0L), rankLimit);
            out.addEntries(selfBuilt);
            out.setSelf(selfBuilt);
            for (int i = 0; i < after.size(); i++) {
                out.addEntries(rankOrBeyond(after.get(i), positionAround(self, i + 1L), rankLimit));
            }
            return out.build();
        });
    }
    /** 榜奖行的状态。放弃是终态：过期后的核对仍被邮件明确拒收，或尝试次数到顶；行原样保留，人工核对后处理。 */
    static final int REWARD_PENDING = 1, REWARD_DELIVERED = 2, REWARD_ABANDONED = 3;
    public record Due(long id, long nextAttemptMs) {}
    /** 领到租约的一条榜奖；{@code attempts} 是此前发过几次，{@code expireMs} 是封榜时写定的邮件过期时刻。 */
    public record Reward(long id, long player, long settlement, byte[] attachments, long token, int attempts, long expireMs) {}
    /** 到期待投的榜奖，最早到期的在前。 */
    public List<Due> due(Deadline d, long now) throws SQLException {
        return sql.read(d,
                s -> s.list("SELECT reward_id,next_attempt_ms FROM rank_mail_reward WHERE status=? AND next_attempt_ms<=? AND lease_until_ms<? "
                            + "ORDER BY next_attempt_ms,reward_id LIMIT 100",
                        r -> new Due(u64(r, 1), u64(r, 2)), REWARD_PENDING, now, now));
    }
    public Reward lease(Deadline d, long id, long now, long token) throws SQLException {
        return sql.tx(d, s -> {
            if (s.update("UPDATE rank_mail_reward SET lease_until_ms=?,lease_token=? WHERE reward_id=? AND status=? AND lease_until_ms<?",
                        now + 10000, U(token), U(id), REWARD_PENDING, now)
                    != 1)
                return null;
            return s.one("SELECT player_id,settlement_id,attachments,attempts,expire_ms FROM rank_mail_reward WHERE reward_id=?",
                    r -> new Reward(id, u64(r, 1), u64(r, 2), r.getBytes(3), token, r.getInt(4), u64(r, 5)), U(id));
        });
    }
    /**
     * 记一次投递的结果。只有仍待投、且持着这次租约的行可以落；租约过期之后的迟到写抛 {@link Reject}。
     *
     * @param countedAttempts 发过件记 1，只是推迟记 0
     */
    public void settle(Deadline d, Reward reward, RankRewardPolicy.Step step, long mail, long now, int countedAttempts) throws SQLException {
        sql.tx(d, s -> {
            var row = s.one("SELECT status,lease_token FROM rank_mail_reward WHERE reward_id=? FOR UPDATE",
                    r -> new long[] {r.getLong(1), u64(r, 2)}, U(reward.id));
            require(row != null && row[0] == REWARD_PENDING && row[1] == reward.token, CONFLICT);
            s.update("UPDATE rank_mail_reward SET status=?,mail_id=?,next_attempt_ms=?,lease_until_ms=0,attempts=attempts+?,updated_ms=? "
                     + "WHERE reward_id=?",
                    step.status(), U(mail), step.nextMs(), countedAttempts, now, U(reward.id));
            return null;
        });
    }
}
