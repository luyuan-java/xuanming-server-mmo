package com.game.match.rating;

import com.game.common.workshard.WorkShard;
import com.game.match.completion.pb.BattleCompletionRow;
import com.game.match.completion.pb.BattlePlayerCompletionRow;
import com.game.match.support.MatchTx;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.TableOption;
import com.game.proto.BattleSettlementData;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;

/** 完成来源 Phase A：原件与全员个人来源同事务归档，不负责应用资产或推进独立业务游标。 */
public final class BattleCompletionStore {
    public enum Outcome { ARCHIVED, DUPLICATE, LEGACY }

    /** 同局完成来源原字节或摘要冲突：永久错误，消费侧必须保留位点并告警，不在单轮内无效重试。 */
    public static final class OriginalConflictException extends RuntimeException {
        public OriginalConflictException(String message) {
            super(message);
        }
    }

    static final int MAX_SOURCE_BYTES=960*1024;
    private final DataSource source;
    private final PbMysql db=registry();

    @FunctionalInterface interface SqlClock { long now(Connection connection)throws SQLException; }
    private final SqlClock clock;
    public BattleCompletionStore(DataSource source) { this(source,BattleCompletionStore::databaseNowMillis); }
    /** 同包测试显式推进数据库时钟，避免退避回归依赖真实等待；正式构造始终使用同连接数据库时间。 */
    BattleCompletionStore(DataSource source,SqlClock clock) {
        this.source=java.util.Objects.requireNonNull(source);this.clock=java.util.Objects.requireNonNull(clock);
    }

    /** 一类待投行的积压。行数到 {@link #BACKLOG_ROWS} 为止，到顶说明不止这么多，年龄是下界。 */
    public record Backlog(long rows, double oldestAgeSeconds) { }
    /** 积压越重越要靠这份读数，不能让它越重越慢。 */
    private static final int BACKLOG_ROWS = 10_000;

    /** 三类待投行的条数与最老一行自归档以来的年龄（同连接数据库时钟）。 */
    public Map<com.game.match.metrics.MatchMetrics.TerminalDeliveryKind, Backlog> backlog() {
        try (Connection c = source.getConnection()) {
            long stamp = nowMillis(c);
            return Map.of(
                    com.game.match.metrics.MatchMetrics.TerminalDeliveryKind.RESULT,
                    backlog(c, stamp, "match_battle_completion WHERE terminal_decision=1 AND result_published=0"),
                    com.game.match.metrics.MatchMetrics.TerminalDeliveryKind.FIRST,
                    backlog(c, stamp, "match_battle_player_completion WHERE applied=0 AND inbox_seq=0 AND owner_revision>0"),
                    com.game.match.metrics.MatchMetrics.TerminalDeliveryKind.WAITING,
                    backlog(c, stamp, "match_battle_player_completion WHERE applied=0 AND inbox_seq>0 AND owner_revision>0"));
        } catch (SQLException failure) {
            throw new IllegalStateException("terminal outbox backlog read failed", failure);
        }
    }

    private static Backlog backlog(Connection c, long stamp, String pending) throws SQLException {
        try (var query = c.prepareStatement("SELECT COUNT(*),MIN(issued_at_ms) FROM (SELECT issued_at_ms FROM " + pending
                + " LIMIT " + BACKLOG_ROWS + ") head")) {
            query.setQueryTimeout(3);
            try (var row = query.executeQuery()) {
                if (!row.next()) throw new SQLException("terminal outbox backlog query returned no row");
                String oldest = row.getString(2);
                long issued = oldest == null ? 0 : Long.parseUnsignedLong(oldest);
                return new Backlog(row.getLong(1), issued <= 0 ? 0 : Math.max(0, stamp - issued) / 1000.0);
            }
        }
    }
    public static PbMysql registry() {
        return register(new PbMysql());
    }
    /** 两张完成来源表的唯一登记；全球匹配的登记（{@link com.game.match.global.GlobalMatchStore#registry()}）也从这里加，分区声明只写一份。 */
    public static PbMysql register(PbMysql db) {
        db.register(BattleCompletionRow.getDefaultInstance(),TableOption.withTiDBHashPartitions("battle_id",WorkShard.SHARDS));
        db.register(BattlePlayerCompletionRow.getDefaultInstance(),TableOption.withTiDBHashPartitions("player_id",WorkShard.SHARDS));
        return db;
    }

