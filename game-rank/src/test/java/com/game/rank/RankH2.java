package com.game.rank;

import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerRouteAuthority;
import com.game.discovery.sql.AuthorityIds;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.pbmysql.testing.H2Tables;
import com.game.proto.mail.MailAttachments;
import com.game.proto.mail.MailCurrency;
import com.game.proto.rank.*;
import java.sql.SQLException;
import java.util.List;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.h2.jdbcx.JdbcDataSource;

/** 排行各表的 H2 内存库：表由 rank_tables.proto 出的同一份建表语句建，跑的就是生产那段 SQL。TiDB 自己的锁在 {@link RankStoreTiDbTest}。 */
final class RankH2 implements AutoCloseable {

    static final long GENERATION = 7;
    static final long SOURCE_EPOCH = 9;

    final AtomicLong clock = new AtomicLong(1_760_000_000_000L);
    final JdbcDataSource source = new JdbcDataSource();
    final AuthorityJdbc jdbc;
    final RankStore store;

    RankH2() {
        this(RankStore.RANK_EXACT_LIMIT);
    }

    RankH2(long rankLimit) {
        source.setURL("jdbc:h2:mem:rank_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        source.setUser("sa");
        source.setPassword("");
        jdbc = new AuthorityJdbc(source);
        store = new RankStore(jdbc, new AuthorityIds(jdbc, "rank_id_sequence"), item -> true, clock::get, rankLimit);
        try (var c = source.getConnection(); var statement = c.createStatement()) {
            H2Tables.create(c, RankTables.registry());
            statement.execute("CREATE TABLE player(player_id NUMERIC(20) PRIMARY KEY,name VARCHAR(64) NOT NULL,level INT NOT NULL,"
                    + "class_id INT NOT NULL,gender INT NOT NULL,appearance_id VARCHAR(64) NOT NULL,zone_id INT NOT NULL)");
            statement.execute("CREATE TABLE route_meta(id INT PRIMARY KEY,generation VARCHAR(36),writable INT,fence_shards INT)");
            statement.execute("INSERT INTO route_meta VALUES(1,'" + UUID.randomUUID() + "',1," + PlayerRouteAuthority.FENCE_SHARDS + ")");
        } catch (SQLException e) {
            throw new IllegalStateException("cannot prepare the H2 rank database", e);
        }
    }

    static Deadline budget() {
        return Deadline.after(20_000);
    }

    static RankBoardKey key() {
        return RankBoardKey.newBuilder().setBoardType(3).setScope(RankScope.RANK_SCOPE_GLOBAL).setPeriod("season")
                .setGeneration(GENERATION).build();
    }

    /** match 开一张全服榜。 */
    long open(boolean ascending) throws SQLException {
        return store.open("match", OpenRankGenerationRequest.newBuilder().setBoard(key()).setProducer("match")
                .setSourceEpoch(SOURCE_EPOCH).setAscending(ascending).setRequestId(1).build(), budget()).getBoardId();
    }

    static RankScoreInput score(long entity, long score, long achievedMs, long version) {
        return RankScoreInput.newBuilder().setEntityId(entity).setScore(score).setAchievedMs(achievedMs).setScoreVersion(version).build();
    }

    static RankScoreInput score(long entity, long score, long achievedMs) {
        return score(entity, score, achievedMs, 0);
    }

    static SubmitRankScoresRequest batch(long board, int shard, long cursor, RankSubmitMode mode, RankScoreInput... entries) {
        return SubmitRankScoresRequest.newBuilder().setBoardId(board).setGeneration(GENERATION).setSourceEpoch(SOURCE_EPOCH)
                .setSourceShard(shard).setSourceCursor(cursor).setRequestId(cursor).setMode(mode).addAllEntries(List.of(entries)).build();
    }

    SubmitRankScoresResponse submit(long board, int shard, long cursor, RankSubmitMode mode, RankScoreInput... entries) throws SQLException {
        return store.submit("match", batch(board, shard, cursor, mode, entries), budget());
    }

    /** 取前两名封榜，两名都发 10 银两。 */
    static FreezeRankGenerationRequest sealing(long board, long expectedCursor) {
        return FreezeRankGenerationRequest.newBuilder().setBoardId(board).setGeneration(GENERATION).setSourceEpoch(SOURCE_EPOCH)
                .setExpectedSourceCursor(expectedCursor).setRequestId(99).setTopN(2)
                .addRewards(RankRewardTier.newBuilder().setFirstRank(1).setLastRank(2)
                        .setAttachments(MailAttachments.newBuilder().addCurrencies(MailCurrency.newBuilder().setAmount(10))))
                .build();
    }

    FreezeRankGenerationResponse freeze(long board, long expectedCursor) throws SQLException {
        return store.freeze("match", sealing(board, expectedCursor), budget());
    }

    static RemoveRankEntryRequest removal(long board, long entity, long request) {
        return RemoveRankEntryRequest.newBuilder().setBoardId(board).setGeneration(GENERATION).setEntityId(entity).setRequestId(request).build();
    }

    void player(long id, String name) throws SQLException {
        update("INSERT INTO player VALUES(?,?,1,1,1,'',1)", id, name);
    }

    int update(String sql, Object... args) throws SQLException {
        return jdbc.tx(budget(), s -> s.update(sql, args));
    }

    long count(String sql, Object... args) throws SQLException {
        return jdbc.read(budget(), s -> s.count(sql, args));
    }

    /** 查出的各行，列之间用逗号连起来。 */
    List<String> rows(String sql, Object... args) throws SQLException {
        return jdbc.read(budget(), s -> s.list(sql, r -> {
            var columns = new StringJoiner(",");
            for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) columns.add(r.getString(i));
            return columns.toString();
        }, args));
    }

    @Override
    public void close() throws SQLException {
        try (var c = source.getConnection(); var statement = c.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }
}
