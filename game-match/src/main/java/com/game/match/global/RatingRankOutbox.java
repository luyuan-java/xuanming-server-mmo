package com.game.match.global;

import com.game.api.DubboGroups;
import com.game.api.RankAdminService;
import com.game.api.rpc.NodeRpcClients;
import com.game.common.deadline.Deadline;
import com.game.common.token.NetworkProbes;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.match.feature.pb.MatchRankedSeasonRow;
import com.game.match.global.pb.*;
import com.game.match.ranked.RankedRollover;
import com.game.match.ranked.RankedStore;
import com.game.match.rating.RatingStore;
import com.game.pbmysql.PbMysql;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.rank.*;
import com.game.table.RankErrorTip.rank_error;
import com.google.protobuf.ByteString;
import java.security.MessageDigest;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 评分投榜：批次与评分同一个事务写下，后台按片从已确认的游标顺着往 game-rank 送。
 *
 * <p>一张榜是一个来源（{@code source_epoch}），来源按对局分 {@value #SOURCE_SHARDS} 片，入账只锁自己那一片，不同片的局互不等。
 * 跨片的批次到榜先后不定，所以批次里是绝对分，每人带 {@code score_version}（本模式第几局），迟到的旧分盖不掉新分；
 * 同分按 {@code achieved_ms} 排，它是分数最后一次变化的时刻，也与到达先后无关。
 */
public final class RatingRankOutbox implements RatingStore.CommitHook,RankedRollover.RankBoard,AutoCloseable {
    private static final Logger log=LoggerFactory.getLogger(RatingRankOutbox.class);
    private final java.util.concurrent.locks.ReentrantLock publication=new java.util.concurrent.locks.ReentrantLock();
    private volatile boolean quiesced;
    /** 片号在来源与批次的主键里，榜也按片记连续游标：上线以后不能改（同 mmorpg {@code rankSourceShards}）。 */
    static final int SOURCE_SHARDS=64;
    /** 一片一轮最多投几批。 */
    private static final int SHARD_BATCHES=4;
    /** 一轮的预算；剩不到 {@link #ROUND_RESERVE_MS} 就收手，下一轮接着投。 */
    private static final long ROUND_BUDGET_MS=5_000;
    private static final long ROUND_RESERVE_MS=1_000;
    private static final int SEALED_TOP=100;
    private final AuthorityJdbc jdbc;
    private final PbMysql db=new PbMysql();
    private final GlobalRankProperties config;
    private final NodeRpcClients<RankAdminService> calls;
    private final NodeRpcClients.Target target;
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("match-rank-outbox").daemon(true).factory());
    private volatile RankedStore rankedStore;
    private volatile com.game.common.workshard.WorkShard.Membership workShard;
    private volatile com.game.common.workshard.LoopLiveness liveness;
    private volatile com.game.match.metrics.MatchMetrics metrics;
    public RatingRankOutbox(DataSource source,GlobalRankProperties config){
        if(config.secret().getBytes(java.nio.charset.StandardCharsets.UTF_8).length<32)throw new IllegalArgumentException("评级投榜必须注入 RANK_PRODUCER_SECRET_MATCH");
        this.jdbc=new AuthorityJdbc(source);this.config=config;db.register(GlobalRankSourceRow.getDefaultInstance());db.register(GlobalRankOutboxRow.getDefaultInstance());
        target=new NodeRpcClients.Target(config.host(),config.port(),"");
        calls=new NodeRpcClients<>("game-match-rank-outbox",RankAdminService.class,DubboGroups.RANK,Duration.ofSeconds(3),"match-rank-connect");
    }
    public RatingRankOutbox withRankedStore(RankedStore rankedStore){this.rankedStore=rankedStore;return this;}
    /** 挂载全服 64 片 HRW 分工成员表（来源逐片分工、待摘榜发件箱按 player_id % 64 分片）。 */
    public RatingRankOutbox withWorkShard(com.game.common.workshard.WorkShard.Membership membership){this.workShard=membership;return this;}
    /** 挂载循环活性跟踪器（每轮兜底 Throwable 防静默停摆，有意关闭时摘除序列）。 */
    public RatingRankOutbox withLiveness(com.game.common.workshard.LoopLiveness liveness){this.liveness=liveness;return this;}
    /** 挂载指标注册器（记录评级来源停写后继续入账未投榜计数 game_match_rating_unpublished_total）。 */
    public RatingRankOutbox withMetrics(com.game.match.metrics.MatchMetrics metrics){this.metrics=metrics;return this;}
    private static byte[] digest(BattleResultEvent event){try{return MessageDigest.getInstance("SHA-256").digest(NetworkProbes.bytes(event));}
        catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}}
    @Override public boolean alreadyApplied(Connection c,BattleResultEvent event)throws SQLException{
        var old=db.findOne(c,GlobalRankOutboxRow.class,"request_id=?",PbMysql.uint64(event.getBattleId()));
        if(old.isEmpty())return false;
        if(!MessageDigest.isEqual(old.get().getPayloadDigest().toByteArray(),digest(event)))throw new SQLException("同对局重复评分内容不同");
        return true;
    }

    /** 计分模式 → 共享协议 RankBoardType 常量（不写裸数字；非计分模式直接拒绝）。 */
    public static int boardTypeForMode(int mode) {
        return switch (mode) {
            case com.game.match.support.MatchModes.ONE_V_ONE -> RankBoardType.RANK_BOARD_TYPE_MATCH_1V1_VALUE;
            case com.game.match.support.MatchModes.FIVE_V_FIVE -> RankBoardType.RANK_BOARD_TYPE_MATCH_5V5_VALUE;
            case com.game.match.support.MatchModes.PVP_TEAM -> RankBoardType.RANK_BOARD_TYPE_MATCH_PVP_TEAM_VALUE;
            default -> throw new IllegalArgumentException("不计分模式没有评级榜: mode=" + mode);
        };
    }

    /** 计分模式 → 永久评级榜 source_epoch，就是榜型号（1V1 为 1、5V5 为 2、PVP_TEAM 为 3；与赛季榜 >= 10000 隔离）。 */
    public static long modeSourceEpoch(int mode) {
        return Integer.toUnsignedLong(boardTypeForMode(mode));
    }

    /** 论剑排位赛季榜使用的独立 source_epoch 基址（与存量永久榜 1/2/3 隔离）。 */
    public static final long RANKED_SOURCE_EPOCH_BASE = 10_000L;

    /**
     * 在删角事务内（删除 match_rating 与 match_ranked_player_season 之前）登记待摘评级榜记录：
     * 有普通评分行则登记 source_epoch=1，有论剑赛季行则逐季登记 {@link #rankedSourceEpoch}。
     */
    public static int queueRankRemovalsInTx(Connection c, long playerId, long nowMs) throws SQLException {
        if (playerId == 0L) {
            return 0;
        }
        List<Long> epochs = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT DISTINCT match_mode FROM match_rating WHERE player_id=? ORDER BY match_mode")) {
            ps.setObject(1, PbMysql.uint64(playerId));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int mode = rs.getInt(1);
                    if (com.game.match.support.MatchModes.rated(mode)) {
                        epochs.add(modeSourceEpoch(mode));
                    }
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT season_id FROM match_ranked_player_season WHERE player_id=? ORDER BY season_id")) {
            ps.setObject(1, PbMysql.uint64(playerId));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int sid = rs.getInt(1);
                    if (sid > 0) {
                        epochs.add(rankedSourceEpoch(sid));
                    }
                }
            }
        }
        if (epochs.isEmpty()) {
            return 0;
        }
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO match_rank_removal (source_epoch, player_id, created_ms) VALUES "
                        + String.join(",", Collections.nCopies(epochs.size(), "(?,?,?)"))
                        + " ON DUPLICATE KEY UPDATE created_ms = created_ms")) {
            int at = 0;
            for (long epoch : epochs) {
                ps.setObject(++at, PbMysql.uint64(epoch));
                ps.setObject(++at, PbMysql.uint64(playerId));
                ps.setObject(++at, PbMysql.uint64(nowMs));
            }
            ps.executeUpdate();
        }
        return epochs.size();
    }

    public static long rankedSourceEpoch(int seasonId) {
        return RANKED_SOURCE_EPOCH_BASE + Integer.toUnsignedLong(seasonId);
    }

    static int sourceShard(long battleId) {
        return (int) Long.remainderUnsigned(battleId, SOURCE_SHARDS);
    }

    @Override public void append(Connection c,BattleResultEvent event,Map<Long,RankedStore.Score> next)throws SQLException{
        enqueue(c, event, modeSourceEpoch(event.getMatchMode()), 1L, next);
    }

    /** 论剑投本季的榜，只投亮过段的：还没亮段的不上榜。 */
    @Override public void appendRanked(Connection c,BattleResultEvent event,RankedStore.SeasonCommitResult commit)throws SQLException {
        enqueue(c, event, rankedSourceEpoch(commit.seasonId()), commit.rankGeneration(), commit.qualified());
    }

    /** 给这一局所在的那一片接上一批，与评分同一个事务。没有人要上榜就不占游标。 */
    private void enqueue(Connection c, BattleResultEvent event, long epoch, long generation, Map<Long, RankedStore.Score> scores) throws SQLException {
        if (scores.isEmpty()) {
            return;
        }
        GlobalRankSourceRow key = GlobalRankSourceRow.newBuilder().setSourceEpoch(epoch).setShard(sourceShard(event.getBattleId())).build();
        // 锁不住不存在的行：先补上再锁
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO match_global_rank_source (source_epoch, shard, produced_cursor, committed_cursor, board_id, stopped) "
                        + "VALUES (?, ?, 0, 0, 0, 0) ON DUPLICATE KEY UPDATE source_epoch = source_epoch")) {
            ps.setQueryTimeout(3);
            ps.setObject(1, PbMysql.uint64(epoch));
            ps.setInt(2, key.getShard());
            ps.executeUpdate();
        }
        GlobalRankSourceRow shard = db.findOneByPkForUpdate(c, key).orElseThrow(() -> new SQLException("rank source row is missing"));
        if (shard.getStopped()) {
            // 封榜以后的局：评分与入账标记照常提交，只是不上榜；报错会让消费反复重试，把别的局一起卡住
            var m = this.metrics;
            if (m != null) {
                m.ratingUnpublished(event.getMatchMode());
            }
            log.info("[rank-outbox] the source is stopped, the rating is committed without a board entry battle={} epoch={}",
                    Long.toUnsignedString(event.getBattleId()), epoch);
            return;
        }
        long cursor = shard.getProducedCursor() + 1;
        var request = SubmitRankScoresRequest.newBuilder().setGeneration(generation).setSourceEpoch(epoch).setSourceShard(shard.getShard())
                .setSourceCursor(cursor).setRequestId(event.getBattleId()).setMode(RankSubmitMode.RANK_SUBMIT_SET);
        scores.entrySet().stream().sorted(Map.Entry.comparingByKey(Long::compareUnsigned)).forEach(entry -> request.addEntries(
                RankScoreInput.newBuilder()
                        .setEntityId(entry.getKey())
                        .setScore(entry.getValue().ratingCenti())
                        .setAchievedMs(entry.getValue().achievedMs())
                        .setScoreVersion(entry.getValue().games())));
        db.insert(c, GlobalRankOutboxRow.newBuilder().setSourceEpoch(epoch).setShard(shard.getShard()).setSourceCursor(cursor)
                .setRequestId(event.getBattleId()).setEntries(ByteString.copyFrom(NetworkProbes.bytes(request.build())))
                .setPayloadDigest(ByteString.copyFrom(digest(event))).build());
        db.updateByPk(c, shard.toBuilder().setProducedCursor(cursor).build());
    }

    public void start(){if(!com.game.match.support.FleetLoops.runHere(liveness))return;timer.scheduleWithFixedDelay(()->{
        Runnable round = () -> {try{publish();}catch(Exception e){log.warn("[rank-outbox] this round did not finish, undelivered batches keep their place: {}",e.toString());}};
        var live = this.liveness;
        if (live != null) { live.runGuarded(round); }
        else { try { round.run(); } catch (Throwable panic) { log.error("[rank-outbox] a round panicked, the loop goes on", panic); } }
    },0,2,TimeUnit.SECONDS);}
    public void publish()throws Exception{if(quiesced||!publication.tryLock())return;try{publishOwned();}finally{publication.unlock();}}

    /**
     * 投一轮。积压多的片先投：预算不够时没轮到的片积压继续涨，下一轮就排到前面，不会有哪一片一直轮不到。
     * 一片出错不挡别的片，投完再把头一个错误抛出去。
     */
    private void publishOwned() throws Exception {
        Deadline budget = Deadline.after(ROUND_BUDGET_MS);
        List<GlobalRankSourceRow> behind = jdbc.read(budget, s ->
                db.findAll(s.connection(), GlobalRankSourceRow.class, "committed_cursor<produced_cursor"));
        List<GlobalRankSourceRow> mine = behind.stream().filter(this::owns)
                .sorted(Comparator.comparingLong(shard -> shard.getCommittedCursor() - shard.getProducedCursor())).toList();
        Map<Long, Long> boards = new HashMap<>();
        Exception failure = null;
        for (GlobalRankSourceRow shard : mine) {
            if (!left(budget)) {
                break;
            }
            long epoch = shard.getSourceEpoch();
            try {
                if (!boards.containsKey(epoch)) {
                    boards.put(epoch, 0L); // 开不成的，这一轮不再问
                    boards.put(epoch, bindBoard(epoch, budget));
                }
                if (boards.get(epoch) != 0L) {
                    publishShard(boards.get(epoch), shard, budget);
                }
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                failure = failure == null ? e : failure;
            }
        }
        try {
            if (left(budget)) {
                publishPendingRankRemovals(this::sendRemoval);
            }
        } catch (Exception e) {
            failure = failure == null ? e : failure;
        }
        if (failure != null) {
            throw failure;
        }
    }

    private boolean owns(GlobalRankSourceRow shard) {
        var m = this.workShard;
        return m == null || m.owns("rank-source:" + shard.getSourceEpoch() + ":" + shard.getShard());
    }

    private static boolean left(Deadline budget) {
        return budget.remainingMillis() > ROUND_RESERVE_MS;
    }

    private static boolean isRankedSeason(long epoch) {
        return epoch > RANKED_SOURCE_EPOCH_BASE;
    }

    /** 赛季来源对应的赛季行。读不到就是错误，不能当成永久榜去投。 */
    private MatchRankedSeasonRow season(long epoch) throws SQLException {
        var store = this.rankedStore;
        if (store == null) {
            throw new IllegalStateException("no ranked store is wired for rank source epoch " + epoch);
        }
        return store.findSeason((int) (epoch - RANKED_SOURCE_EPOCH_BASE))
                .orElseThrow(() -> new IllegalStateException("ranked season row is missing for rank source epoch " + epoch));
    }

    /** 这个来源的榜。各片共用一张：别的片绑过就用它，都没有才向 game-rank 开；重复开回的是同一张。 */
    private long bindBoard(long epoch, Deadline budget) throws Exception {
        Long bound = jdbc.read(budget, s -> s.one("SELECT board_id FROM match_global_rank_source WHERE source_epoch=? AND board_id<>0 LIMIT 1",
                row -> AuthorityJdbc.u64(row, 1), PbMysql.uint64(epoch)));
        if (bound != null) {
            return bound;
        }
        var key = RankBoardKey.newBuilder().setScope(RankScope.RANK_SCOPE_GLOBAL);
        if (isRankedSeason(epoch)) {
            MatchRankedSeasonRow season = season(epoch);
            key.setBoardType(RankBoardType.RANK_BOARD_TYPE_MATCH_PVP_TEAM_VALUE).setPeriod(season.getSeasonKey()).setGeneration(season.getRankGeneration());
        } else {
            key.setBoardType((int) epoch).setPeriod("all").setGeneration(1);
        }
        var request = OpenRankGenerationRequest.newBuilder().setBoard(key).setProducer("match").setSourceEpoch(epoch).setRequestId(epoch).build();
        var response = call(s -> s.openRankGeneration(sign(RankAdminService.OPEN_METHOD, request)));
        if (response.getErrorMessage().getId() != 0 || response.getBoardId() == 0L) {
            throw new IllegalStateException("rank refused to open the board of source epoch " + epoch + ": tip=" + response.getErrorMessage().getId());
        }
        jdbc.tx(budget, s -> s.update("UPDATE match_global_rank_source SET board_id=? WHERE source_epoch=? AND board_id=0",
                PbMysql.uint64(response.getBoardId()), PbMysql.uint64(epoch)));
        return response.getBoardId();
    }

    private void publishShard(long board, GlobalRankSourceRow shard, Deadline budget) throws Exception {
        long committed = shard.getCommittedCursor();
        for (int sent = 0; sent < SHARD_BATCHES && committed < shard.getProducedCursor() && left(budget); sent++) {
            GlobalRankOutboxRow key = GlobalRankOutboxRow.newBuilder()
                    .setSourceEpoch(shard.getSourceEpoch()).setShard(shard.getShard()).setSourceCursor(committed + 1).build();
            GlobalRankOutboxRow batch = jdbc.read(budget, s -> db.findOneByPk(s.connection(), key)).orElseThrow(() -> new IllegalStateException(
                    "rank outbox batch is missing: epoch=" + key.getSourceEpoch() + " shard=" + key.getShard() + " cursor=" + key.getSourceCursor()));
            var request = SubmitRankScoresRequest.parseFrom(batch.getEntries()).toBuilder().setBoardId(board).build();
            var response = call(s -> s.submitRankScores(sign(RankAdminService.SUBMIT_METHOD, request)));
            long reached = response.getCommittedCursor();
            // 上次投到了、没记下来的那几批，重投会被认出来，回的是榜上已经走到的游标
            if (response.getErrorMessage().getId() != 0 || (reached != key.getSourceCursor() && !(response.getDuplicated() && reached > key.getSourceCursor()))) {
                throw new IllegalStateException("rank did not confirm the batch: epoch=" + key.getSourceEpoch() + " shard=" + key.getShard()
                        + " cursor=" + key.getSourceCursor() + " reached=" + reached + " tip=" + response.getErrorMessage().getId());
            }
            jdbc.tx(budget, s -> s.update("UPDATE match_global_rank_source SET committed_cursor=? WHERE source_epoch=? AND shard=? AND committed_cursor<?",
                    reached, PbMysql.uint64(key.getSourceEpoch()), key.getShard(), reached));
            committed = reached;
        }
    }

    private RankAdminResponse sendRemoval(RemoveRankEntryRequest request) {
        try {
            return call(s -> s.removeRankEntry(sign(RankAdminService.REMOVE_METHOD, request)));
        } catch (Exception e) {
            throw new IllegalStateException("removing a deleted role from rank got no answer", e);
        }
    }

    /**
     * 把注销的人从榜上摘掉（game-rank 摘除并立墓碑），摘成才删待摘行。按 player_id % 64 分片，分片条件置于 LIMIT 之前；
     * 一行出错不挡别的行。{@code sender} 可由测试注入，不依赖 Dubbo。
     *
     * @return 这一次办完了几行
     */
    public int publishPendingRankRemovals(Function<RemoveRankEntryRequest, RankAdminResponse> sender) throws SQLException {
        var m = this.workShard;
        var filter = m == null ? com.game.common.workshard.WorkShard.SqlFilter.ALL
                : m.sqlFilter("match_rank_removal", "player_id");
        if (filter.isNone()) {
            return 0;
        }
        Deadline budget = Deadline.after(ROUND_BUDGET_MS);
        List<long[]> rows = jdbc.read(budget, s -> s.list("SELECT source_epoch, player_id FROM match_rank_removal WHERE " + filter.sql()
                        + " ORDER BY created_ms, source_epoch, player_id LIMIT 16",
                row -> new long[]{AuthorityJdbc.u64(row, 1), AuthorityJdbc.u64(row, 2)}, filter.args().toArray()));
        int processed = 0;
        RuntimeException failure = null;
        for (long[] row : rows) {
            if (!left(budget)) {
                break;
            }
            long epoch = row[0];
            long playerId = row[1];
            List<Long> boards = jdbc.read(budget, s -> s.list("SELECT board_id FROM match_global_rank_source WHERE source_epoch=?",
                    source -> AuthorityJdbc.u64(source, 1), PbMysql.uint64(epoch)));
            long board = boards.stream().filter(id -> id != 0L).findFirst().orElse(0L);
            if (board == 0L && !boards.isEmpty()) {
                continue; // 有批次还没投、榜也还没开：先等榜开出来，现在就算办完，迟到的批次会把他再投上去
            }
            try {
                if (board != 0L) {
                    remove(epoch, board, playerId, sender);
                }
                jdbc.tx(budget, s -> s.update("DELETE FROM match_rank_removal WHERE source_epoch=? AND player_id=?",
                        PbMysql.uint64(epoch), PbMysql.uint64(playerId)));
                processed++;
            } catch (RuntimeException e) {
                failure = failure == null ? e : failure;
            }
        }
        if (failure != null) {
            throw failure;
        }
        return processed;
    }

    private void remove(long epoch, long board, long playerId, Function<RemoveRankEntryRequest, RankAdminResponse> sender) throws SQLException {
        RankAdminResponse response = sender.apply(RemoveRankEntryRequest.newBuilder()
                .setBoardId(board)
                .setGeneration(isRankedSeason(epoch) ? season(epoch).getRankGeneration() : 1L)
                .setEntityId(playerId)
                .setRequestId(deterministicRemovalRequestId(epoch, playerId))
                .build());
        int tip = response.getErrorMessage().getId();
        // 封了的榜不再改动，没有的榜上也没有他：都不用再摘
        if (tip != 0 && tip != rank_error.kRankGenerationClosed_VALUE && tip != rank_error.kRankBoardNotFound_VALUE) {
            throw new IllegalStateException("rank refused to remove a deleted role: epoch=" + epoch + " tip=" + tip);
        }
    }

    private static long deterministicRemovalRequestId(long epoch, long playerId) {
        long mixed = (epoch * 0x9E3779B97F4A7C15L) ^ Long.rotateLeft(playerId, 17) ^ 0x52454D4F5645L;
        return mixed == 0L ? 1L : mixed;
    }

    /** 还没有局的片也建出来再标停：不建，以后头一局会在那一片建出一条没停的来源行。各片游标之和从此不再变。 */
    @Override public long stopRankedSeasonSource(int seasonId) throws SQLException {
        Object epoch = PbMysql.uint64(rankedSourceEpoch(seasonId));
        return jdbc.tx(Deadline.after(ROUND_BUDGET_MS), s -> {
            List<Object> shards = new ArrayList<>(2 * SOURCE_SHARDS);
            for (int shard = 0; shard < SOURCE_SHARDS; shard++) {
                Collections.addAll(shards, epoch, shard);
            }
            s.update("INSERT INTO match_global_rank_source (source_epoch, shard, produced_cursor, committed_cursor, board_id, stopped) VALUES "
                    + String.join(",", Collections.nCopies(SOURCE_SHARDS, "(?,?,0,0,0,1)")) + " ON DUPLICATE KEY UPDATE stopped=1", shards.toArray());
            return s.one("SELECT SUM(produced_cursor) FROM match_global_rank_source WHERE source_epoch=?", row -> AuthorityJdbc.u64(row, 1), epoch);
        });
    }

    @Override public boolean rankedSeasonDrained(int seasonId) throws SQLException {
        return jdbc.read(Deadline.after(ROUND_BUDGET_MS), s ->
                s.count("SELECT COUNT(*) FROM match_global_rank_source WHERE source_epoch=? AND committed_cursor<produced_cursor",
                        PbMysql.uint64(rankedSourceEpoch(seasonId)))) == 0L;
    }

    @Override public void sealRankedSeason(MatchRankedSeasonRow season) throws Exception {
        long epoch = rankedSourceEpoch(season.getSeasonId());
        var request = FreezeRankGenerationRequest.newBuilder()
                .setBoardId(bindBoard(epoch, Deadline.after(ROUND_BUDGET_MS)))
                .setGeneration(season.getRankGeneration())
                .setSourceEpoch(epoch)
                .setExpectedSourceCursor(season.getExpectedRankCursor())
                .setTopN(SEALED_TOP)
                .setRequestId(season.getSeasonId() * 1_000L + 1L)
                .build();
        int tip = call(s -> s.freezeRankGeneration(sign(RankAdminService.FREEZE_METHOD, request))).getErrorMessage().getId();
        if (tip != 0 && tip != rank_error.kRankGenerationClosed_VALUE) {
            throw new IllegalStateException("rank refused to seal the board of season " + season.getSeasonId() + ": tip=" + tip);
        }
    }

    private <T extends com.google.protobuf.Message>T sign(String method,T request){return ServiceCallSignatures.sign(method,request,"match",config.secret(),System.currentTimeMillis());}
    private <R>R call(Function<RankAdminService,CompletableFuture<R>> action)throws Exception{return calls.call(target,Duration.ofSeconds(3),action).get(3250,TimeUnit.MILLISECONDS);}

    /**
     * 维护停机：停掉循环、等在途的一轮回来。没投完的批次都在库里，下次开机接着投——等它们投完，排行榜服务一停这边就永远停不下来。
     * 来源不标停：标了就是封榜，重新开机以后打的局再也上不了榜。
     */
    public boolean stopAndReport(long timeoutNanos)throws Exception {
        long until=System.nanoTime()+Math.max(0,timeoutNanos);
        if(!publication.tryLock(Math.max(0,until-System.nanoTime()),TimeUnit.NANOSECONDS))return false;
        try{quiesced=true;timer.shutdown();}finally{publication.unlock();}
        if(!timer.awaitTermination(Math.max(0,until-System.nanoTime()),TimeUnit.NANOSECONDS))return false;
        calls.close();return true;
    }
    @Override public void close(){if(liveness!=null){liveness.close();}timer.shutdownNow();try{timer.awaitTermination(4,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}calls.close();}
}