    public Outcome archive(BattleResultConsumer.Received received) {
        Map<Long,BattleSettlementData> settlements=validate(received);
        if(received.event().getSettlementFormatVersion()==0)return Outcome.LEGACY;
        BattleResultEvent event=received.event();
        BattleCompletionRow candidate=BattleCompletionRow.newBuilder().setBattleId(event.getBattleId())
                .setFormatVersion(1).setOriginal(received.original()).setOriginalDigest(digest(received.original()))
                .setSourceTopic(received.topic()).setSourcePartition(received.partition()).setSourceOffset(received.offset())
                .setPlayerCount(settlements.size()).build();
        try {
            return MatchTx.run(source,c -> {
                boolean inserted=insertCompletion(c,candidate);
                BattleCompletionRow stored=db.findOneByPkForUpdate(c,BattleCompletionRow.newBuilder()
                        .setBattleId(event.getBattleId()).build()).orElseThrow();
                if(stored.getFormatVersion()!=1||stored.getPlayerCount()!=candidate.getPlayerCount()
                        ||!stored.getOriginal().equals(candidate.getOriginal())
                        ||!stored.getOriginalDigest().equals(candidate.getOriginalDigest()))
                    throw new OriginalConflictException("同一对局的完成来源原件不同或已损坏");
                for(var entry:settlements.entrySet()) {
                    ByteString original=ByteString.copyFrom(com.game.common.token.NetworkProbes.bytes(entry.getValue()));
                    var player=BattlePlayerCompletionRow.newBuilder().setBattleId(event.getBattleId()).setPlayerId(entry.getKey())
                            .setOriginal(original).setOriginalDigest(digest(original)).build();
                    if(inserted)db.insert(c,player);
                    else {
                        var old=db.findOneByPk(c,BattlePlayerCompletionRow.newBuilder().setBattleId(event.getBattleId())
                                .setPlayerId(entry.getKey()).build()).orElseThrow(()->new OriginalConflictException("个人来源归档缺失"));
                        if(!old.getOriginal().equals(original)||!old.getOriginalDigest().equals(player.getOriginalDigest()))
                            throw new OriginalConflictException("个人完成来源原件不同或已损坏");
                    }
                }
                return inserted?Outcome.ARCHIVED:Outcome.DUPLICATE;
            });
        } catch(SQLException failed) { throw new IllegalStateException("战斗完成来源归档失败，保留消费位点",failed); }
    }

    private boolean insertCompletion(Connection c,BattleCompletionRow candidate)throws SQLException {
        try { db.insert(c,candidate);return true; }
        catch(SQLException conflict) {
            // 与评分存储沿用同一重复键判据：生产 MySQL/TiDB 1062，测试 H2 SQLState 23505。
            if(RatingSqlErrors.isDuplicateKey(conflict))return false;
            throw conflict;
        }
    }

    /** 游标只用于公平扫描，不授予写权限；每次确认仍锁定原件。失败成员不会挡住后续成员。 */
    public java.util.List<BattleCompletionRow> pendingResults(long after) {
        return pendingResults(after, com.game.common.workshard.WorkShard.SqlFilter.ALL);
    }

    /** 按 64 片分工扫描全局终局待投来源：片条件（MOD(battle_id,64) IN(...)）置于 LIMIT 之前。 */
    public java.util.List<BattleCompletionRow> pendingResults(long after,
            com.game.common.workshard.WorkShard.SqlFilter shardFilter) {
        var filter = shardFilter == null ? com.game.common.workshard.WorkShard.SqlFilter.ALL : shardFilter;
        if (filter.isNone()) {
            return java.util.List.of();
        }
        try(Connection c=source.getConnection()) {
            return db.findAllInShards(c,BattleCompletionRow.class,filter,
                    "terminal_decision=1 AND result_published=0 AND battle_id>? ORDER BY battle_id LIMIT 16",PbMysql.uint64(after));
        } catch(SQLException failure) { throw new IllegalStateException("全局结果待投来源读取失败",failure); }
    }
    /** 已到期的个人来源，按到期先后取；首投（还没入箱）与等待 APPLIED 分开取，等待行攒得再多也占不满首投的名额。片条件在 LIMIT 之前。 */
    public java.util.List<BattlePlayerCompletionRow> pendingInbox(boolean first,com.game.common.workshard.WorkShard.SqlFilter shard,int limit) {
        if(shard.isNone())return java.util.List.of();
        try(Connection c=source.getConnection()) {
            return db.findAllInShards(c,BattlePlayerCompletionRow.class,shard,"applied=0 AND "+(first?"inbox_seq=0":"inbox_seq>0")
                    +" AND owner_revision>0 AND retry_ms<=? ORDER BY retry_ms,battle_id,player_id LIMIT ?",nowMillis(c),limit);
        } catch(SQLException failure){throw new IllegalStateException("个人来源到期分批读取失败",failure);}
    }
    /** 一次投递的租约：认领后没来得及回写就退出的，到期由任一副本重投同一份原件。 */
    private static final long INBOX_LEASE_MS=30_000L;
    /** 以读到的到期时刻为条件改成本轮租约；改不到 = 别的副本先领走了。不锁玩家：原件与归属写下后不变，角色删掉以后他的行也要能销账。 */
    public boolean claimInboxAttempt(BattlePlayerCompletionRow expected) {
        return inboxWrite((c,stamp)->update(c,"UPDATE match_battle_player_completion SET retry_ms=? WHERE battle_id=? AND player_id=? AND applied=0 AND inbox_seq=?"
                +" AND retry_ms=? AND retry_ms<=?",stamp+INBOX_LEASE_MS,PbMysql.uint64(expected.getBattleId()),PbMysql.uint64(expected.getPlayerId()),
                PbMysql.uint64(expected.getInboxSeq()),PbMysql.uint64(expected.getRetryMs()),stamp))==1;
    }
    /** 收件箱对一条个人来源的答复：等玩家执行、已入账、角色已删除（本人的结算随角色作废）。 */
    public enum InboxReceipt { PENDING, APPLIED, ROLE_REMOVED }
    /**
     * 按已验签的答复推进。PENDING 记下永久 seq，按签发至今的时间退避；另两种销账并清空个人原件——读原件的只有投递，销账后不再投。
     * 已销账或 seq 不同的行改不到，不报错：结论早已落下。
     */
    public void inboxReceipt(BattlePlayerCompletionRow expected,long seq,InboxReceipt receipt) {
        if(seq==0&&receipt!=InboxReceipt.ROLE_REMOVED||expected.getInboxSeq()!=0&&expected.getInboxSeq()!=seq)
            throw new SecurityException("the permanent inbox seq was replaced");
        Object battle=PbMysql.uint64(expected.getBattleId()),player=PbMysql.uint64(expected.getPlayerId()),at=PbMysql.uint64(seq);
        String same=" WHERE battle_id=? AND player_id=? AND applied=0 AND (inbox_seq=0 OR inbox_seq=?)";
        inboxWrite((c,stamp)->receipt==InboxReceipt.PENDING
                ?update(c,"UPDATE match_battle_player_completion SET inbox_seq=?,retry_ms=?"+same,at,
                        stamp+pendingDelayMs(expected.getIssuedAtMs(),stamp),battle,player,at)
                :update(c,"UPDATE match_battle_player_completion SET inbox_seq=?,applied=1,role_removed=?,retry_ms=0,original=?"+same,at,
                        receipt==InboxReceipt.ROLE_REMOVED?1:0,new byte[0],battle,player,at));
    }
    /** 等玩家执行的查单退避：从 5 秒起随签发至今的时间翻倍，封顶 5 分钟——不再上线的玩家会一直留着行。 */
    static long pendingDelayMs(long issued,long stamp) {
        long delay=5_000L;
        for(long age=stamp-issued;delay<300_000L&&age>=delay;delay*=2)age-=delay;
        return Math.min(delay,300_000L);
    }
    @FunctionalInterface private interface InboxWrite { int run(Connection c,long stamp)throws SQLException; }
    private int inboxWrite(InboxWrite write) {
        try { return MatchTx.run(source,c -> write.run(c,nowMillis(c))); }
        catch(SQLException failure){throw new IllegalStateException("personal settlement outbox write failed; the row stays pending",failure);}
    }
    private static int update(Connection c,String sql,Object...args)throws SQLException {
        try(var statement=c.prepareStatement(sql)) {
            statement.setQueryTimeout(3);for(int i=0;i<args.length;i++)statement.setObject(i+1,args[i]);return statement.executeUpdate();
        }
    }
    private long nowMillis(Connection c)throws SQLException { return clock.now(c); }
    private static long databaseNowMillis(Connection c)throws SQLException {
        try(var query=c.prepareStatement("SELECT CURRENT_TIMESTAMP(3)")) {
            query.setQueryTimeout(3);
            try(var rows=query.executeQuery()){
                if(!rows.next()||rows.getTimestamp(1)==null)throw new SQLException("缺少数据库时间");
                long stamp=rows.getTimestamp(1).getTime();if(stamp<0)throw new SQLException("数据库时间无效");return stamp;
            }
        }
    }
    public void resultPublished(BattleCompletionRow expected) {
        try {
            MatchTx.run(source,c -> {
                var row=db.findOneByPkForUpdate(c,BattleCompletionRow.newBuilder().setBattleId(expected.getBattleId()).build()).orElseThrow();
                if(row.getTerminalDecision()!=1||!row.getOriginal().equals(expected.getOriginal())
                        ||!row.getOriginalDigest().equals(expected.getOriginalDigest()))throw new SQLException("全局结果确认原件不同");
                return db.updateByPk(c,row.toBuilder().setResultPublished(true).build());
            });
        } catch(SQLException failure) { throw new IllegalStateException("全局结果已投回执提交未知，须原字节重放",failure); }
    }
    private static Map<Long,BattleSettlementData> validate(BattleResultConsumer.Received received) {
        return validateOriginal(received.event(), received.original());
    }

    /** 只有新执行来源递归拒绝未知资产字段；旧Kafka归档仍逐字保存原件。 */
    public static Map<Long,BattleSettlementData> validateTerminal(ByteString original) {
        final BattleResultEvent event;
        try { event=BattleResultEvent.parseFrom(original); }
        catch(InvalidProtocolBufferException bad) { throw new IllegalArgumentException("终局原件损坏",bad); }
        if(event.getSettlementFormatVersion()!=1 || unknown(event))throw new IllegalArgumentException("终局版本或嵌套资产语义未知");
        var values=validateOriginal(event,original);
        for(var value:values.values())if(value.getSerializedSize()>16*1024)throw new IllegalArgumentException("个人终局超过Inbox固定16KiB上限");
        java.util.Set<Long> fled=new java.util.TreeSet<>(Long::compareUnsigned),dead=new java.util.TreeSet<>(Long::compareUnsigned);
        for(var value:values.values()) {
            if(value.getFled())fled.add(value.getPlayerId());
            if(value.getIsDead())dead.add(value.getPlayerId());
        }
        if(!event.getFledPlayerIdsList().equals(new java.util.ArrayList<>(fled))
                ||!event.getDeadPlayerIdsList().equals(new java.util.ArrayList<>(dead)))
            throw new IllegalArgumentException("全局逃跑/阵亡名单与逐人原件不同或非唯一升序");
        return values;
    }
    /** 这份终局是不是可能只有别的版本认得：请求或正文带不认识的字段，或结算格式版本不同。解不开不算——新字段只会落进未知字段。 */
    public static boolean versionSkew(com.game.proto.match.CommitBattleOutcomeRequest request) {
        if(unknown(request))return true;
        try {
            var event=BattleResultEvent.parseFrom(request.getRawResultPayload());
            return event.getSettlementFormatVersion()!=1||unknown(event);
        } catch(InvalidProtocolBufferException corrupt) { return false; }
    }
    private static boolean unknown(com.google.protobuf.Message message) {
        if(!message.getUnknownFields().asMap().isEmpty())return true;
        for(var field:message.getAllFields().entrySet()) {
            if(field.getKey().getJavaType()!=com.google.protobuf.Descriptors.FieldDescriptor.JavaType.MESSAGE)continue;
            if(field.getKey().isRepeated()) {
                for(Object value:(java.util.List<?>)field.getValue())if(unknown((com.google.protobuf.Message)value))return true;
            } else if(unknown((com.google.protobuf.Message)field.getValue()))return true;
        }
        return false;
    }
    private static Map<Long,BattleSettlementData> validateOriginal(BattleResultEvent event,ByteString original) {
        if(original.isEmpty()||original.size()>MAX_SOURCE_BYTES)
            throw new IllegalArgumentException("完成来源原件为空或过大");
        try {
            if(!BattleResultEvent.parseFrom(original).equals(event))throw new IllegalArgumentException("完成来源与解析事件不一致");
        } catch(InvalidProtocolBufferException malformed) { throw new IllegalArgumentException("完成来源原件损坏",malformed); }
        int version=event.getSettlementFormatVersion();
        if(version==0) {
            if(event.getSettlementsCount()!=0)throw new IllegalArgumentException("旧结果不能冒充完整个人来源");
            return Map.of();
        }
        if(version!=1)throw new IllegalArgumentException("不支持的结算来源版本");
        if(event.getBattleId()==0||event.getOutcomeValue()<1||event.getOutcomeValue()>3
                ||event.getSettlementsCount()<1)
            throw new IllegalArgumentException("完成来源对局、终局或人数无效");
        Map<Long,Integer> roster=new HashMap<>();java.util.Set<Integer> teams=new java.util.HashSet<>();
        for(var team:event.getTeamsList()) {
            if(!teams.add(team.getTeamIndex())||team.getPlayerIdsCount()==0)throw new IllegalArgumentException("完成来源队伍重复或为空");
            for(long player:team.getPlayerIdsList())
                if(player==0||roster.putIfAbsent(player,team.getTeamIndex())!=null)throw new IllegalArgumentException("完成来源成员重复或为零");
        }
        Map<Long,BattleSettlementData> out=new LinkedHashMap<>();
        for(var settlement:event.getSettlementsList()) {
            Integer team=roster.get(settlement.getPlayerId());
            if(team==null||team!=settlement.getPlayerTeamIndex()||settlement.getBattleId()!=event.getBattleId()
                    ||settlement.getOutcomeValue()!=event.getOutcomeValue()||settlement.getTotalRounds()!=event.getTotalRounds()
                    ||out.putIfAbsent(settlement.getPlayerId(),settlement)!=null)
                throw new IllegalArgumentException("个人完成来源与成员、队伍、终局或回合不一致");
        }
        if(out.size()!=roster.size())throw new IllegalArgumentException("完成来源没有完整覆盖成员");
        return out;
    }

    public static ByteString digest(ByteString original) {
        try { return ByteString.copyFrom(MessageDigest.getInstance("SHA-256").digest(original.toByteArray())); }
        catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
