package com.game.match.global;

import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerSessionAuthority;
import com.game.common.workshard.WorkShard;
import com.game.common.zone.MergedZoneResolver;
import com.game.api.proto.SessionContext;
import com.game.match.MatchProperties;
import com.game.match.global.pb.*;
import com.game.match.ranked.PlayModeCatalog;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.TableOption;
import com.game.pbmysql.TidbLayout;
import com.game.proto.match.ResolveStrandedFormationRequest;
import com.game.proto.match.ResolveStrandedFormationResponse;
import com.game.proto.match.StrandedFormation;
import com.game.proto.match.StrandedFormationMode;
import com.game.proto.match.StrandedFormationVerdict;
import com.google.protobuf.ByteString;
import java.sql.*;
import java.util.*;
import java.util.function.Supplier;
import javax.sql.DataSource;

/** TiDB是票据、邀请、成局和原请求的唯一权威。提交先unsigned全员P，再领域原件/票；finish先P再F及原票，单独工作租约只锁F。 */
public final class GlobalMatchStore implements com.game.match.ranked.RankedRollover.SeasonQueue {
    /**
     * 原deadline仍约束运行；只给终局提交留固定60秒，随后才可竞争永久ABORT。与 scene FIGHTING 冻结的到期判据共用
     * {@link com.game.api.match.MatchBudgets#TERMINAL_OUTCOME_GRACE_MS} 这一个常量（改它要连带核对 scene 的冻结与锁 TTL）。
     */
    static final long TERMINAL_OUTCOME_GRACE_MS = com.game.api.match.MatchBudgets.TERMINAL_OUTCOME_GRACE_MS;
    /** 成局行的调度字段退休后的值：COMPLETE 已落库，恢复循环不再访问它。 */
    static final long NO_RETRY_MS = Long.MAX_VALUE;
    /** 这一局的结局已定：已中止，或已建房且终局已落库。 */
    public static boolean outcomeDecided(GlobalFormationRow f) {
        return f.getState() == 5 || f.getState() == 4 && f.getRetryMs() == NO_RETRY_MS;
    }
    /** 一代工作租约；也是成局期限里留给备战的那一段。 */
    static final long WORK_LEASE_MS = 120_000;
    /** 入口放上一局的票至多花这么久，且不超过入口剩余时间的一半。 */
    static final long FINISHED_TICKET_RELEASE_BUDGET_MS = 500;
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(GlobalMatchStore.class);
    private final java.util.concurrent.locks.ReentrantReadWriteLock publication=new java.util.concurrent.locks.ReentrantReadWriteLock(true);
    private final java.util.concurrent.atomic.AtomicLong rootAccepted=new java.util.concurrent.atomic.AtomicLong(),rootSettled=new java.util.concurrent.atomic.AtomicLong();
    private final ThreadLocal<long[]> rootWork=new ThreadLocal<>();
    private volatile boolean rootsClosed,preparedOnly;
    private volatile String maintenanceOperation="";
    public void prepareOnly(){publication.writeLock().lock();try{if(!maintenanceOperation.isEmpty()||rootAccepted.get()!=0)throw new IllegalStateException("旧root不能成为新prepared boot");rootsClosed=true;preparedOnly=true;}finally{publication.writeLock().unlock();}}
    public void openPrepared(){publication.writeLock().lock();try{if(!preparedOnly||!maintenanceOperation.isEmpty()||rootAccepted.get()!=0||rootSettled.get()!=0)throw new IllegalStateException("只有全新prepared boot可一次开放");rootsClosed=false;preparedOnly=false;}finally{publication.writeLock().unlock();}}
    public javax.sql.DataSource maintenanceDataSource(){return source;}
    public void closeRoots(String run){
        if(!UUID.fromString(run).toString().equals(run))throw new IllegalArgumentException("维护run必须为规范UUID");
        publication.writeLock().lock();try{if(!maintenanceOperation.isEmpty()&&!maintenanceOperation.equals(run))throw new IllegalStateException("不能替换原维护run");maintenanceOperation=run;rootsClosed=true;}finally{publication.writeLock().unlock();}
    }
    void requireNewRoot(){if(rootsClosed)throw new java.util.concurrent.RejectedExecutionException("Match维护永久拒绝新root，已存在原请求仍由relay续跑");var work=rootWork.get();if(work==null)throw new IllegalStateException("新root不在同publication事务内");work[0]=Math.addExact(work[0],1);rootAccepted.incrementAndGet();}
    public boolean rootsClosed(){return rootsClosed;}
    /** 观战与匹配共用同一物理boot的publication切口，持锁直到提交/回滚完成。 */
    <T>T watchPublication(java.util.function.Supplier<T> transaction){
        publication.readLock().lock();boolean outer=rootWork.get()==null;if(outer)rootWork.set(new long[1]);
        try{T result=transaction.get();if(outer)rootSettled.addAndGet(rootWork.get()[0]);return result;}
        finally{if(outer)rootWork.remove();publication.readLock().unlock();}
    }
    public boolean rootsSettled(){return rootsClosed&&rootAccepted.get()==rootSettled.get();}
    public byte[] rootsFrontier(){if(!rootsSettled())throw new IllegalStateException("新root事务仍有未确认结局");return publicationFrontier();}
    public byte[] publicationFrontier(){try{return java.security.MessageDigest.getInstance("SHA-256").digest(java.nio.ByteBuffer.allocate(16).putLong(rootAccepted.get()).putLong(rootSettled.get()).array());}catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}}
    private void rootRollbackConfirmed(){var work=rootWork.get();if(work!=null){rootSettled.addAndGet(work[0]);work[0]=0;}}
    private final DataSource source;
    private final PbMysql db = registry();
    /** 全球匹配的权威表；由 {@link com.game.match.MatchTables} 统一迁移与核对（热表在 TiDB 上怎么铺开也写在那里），构造时不再核。 */
    public static PbMysql registry(){var db=new PbMysql();
        db.register(GlobalProfileRow.getDefaultInstance(),TableOption.withTiDBPresplit(TidbLayout.scatteredIdCuts()));
        db.register(GlobalTicketRow.getDefaultInstance(),TableOption.withTiDBHashPartitions("player_id",WorkShard.SHARDS));
        db.register(GlobalQueueUnitRow.getDefaultInstance(),TableOption.withTiDBKeyPartitions("unit_id",WorkShard.SHARDS));
        db.register(GlobalJoinIntentRow.getDefaultInstance(),TableOption.withTiDBHashPartitions("player_id",WorkShard.SHARDS));
        db.register(GlobalDirectIntentRow.getDefaultInstance(),TableOption.withTiDBHashPartitions("owner_id",WorkShard.SHARDS));
        db.register(GlobalFormationRow.getDefaultInstance(),TableOption.withTiDBHashPartitions("battle_id",WorkShard.SHARDS));
        com.game.match.rating.BattleCompletionStore.register(db);
        db.register(GlobalRankSourceRow.getDefaultInstance());
        db.register(GlobalRankOutboxRow.getDefaultInstance());
        db.register(GlobalRankRemovalRow.getDefaultInstance());
        db.register(GlobalPolicyRow.getDefaultInstance());
        db.register(GlobalChallengeRow.getDefaultInstance());
        db.register(GlobalWatchingRow.getDefaultInstance());
        db.register(GlobalWatchRequestRow.getDefaultInstance());
        db.register(GlobalWatchHeadRow.getDefaultInstance());
        db.register(GlobalManualResolutionRow.getDefaultInstance());
        return db;
    }
    private final GlobalMatchProperties config;
    private final MatchProperties.Rating rating;
    private final GlobalQueueUnits units;
    private final com.game.common.team.TeamPolicyAuthority.Contract teamPolicy;
    // 以下几项在 Store 交给任何后台循环与 RPC 之前各装配一次，之后只读；单测可不装。
    private volatile DeadlineAbort.Probe deadlineProbe;
    private volatile com.game.match.metrics.MatchMetrics metrics;
    private volatile com.game.match.tournament.TournamentStore tournaments;
    private volatile com.game.match.ranked.RankedStore ranked;
    private volatile WorkShard.Membership workShard;
    private volatile java.util.function.IntUnaryOperator battleSeconds=config->com.game.match.ranked.PlayModeCatalog.DEFAULT_BATTLE_SECONDS;
    private volatile MatchScope scope=MatchScope.OPEN;
    private volatile Supplier<MergedZoneResolver> mergedZones=()->MergedZoneResolver.of(Map.of());

    /** 截止作废的取证口。没装 = 一律判不了，只有越过硬上限才作废（{@link DeadlineAbort}）。 */
    public void bindDeadlineProbe(DeadlineAbort.Probe probe){this.deadlineProbe=Objects.requireNonNull(probe);}
    public GlobalMatchStore withMetrics(com.game.match.metrics.MatchMetrics metrics){this.metrics=Objects.requireNonNull(metrics);return this;}
    /** 群仙问道赛：成局绑定对局、作废与发房前失败退回对局都在成局侧的同一笔事务里。 */
    public GlobalMatchStore withTournamentStore(com.game.match.tournament.TournamentStore store){this.tournaments=store;return this;}
    /** 论剑：赛季上下文在成局事务里冻结，换季要等的局在成局时登记、作废与发房前失败时销掉。 */
    public GlobalMatchStore withRanked(com.game.match.ranked.RankedStore store){this.ranked=store;return this;}
    /** 换季时各副本分片关旧季的单；没装就一个副本全关。 */
    GlobalMatchStore withWorkShard(WorkShard.Membership membership){this.workShard=membership;return this;}
    /** 模板的战斗时长（秒），成局期限按它算；配表热更后下一局即用新值。 */
    public GlobalMatchStore withBattleSeconds(java.util.function.IntUnaryOperator seconds){this.battleSeconds=Objects.requireNonNull(seconds);return this;}
    /** 提交点复核「等了这么久，能不能和别的区成局」用的大区表与合服映射；票上存的是原始区，算范围前先解析到最终区。 */
    GlobalMatchStore withScope(MatchScope scope,Supplier<MergedZoneResolver> mergedZones){this.scope=Objects.requireNonNull(scope);this.mergedZones=Objects.requireNonNull(mergedZones);return this;}

    public GlobalMatchStore(DataSource source, GlobalMatchProperties config) throws SQLException {
        this(source,config,new MatchProperties());
    }
    public GlobalMatchStore(DataSource source,GlobalMatchProperties config,MatchProperties properties)throws SQLException {
        this.source = source;
        this.config = config;
        this.rating=properties.rating();
        try(var c=source.getConnection()){this.teamPolicy=com.game.common.team.TeamPolicyAuthority.load(c,3);}
        this.units=new GlobalQueueUnits(db,rating);
        try (Connection c = source.getConnection()) {
            if (config.requireTiDb()) {
                try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT @@version,@@tidb_read_consistency,@@tidb_replica_read,@@tidb_txn_mode,@@tidb_read_staleness,@@tidb_snapshot,@@tidb_low_resolution_tso")) {
                    if (!r.next() || !r.getString(1).toLowerCase(Locale.ROOT).contains("tidb") || !r.getString(2).equals("strict")
                            || !r.getString(3).equals("leader") || !r.getString(4).equals("pessimistic") || r.getLong(5) != 0
                            || !r.getString(6).isEmpty() || r.getBoolean(7)) throw new SQLException("全球匹配物理连接强读门禁失败");
                }
            }
        }
        tx(c->{
            var mac=javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(config.probeSecret().getBytes(java.nio.charset.StandardCharsets.UTF_8),"HmacSHA256"));
            var tolerance=rating.tolerance();
            var bytes=("global-match-policy-v1|"+config.waitSeconds()+"|"+config.hardLatencyMs()+"|"+config.profileTtlSeconds()+"|"
                    +rating.enabled()+"|"+tolerance.base()+"|"+tolerance.stepSeconds()+"|"+tolerance.stepDelta()+"|"+tolerance.max()+"|"+tolerance.maxWaitSeconds()
                    // 模板目录（PlayMode / Dungeon）不进指纹：改表滚动生效，不需要停全部副本
                    +"|"+properties.challengeTtl().toMillis()+"|"+config.scopeGroupSeconds()+"|"+config.scopeGlobalSeconds()
                    +"|"+java.util.HexFormat.of().formatHex(teamPolicy.original()))
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var policy=GlobalPolicyRow.newBuilder().setPolicyId(1).setFingerprint(ByteString.copyFrom(mac.doFinal(bytes))).build();
            db.insertIgnore(c,policy);
            if(!db.findOneByPkForUpdate(c,policy).orElseThrow().getFingerprint().equals(policy.getFingerprint()))
                throw new IllegalStateException("全球匹配副本策略或探测密钥不一致，须统一停服变更");
            return null;
        });
    }

    /** 排队要的网络探测不合格：没有、换过计划或会话、过期（16022，客户端重测）；都超过时延上限（16023）。不是服务器故障。 */
    public static final class ProbeRejectedException extends SQLException {
        private final int tipId;
        ProbeRejectedException(int tipId,String message){super(message);this.tipId=tipId;}
        public int tipId(){return tipId;}
        /** 事务外壳会再包一层，沿 cause 找回原因；没有返回 null。 */
        public static ProbeRejectedException in(Throwable failure){
            for(int depth=0;failure!=null&&depth<16;depth++,failure=failure.getCause())if(failure instanceof ProbeRejectedException found)return found;
            return null;
        }
    }
    private GlobalProbeProfile admissibleProbe(GlobalProfileRow row,String plan,String binding,long stamp)throws Exception {
        var probe=row==null?null:GlobalProbeProfile.parseFrom(row.getPayload());
        if(probe==null||!probe.getPlanId().equals(plan)||!probe.getSessionBinding().equals(binding)||row.getExpiresMs()<=stamp)
            throw new ProbeRejectedException(com.game.table.MatchErrorTip.match_error.kMatchProbeRequired_VALUE,"queue admission has no valid probe for this session");
        if(GlobalRegionPolicy.latencies(probe,stamp,config.hardLatencyMs()).isEmpty())
            throw new ProbeRejectedException(com.game.table.MatchErrorTip.match_error.kMatchNoRegionWithinLatency_VALUE,"no region within the latency limit");
        return probe;
    }

    @FunctionalInterface private interface Work<T> { T apply(Connection c) throws Exception; }
    private <T> T tx(Work<T> work) {return tx(Deadline.after(3000),work);}
    private <T>T tx(Deadline deadline,Work<T> work){
        return watchPublication(()->transact(deadline,work));
    }
    /** COMMIT 发出以后才出的错：可能已经写进去了。只作 cause，外面仍是 {@link Deadline.DependencyException}。 */
    private static final class CommitOutcomeUnknownException extends SQLException {
        CommitOutcomeUnknownException(Exception cause){super("the commit outcome is unknown",cause);}
    }
    /** 与 Go {@code Store.Fenced} 相同：最多两次。 */
    private static final int TX_ATTEMPTS=2;
    /**
     * 撞死锁、等锁超时、写冲突、提交前断线时整笔都没写进去，按原因计数并从头再跑一次，所以事务体对外面的变量只赋值，也不在里面发消息、记数。
     * COMMIT 发出以后出的错不重做：可能已经写进去了。
     */
    private <T> T transact(Deadline deadline,Work<T> work) {
        for(int attempt=1;;attempt++) {
            boolean[] committing={false};
            try { return transactOnce(deadline,work,committing); }
            catch(Exception e) {
                String cause=null;
                for(Throwable t=e;t!=null&&cause==null;t=t.getCause())
                    cause=t instanceof SQLException sql?com.game.discovery.sql.AuthorityJdbc.rolledBackCause(sql,committing[0]):null;
                if(cause!=null)com.game.discovery.sql.AuthorityJdbc.countRolledBack(cause,attempt,e);
                if(cause==null&&committing[0])throw new Deadline.DependencyException("全球匹配 SQL 操作失败",new CommitOutcomeUnknownException(e));
                if(cause==null||attempt>=TX_ATTEMPTS||deadline.expired())throw new Deadline.DependencyException("全球匹配 SQL 操作失败", e);
                try{Thread.sleep(java.util.concurrent.ThreadLocalRandom.current().nextLong(5,15));}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new Deadline.DependencyException("全球匹配 SQL 操作失败", e);}
            }
        }
    }
    private <T> T transactOnce(Deadline deadline,Work<T> work,boolean[] committing) throws Exception {
        if(deadline.expired())throw new Deadline.DependencyException("全球SQL事务预算到期");
        try (Connection c = source.getConnection()) {
            int previousTimeout=c.getNetworkTimeout();Exception pending=null;
            c.setNetworkTimeout(Runnable::run,(int)Math.max(1,Math.min(3000,deadline.remainingMillis())));
            c.setAutoCommit(false);
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            try { com.game.common.player.PlayerRouteAuthority.requireMeta(c,(int)Math.max(1,Math.min(3,(deadline.remainingMillis()+999)/1000)),true); if(!java.util.Arrays.equals(teamPolicy.original(),com.game.common.team.TeamPolicyAuthority.load(c,3).original()))throw new SQLException("Team策略世代已改变，旧Match实例必须退出"); T result = work.apply(c); if(deadline.expired())throw new SQLTimeoutException("全球SQL提交预算到期"); committing[0]=true;c.commit(); return result; }
            catch (Exception e) { pending=e;try { c.rollback();if(!committing[0])rootRollbackConfirmed(); } catch (SQLException rollback) { e.addSuppressed(rollback); } throw e; }
            // 连接已断时还原设置也会抛：不能盖掉原来的错误，它决定能不能重做
            finally {try{c.setNetworkTimeout(Runnable::run,previousTimeout);}catch(SQLException restore){if(pending==null)throw restore;pending.addSuppressed(restore);}}
        }
    }
    private static long now(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT CURRENT_TIMESTAMP(3)")) {
            if (!r.next() || r.getTimestamp(1) == null) throw new SQLException("缺少数据库时间");
            return r.getTimestamp(1).getTime();
        }
    }
    public long now() { return tx(GlobalMatchStore::now); }
    private static void owner(Connection c,long player,String account,long revision)throws SQLException {
        PlayerSessionAuthority.lock(c,player,account,revision,3);
    }
    private static void actor(Connection c,SessionContext session)throws SQLException {
        if(session==null)throw new SecurityException("缺少原会话身份");
        owner(c,session.getPlayerId(),session.getAccount(),session.getOwnerRevision());
    }
    private GlobalProbeProfile originalProfile(Connection c,long player)throws Exception {
        return GlobalProbeProfile.parseFrom(db.findOneByPk(c,GlobalProfileRow.newBuilder().setPlayerId(player).build()).orElseThrow().getPayload());
    }
    private void owners(Connection c,List<GlobalTicketRow> rows)throws SQLException {
        if(rows.stream().map(GlobalTicketRow::getPlayerId).distinct().count()!=rows.size())throw new IllegalArgumentException("原名单重复");
        com.game.common.player.PlayerRouteAuthority.lock(c,rows.stream().map(GlobalTicketRow::getPlayerId).toList(),3);
        for(var row:rows.stream().sorted((a,b)->Long.compareUnsigned(a.getPlayerId(),b.getPlayerId())).toList())
            owner(c,row.getPlayerId(),row.getOwnerAccount(),row.getOwnerRevision());
    }
    public void authorize(SessionContext session){tx(c->{actor(c,session);return null;});}
    private void noWatching(Connection c,long player)throws SQLException {
        var row=db.findOneByPkForUpdate(c,GlobalWatchingRow.newBuilder().setPlayerId(player).build());
        if(row.isPresent()&&row.get().getState()!=5)throw new IllegalStateException("原观战尚无安全取消证明");
    }
    public GlobalTicketRow ticket(SessionContext session){return tx(c->{actor(c,session);return locked(c,session.getPlayerId());});}
    /**
     * 入口读到一张已建房的票时先看那一局结清没有：有永久终局且本人已入账就当场放掉（不等后台巡检），回 true。只认库里的原件，不问 battle 节点。
     * 自带短预算；放不成（没结清、超时、库出错）都回 false、只记日志，入口照原票判「战斗中」，结论不受影响。
     */
    boolean releaseFinished(GlobalTicketRow seen,Deadline outer){
        if(seen==null||seen.getState()!=3)return false;
        long budget=Math.min(FINISHED_TICKET_RELEASE_BUDGET_MS,outer.remainingMillis()/2);
        if(budget<=0)return false;
        try{
            return tx(Deadline.after(budget),c->{
                owner(c,seen.getPlayerId(),seen.getOwnerAccount(),seen.getOwnerRevision());
                return com.game.common.player.MatchEntryAuthority.releaseFinishedTicket(c,seen.getPlayerId(),1);
            });
        }catch(RuntimeException failure){
            log.warn("[match] 放上一局的票没成，按仍占着处理 player={} battle={}: {}",Long.toUnsignedString(seen.getPlayerId()),
                    Long.toUnsignedString(seen.getFormationId()),String.valueOf(failure.getCause()==null?failure:failure.getCause()));
            return false;
        }
    }
    private GlobalTicketRow locked(Connection c, long player) throws SQLException {
        var key = GlobalTicketRow.newBuilder().setPlayerId(player).build();
        var existing = db.findOneByPkForUpdate(c, key);
        if (existing.isEmpty()) {
            db.insertIgnore(c, key.toBuilder().setState(4).build());
            existing = db.findOneByPkForUpdate(c, key);
        }
        var row = existing.orElseThrow();
        if(row.getState()==0&&row.getTicket().isEmpty()&&row.getRequestId().isEmpty()&&row.getProfile().isEmpty()&&row.getFormationId()==0) {
            row=row.toBuilder().setState(4).build();db.updateByPk(c,row);
        }
        if (row.getState() == 1 && row.getExpiresMs() <= now(c) && row.getQueueUnitId().isEmpty()) {
            row = row.toBuilder().setState(4).build();
            db.updateByPk(c, row);
        }
        return row;
    }
    /** 内部咨询只读；缺票返回终止视图，不能在未知原身份时补写玩家占位。 */
    public GlobalTicketRow ticket(long player) { return tx(c -> db.findOneByPk(c,GlobalTicketRow.newBuilder().setPlayerId(player).build()).orElse(GlobalTicketRow.newBuilder().setPlayerId(player).setState(4).build())); }
    /** 读取单人匹配票据对应的持久化 JoinQueueRequest 原件（用于恢复残局/奇谈的可选免费预设意愿）。 */
    public java.util.Optional<com.game.proto.match.JoinQueueRequest> joinRequestForTicket(long player, String ticketId) {
        if (ticketId == null || ticketId.isEmpty()) return java.util.Optional.empty();
        return tx(c -> {
            var ticket = db.findOneByPk(c, GlobalTicketRow.newBuilder().setPlayerId(player).build()).orElse(null);
            if (ticket == null || !ticketId.equals(ticket.getTicket()) || ticket.getRequestId().isEmpty()) {
                return java.util.Optional.empty();
            }
            var intent = db.findOneByPk(c, intentKey(player, ticket.getRequestId())).orElse(null);
            if (intent == null || intent.getRequestPayload().isEmpty()) return java.util.Optional.empty();
            try {
                return java.util.Optional.of(com.game.proto.match.JoinQueueRequest.parseFrom(intent.getRequestPayload()));
            } catch (com.google.protobuf.InvalidProtocolBufferException bad) {
                throw new IllegalStateException("Join原件损坏", bad);
            }
        });
    }
    public GlobalProfileRow profile(long player) { return tx(c -> db.findOneByPk(c,
            GlobalProfileRow.newBuilder().setPlayerId(player).build()).orElseThrow()); }
    public void plan(long player, GlobalProbeProfile profile, long expiry) {
        tx(c -> { requireNewRoot();owner(c,player,profile.getOwnerAccount(),profile.getOwnerRevision());
            db.upsert(c, GlobalProfileRow.newBuilder().setPlayerId(player).setPayload(profile.toByteString()).setExpiresMs(expiry).build()); return null; });
    }
    public void commitProfile(long player, GlobalProbeProfile profile, long expiry) {commitProfile(player,profile,expiry,Deadline.after(3000));}
    /** @param deadline 请求截止，过了就不开事务、不提交（同 {@link #teamReplay(GlobalDirectIntentRow, ByteString, ByteString, Deadline)}） */
    public void commitProfile(long player, GlobalProbeProfile measured, long expiry, Deadline deadline) {
        tx(deadline,c -> {
            requireNewRoot();owner(c,player,measured.getOwnerAccount(),measured.getOwnerRevision());
            var old = db.findOneByPkForUpdate(c, GlobalProfileRow.newBuilder().setPlayerId(player).build()).orElseThrow();
            var before = GlobalProbeProfile.parseFrom(old.getPayload());
            var profile = measured.toBuilder().setCanary(before.getCanary()).build();
            if (old.getExpiresMs() <= now(c) || !before.getPlanId().equals(profile.getPlanId())
                    || !before.getSessionBinding().equals(profile.getSessionBinding()) || !before.getOwnerAccount().equals(profile.getOwnerAccount())
                    || before.getOwnerRevision()!=profile.getOwnerRevision()) throw new IllegalStateException("探测计划已被替换");
            db.updateByPk(c, old.toBuilder().setPayload(profile.toByteString()).setExpiresMs(expiry).build());
            // 续测不重置票号与等待；只更新同一会话的排队票，旧会话回执不能覆盖重连后的票。
            var ticket = db.findOneByPkForUpdate(c, GlobalTicketRow.newBuilder().setPlayerId(player).build());
            if (ticket.isPresent() && ticket.get().getState() == 1
                    && GlobalProbeProfile.parseFrom(ticket.get().getProfile()).getSessionBinding().equals(profile.getSessionBinding())) {
                var updated=ticket.get().toBuilder().setProfile(profile.toByteString()).setExpiresMs(expiry)
                        .setPreferredRegion(GlobalRegionPolicy.preferred(profile,now(c))).build();
                db.updateByPk(c,updated);units.refresh(c,updated.getQueueUnitId());
            }
            return null;
        });
    }
    public GlobalTicketRow join(long player, String request, String plan, String binding, int mode, int configId, int size, int zone, long rating) {
        return join(null,player,request,plan,binding,mode,configId,size,zone,rating,Deadline.after(3000));
    }
    /** 前台原UUID先回放，不能被其后形成的战斗锁或离线状态改成另一笔新请求。 */
    public GlobalJoinIntentRow existingJoin(SessionContext session,com.game.proto.match.JoinQueueRequest request){
        var key=intentKey(session.getPlayerId(),request.getRequestId());return tx(c->{actor(c,session);var row=db.findOneByPk(c,key).orElse(null);if(row==null)return null;
            if(!row.getOwnerAccount().equals(session.getAccount())||row.getOwnerRevision()!=session.getOwnerRevision()||row.getCancelled())throw new SecurityException("原Join归属不同或已取消");
            if(row.getAdmissionPrepared()&&!row.getRequestPayload().equals(ByteString.copyFrom(com.game.common.token.NetworkProbes.bytes(request))))throw new SecurityException("原Join正文不同");return row;});
    }
    public GlobalJoinIntentRow prepareJoin(SessionContext session,com.game.proto.match.JoinQueueRequest request,int size,int zone,long rating,String binding) {
        return prepareJoin(session,request,size,zone,rating,binding,Deadline.after(3000));
    }
    /** @param deadline 请求截止，过了就不开事务、不提交（同 {@link #teamReplay(GlobalDirectIntentRow, ByteString, ByteString, Deadline)}） */
    public GlobalJoinIntentRow prepareJoin(SessionContext session,com.game.proto.match.JoinQueueRequest request,int size,int zone,long rating,String binding,Deadline deadline) {
        var key=intentKey(session.getPlayerId(),request.getRequestId());var payload=ByteString.copyFrom(com.game.common.token.NetworkProbes.bytes(request));
        return tx(deadline,c->{actor(c,session);var prior=db.findOneByPkForUpdate(c,key);
            if(prior.isPresent()){
                var original=prior.get();if(!original.getOwnerAccount().equals(session.getAccount())||original.getOwnerRevision()!=session.getOwnerRevision())throw new SecurityException("原Join请求属于旧归属");
                if(original.getCancelled())throw new IllegalStateException("原Join请求已取消");
                if(original.getAdmissionPrepared()&&!original.getRequestPayload().equals(payload))throw new IllegalArgumentException("原Join正文不同");
                if(!original.getAdmissionPrepared()&&original.getTicketRecord().isEmpty())throw new SQLException("旧Join原件缺少准入和原票");return original;
            }
            requireNewRoot();var previous=locked(c,session.getPlayerId());
            if(previous.getState()!=4){
                if(!previous.getOwnerAccount().equals(session.getAccount())||previous.getOwnerRevision()!=session.getOwnerRevision())throw new SecurityException("当前占用票并非原会话归属");
                if(previous.getState()==3)throw new com.game.common.player.MatchEntryAuthority.OccupiedException("上一局还没结清",true);
                // 已在排队或成局中：把那张票回给客户端，不落这次的意图——请求号不作废，票空出来后同一请求号可以再来
                return key.toBuilder().setOwnerAccount(session.getAccount()).setOwnerRevision(session.getOwnerRevision())
                    .setTicketRecord(previous.toByteString()).setResponsePayload(com.game.match.support.MatchTips.joinAlreadyQueued(previous.getTicket()).toByteString()).build();
            }
            com.game.common.player.MatchEntryAuthority.requireNoPendingLaunches(c,List.of(session.getPlayerId()),"",0,3);
            var profile=db.findOneByPk(c,GlobalProfileRow.newBuilder().setPlayerId(session.getPlayerId()).build()).orElse(null);long stamp=now(c);
            var source=admissibleProbe(profile,request.getNetworkPlanId(),binding,stamp);
            if(!source.getOwnerAccount().equals(session.getAccount())||source.getOwnerRevision()!=session.getOwnerRevision())throw new SecurityException("queue admission probe belongs to another owner");
            var role=com.game.proto.ObserverExitOriginal.newBuilder().setPlayerId(session.getPlayerId()).setOwnerAccount(session.getAccount()).setOwnerRevision(session.getOwnerRevision()).build();
            var exits=com.game.common.player.ObserverExitAuthority.capture(c,List.of(role),3);
            var pending=GlobalTicketRow.newBuilder().setPlayerId(session.getPlayerId()).setTicket(UUID.randomUUID().toString()).setRequestId(request.getRequestId()).setState(0).setMode(request.getModeValue())
                .setConfigId(request.getBattleConfigId()).setTeamSize(size).setZoneId(GlobalQueueUnits.home(c,session.getPlayerId())).setRatingCenti(rating).setEnqueuedMs(stamp).setProfile(profile.getPayload()).setExpiresMs(profile.getExpiresMs())
                .setPreferredRegion(GlobalRegionPolicy.preferred(source,stamp)).setOwnerAccount(session.getAccount()).setOwnerRevision(session.getOwnerRevision()).build();db.updateByPk(c,pending);
            var original=key.toBuilder().setOwnerAccount(session.getAccount()).setOwnerRevision(session.getOwnerRevision()).setRequestPayload(payload).setAdmissionPrepared(true)
                .setAdmissionTicket(pending.toByteString()).setSessionBinding(binding).setCreatedMs(stamp).addAllObserverExits(exits.stream().map(com.game.proto.ObserverExitOriginal::toByteString).toList()).build();db.insert(c,original);return original;
        });
    }
    public GlobalTicketRow join(SessionContext session,String request,String plan,String binding,int mode,int configId,int size,int zone,long rating) {
        return join(session,session.getPlayerId(),request,plan,binding,mode,configId,size,zone,rating,Deadline.after(3000));
    }
    /** @param deadline 请求截止，过了就不开事务、不提交（同 {@link #teamReplay(GlobalDirectIntentRow, ByteString, ByteString, Deadline)}） */
    public GlobalTicketRow join(SessionContext session,String request,String plan,String binding,int mode,int configId,int size,int zone,long rating,Deadline deadline) {
        return join(session,session.getPlayerId(),request,plan,binding,mode,configId,size,zone,rating,deadline);
    }
    public com.game.proto.match.JoinQueueResponse completeJoin(SessionContext actor,String request,com.game.proto.match.JoinQueueResponse response){return completeJoin(actor,request,response,Deadline.after(3000));}
    /** @param deadline 请求截止；没写成由后台沿持久原件补，不会多出第二张票 */
    public com.game.proto.match.JoinQueueResponse completeJoin(SessionContext actor,String request,com.game.proto.match.JoinQueueResponse response,Deadline deadline){return tx(deadline,c->{
        actor(c,actor);var key=intentKey(actor.getPlayerId(),request);var original=db.findOneByPkForUpdate(c,key).orElseThrow();
        if(!original.getOwnerAccount().equals(actor.getAccount())||original.getOwnerRevision()!=actor.getOwnerRevision()||original.getCancelled())throw new SecurityException("原Join回复身份不同或已取消");
        if(!original.getResponsePayload().isEmpty())return com.game.proto.match.JoinQueueResponse.parseFrom(original.getResponsePayload());
        db.updateByPk(c,original.toBuilder().setResponsePayload(response.toByteString()).setAdmissionCompleted(true).build());return response;});}
    public GlobalJoinIntentRow pendingJoinUpper(){return pendingJoinUpper(com.game.common.workshard.WorkShard.SqlFilter.ALL);}
    public GlobalJoinIntentRow pendingJoinUpper(com.game.common.workshard.WorkShard.SqlFilter shardFilter){
        var filter=shardFilter==null?com.game.common.workshard.WorkShard.SqlFilter.ALL:shardFilter;
        if(filter.isNone())return null;
        return tx(c->{var rows=db.findAllInShards(c,GlobalJoinIntentRow.class,filter,"admission_prepared=1 AND admission_completed=0 AND cancelled=0 ORDER BY player_id DESC,request_high DESC,request_low DESC LIMIT 1");return rows.isEmpty()?null:rows.getFirst();});
    }
    public List<GlobalJoinIntentRow> pendingJoins(long player,long high,long low,GlobalJoinIntentRow upper){
        return pendingJoins(player,high,low,upper,com.game.common.workshard.WorkShard.SqlFilter.ALL);
    }
    public List<GlobalJoinIntentRow> pendingJoins(long player,long high,long low,GlobalJoinIntentRow upper,com.game.common.workshard.WorkShard.SqlFilter shardFilter){
        var filter=shardFilter==null?com.game.common.workshard.WorkShard.SqlFilter.ALL:shardFilter;
        if(filter.isNone())return List.of();
        return tx(c->db.findAllInShards(c,GlobalJoinIntentRow.class,filter,
        "admission_prepared=1 AND admission_completed=0 AND cancelled=0 AND (player_id>? OR (player_id=? AND (request_high>? OR (request_high=? AND request_low>?)))) AND (player_id<? OR (player_id=? AND (request_high<? OR (request_high=? AND request_low<=?)))) ORDER BY player_id,request_high,request_low LIMIT 8",
        PbMysql.uint64(player),PbMysql.uint64(player),PbMysql.uint64(high),PbMysql.uint64(high),PbMysql.uint64(low),PbMysql.uint64(upper.getPlayerId()),PbMysql.uint64(upper.getPlayerId()),PbMysql.uint64(upper.getRequestHigh()),PbMysql.uint64(upper.getRequestHigh()),PbMysql.uint64(upper.getRequestLow())));
    }
    /** 只有原退出正证明已齐，才可安全终结失效的pending票；绝不换新profile延续旧请求。 */
    public boolean closeObsoleteJoin(GlobalJoinIntentRow original,Deadline deadline){return tx(deadline,c->{
        owner(c,original.getPlayerId(),original.getOwnerAccount(),original.getOwnerRevision());var current=db.findOneByPkForUpdate(c,original).orElseThrow();
        if(!current.getAdmissionTicket().equals(original.getAdmissionTicket())||!current.getRequestPayload().equals(original.getRequestPayload()))throw new SQLException("原Join准入原件已变");
        if(current.getAdmissionCompleted())return current.getCancelled();
        var pending=GlobalTicketRow.parseFrom(current.getAdmissionTicket());var profile=db.findOneByPk(c,GlobalProfileRow.newBuilder().setPlayerId(current.getPlayerId()).build());
        boolean obsolete=current.getCancelled()||pending.getExpiresMs()<=now(c)||profile.isEmpty()||profile.get().getExpiresMs()<=now(c)||!profile.get().getPayload().equals(pending.getProfile());
        if(!obsolete)return false;
        for(var bytes:current.getObserverExitsList())if(!com.game.common.player.ObserverExitAuthority.provedClosed(c,com.game.proto.ObserverExitOriginal.parseFrom(bytes),3))throw new SQLException("失效Join仍缺退出正证明");
        var ticket=locked(c,current.getPlayerId());if(ticket.equals(pending))db.updateByPk(c,ticket.toBuilder().setState(4).build());else if(!current.getCancelled())throw new SQLException("失效Join原pending票已被替换");
        db.updateByPk(c,current.toBuilder().setCancelled(true).setAdmissionCompleted(true).setResponsePayload(com.game.match.support.MatchTips.joinRejected(com.game.match.support.MatchTip.BUSY).toByteString()).build());return true;
    });}
    private GlobalTicketRow join(SessionContext session,long player, String request, String plan, String binding, int mode, int configId, int size, int zone, long rating, Deadline deadline) {
        var intentKey = intentKey(player, request); // 非法 UUID 在获取 SQL 连接前明确拒绝。
        return tx(deadline,c -> {
            var identity=originalProfile(c,player);
            if(session!=null){actor(c,session);if(!identity.getOwnerAccount().equals(session.getAccount())||identity.getOwnerRevision()!=session.getOwnerRevision())throw new SecurityException("原探测身份已经失效");}
            else owner(c,player,identity.getOwnerAccount(),identity.getOwnerRevision());
            var old = locked(c, player);
            var intent = db.findOneByPk(c, intentKey);
            if (intent.isPresent()) {
                if(!intent.get().getOwnerAccount().equals(identity.getOwnerAccount())||intent.get().getOwnerRevision()!=identity.getOwnerRevision())
                    throw new SecurityException("旧归属的排队请求原件不能重放");
                if (intent.get().getCancelled()) throw new IllegalArgumentException("匹配请求已经撤销");
                if(!intent.get().getTicketRecord().isEmpty()){
                var replayed = GlobalTicketRow.parseFrom(intent.get().getTicketRecord());
                if (replayed.getTicket().isEmpty() || replayed.getMode() != mode || replayed.getConfigId() != configId || replayed.getTeamSize() != size)
                    throw new IllegalArgumentException("相同请求号内容不同或原票损坏");
                if(!replayed.getOwnerAccount().equals(identity.getOwnerAccount())||replayed.getOwnerRevision()!=identity.getOwnerRevision())
                    throw new SecurityException("旧归属的排队请求不能在新归属重放");
                return old.getTicket().equals(replayed.getTicket()) ? old : replayed.toBuilder().setState(4).build();
                }
                if(!intent.get().getAdmissionPrepared())throw new SQLException("排队原意图未准备且缺原票");
            }
            GlobalTicketRow staged=intent.isPresent()&&intent.get().getAdmissionPrepared()&&!intent.get().getAdmissionCompleted()&&!intent.get().getAdmissionTicket().isEmpty()?GlobalTicketRow.parseFrom(intent.get().getAdmissionTicket()):null;
            if(staged!=null&&(!staged.equals(old)||old.getState()!=0||!staged.getOwnerAccount().equals(identity.getOwnerAccount())||staged.getOwnerRevision()!=identity.getOwnerRevision()))throw new SecurityException("原Join pending票被替换");
            if (staged==null&&old.getRequestId().equals(request)) {
                if(!old.getOwnerAccount().equals(identity.getOwnerAccount())||old.getOwnerRevision()!=identity.getOwnerRevision())throw new SecurityException("旧归属排队票不能补为新原件");
                if (old.getMode() != mode || old.getConfigId() != configId || old.getTeamSize() != size) throw new IllegalArgumentException("相同请求号内容不同");
                db.upsert(c, firstSeen(c,intentKey,intent).toBuilder().setOwnerAccount(identity.getOwnerAccount()).setOwnerRevision(identity.getOwnerRevision()).setTicketRecord(old.toByteString()).setAdmissionCompleted(true).build());
                return old;
            }
            if (staged==null&&old.getState()!=4) return old;
            noWatching(c,player);
            com.game.common.player.MatchEntryAuthority.requireNoPendingLaunches(c,List.of(player),"",0,3);
            if(staged!=null)for(var bytes:intent.orElseThrow().getObserverExitsList())if(!com.game.common.player.ObserverExitAuthority.provedClosed(c,com.game.proto.ObserverExitOriginal.parseFrom(bytes),3))throw new SQLException("原Join退出仍无永久取消证明");
            var profile = db.findOneByPk(c, GlobalProfileRow.newBuilder().setPlayerId(player).build()).orElseThrow();
            long stamp = now(c);
            var p = admissibleProbe(profile,plan,binding,stamp);
            if(staged!=null&&!staged.getProfile().equals(profile.getPayload()))throw new SQLException("原Join探测原件被替换，不能补新profile");
            var row = staged!=null?staged.toBuilder().setState(1).build():GlobalTicketRow.newBuilder().setPlayerId(player).setTicket(UUID.randomUUID().toString()).setRequestId(request)
                    .setMode(mode).setConfigId(configId).setTeamSize(size).setState(1).setEnqueuedMs(stamp).setZoneId(GlobalQueueUnits.home(c,player))
                    .setRatingCenti(rating).setProfile(profile.getPayload()).setExpiresMs(profile.getExpiresMs())
                    .setPreferredRegion(GlobalRegionPolicy.preferred(p,stamp)).setOwnerAccount(p.getOwnerAccount()).setOwnerRevision(p.getOwnerRevision()).build();
            if(GlobalQueueUnits.used(mode))row=row.toBuilder().setQueueUnitId(GlobalQueueUnits.soloId(row)).build();
            db.updateByPk(c, row);
            if(!row.getQueueUnitId().isEmpty())units.create(c,List.of(row),ByteString.EMPTY);
            db.upsert(c, firstSeen(c,intentKey,intent).toBuilder().setOwnerAccount(identity.getOwnerAccount()).setOwnerRevision(identity.getOwnerRevision()).setTicketRecord(row.toByteString()).setAdmissionCompleted(true).build());
            return row;
        });
    }
    public boolean cancel(long player, String ticket) {
        return cancel(player, ticket, "");
    }
    /** 与 Join 先争同一玩家行锁；即使 Join 尚未落票，撤销也留下不可过期的 SQL 墓碑。 */
    public boolean cancel(long player, String ticket, String request) {
        return cancel(null,player,ticket,request);
    }
    public boolean cancel(SessionContext session,String ticket,String request) {return cancel(session,session.getPlayerId(),ticket,request);}
    private boolean cancel(SessionContext session,long player,String ticket,String request) {
        if (player == 0) return false;
        if (!request.isEmpty()) intentKey(player,request);
        if (request.isEmpty() && (ticket == null || ticket.isEmpty())) throw new IllegalArgumentException("撤销需要原请求编号或票据");
        var seen=tx(c->db.findOneByPk(c,GlobalTicketRow.newBuilder().setPlayerId(player).build()).orElse(null));
        if(seen!=null&&!seen.getQueueUnitId().isEmpty()&&((!request.isEmpty()&&request.equals(seen.getRequestId()))||(ticket!=null&&!ticket.isEmpty()&&ticket.equals(seen.getTicket())))){
            if(session!=null&&(!seen.getOwnerAccount().equals(session.getAccount())||seen.getOwnerRevision()!=session.getOwnerRevision())){
                // 会话确为当前主人、点名过户前的旧归属整队原件：直接回成功，原件不动（会话自身失效仍由 actor 拒绝）
                return tx(c->{actor(c,session);return true;});
            }
            return cancelUnit(session,seen.getQueueUnitId());
        }
        return tx(c -> {
            String account;long revision;
            if(session!=null){actor(c,session);account=session.getAccount();revision=session.getOwnerRevision();}
            else {var p=originalProfile(c,player);owner(c,player,p.getOwnerAccount(),p.getOwnerRevision());account=p.getOwnerAccount();revision=p.getOwnerRevision();}
            var old = locked(c, player);
            if(ticket!=null&&!ticket.isEmpty()&&old.getTicket().equals(ticket)
                    &&(!old.getOwnerAccount().equals(account)||old.getOwnerRevision()!=revision)){
                return true;
            }
            String target = request.isEmpty() && old.getTicket().equals(ticket) ? old.getRequestId() : request;
            if (!target.isEmpty()) {
                var key = intentKey(player, target);
                var original=db.findOneByPk(c,key);
                if(original.isPresent()&&(!original.get().getOwnerAccount().equals(account)||original.get().getOwnerRevision()!=revision)){
                    // 当前主人点名前主人的 Join 意图：回成功且不改写前主人原件
                    return true;
                }
                db.upsert(c, firstSeen(c,key,original).toBuilder().setOwnerAccount(account).setOwnerRevision(revision).setCancelled(true).build());
            }
            if ((old.getState()!=1&&old.getState()!=0) || old.getState()==0&&old.getRequestId().isEmpty() || (!target.isEmpty() && !old.getRequestId().equals(target))
                    || (ticket != null && !ticket.isEmpty() && !old.getTicket().equals(ticket))) return false;
            db.updateByPk(c, old.toBuilder().setState(4).build()); return true;
        });
    }
    public boolean cancelUnit(SessionContext session,String id) {
        return session==null?cancelUnit(null,id,com.game.common.player.TeamQueueAuthority.END_MEMBER_NOT_READY,0)
                :cancelUnit(session,id,com.game.common.player.TeamQueueAuthority.END_CANCELED,session.getPlayerId());
    }
    /** 撤掉一整个排队单位。reason / culprit 记在单位行上，队伍侧据此推「整队退出匹配」并点名。 */
    boolean cancelUnit(SessionContext session,String id,int reason,long culprit) {
        var seen=tx(c->units.find(c,id,false));if(seen==null)return false;
        return tx(c->{
            if(session!=null){
                boolean currentMember=seen.getOriginalTicketsList().stream().anyMatch(t->t.getPlayerId()==session.getPlayerId()&&t.getOwnerAccount().equals(session.getAccount())&&t.getOwnerRevision()==session.getOwnerRevision());
                if(!currentMember){
                    boolean priorOwnerMember=seen.getOriginalTicketsList().stream().anyMatch(t->t.getPlayerId()==session.getPlayerId());
                    if(priorOwnerMember){
                        actor(c,session);
                        // 当前主人点名前主人的整队单位：回成功且不改写前主人原件
                        return true;
                    }
                    throw new SecurityException("撤队原角色不在原单位");
                }
            }
            if(seen.getState()==4){if(session!=null)actor(c,session);return true;}
            owners(c,seen.getOriginalTicketsList());
            if(!seen.getLaunchOriginal().isEmpty()){
                GlobalQueueUnits.lockTeams(c,List.of(seen));var launch=GlobalTeamLaunchAuthority.original(seen.getLaunchOriginal());
                GlobalTeamLaunchAuthority.lock(c,launch,seen.getLaunchOriginal(),seen.getOriginalTicketsList());
                if(com.game.common.player.TeamQueueAuthority.cancel(c,launch,seen.getLaunchOriginal().toByteArray(),3)!=com.game.common.player.TeamQueueAuthority.Result.CANCELLED)return false;
                // 锁住之后才看得准：并发成局失败已经关掉的单位带着它自己的原因，不改写。
                var closed=units.find(c,id,true);
                if(closed!=null&&closed.getBattleId()==0&&closed.getEndReason()==0)
                    db.updateByPk(c,closed.toBuilder().setEndReason(reason).setEndedBy(culprit).build());
                return true;
            }
            var unit=units.find(c,id,true);if(unit==null||unit.getState()!=1)return false;
            if(unit.getOriginalTicketsCount()!=1)throw new SQLException("无Team原件的单位不得含多人");
            var original=unit.getOriginalTickets(0);var row=locked(c,original.getPlayerId());
            // 原票已在别处终结或换成了新票：没有票可撤，只关这个单位，不碰新票
            if(row.getQueueUnitId().equals(id)&&row.getTicket().equals(original.getTicket())&&row.getState()==1){
                var key=intentKey(row.getPlayerId(),row.getRequestId());var receipt=db.findOneByPkForUpdate(c,key).orElseThrow();
                if(!receipt.getOwnerAccount().equals(row.getOwnerAccount())||receipt.getOwnerRevision()!=row.getOwnerRevision())throw new SecurityException("原单排撤销回执身份不同");
                db.updateByPk(c,receipt.toBuilder().setCancelled(true).build());db.updateByPk(c,row.toBuilder().setState(4).build());
            }
            units.closed(c,unit,now(c));return true;
        });
    }
    public boolean requestCancelled(long player, String request) {
        return tx(c->{var identity=originalProfile(c,player);owner(c,player,identity.getOwnerAccount(),identity.getOwnerRevision());
            return requestCancelled(c,player,identity.getOwnerAccount(),identity.getOwnerRevision(),request);});
    }
    public boolean requestCancelled(SessionContext session,String request){return tx(c->{actor(c,session);return requestCancelled(c,session.getPlayerId(),session.getAccount(),session.getOwnerRevision(),request);});}
    private boolean requestCancelled(Connection c,long player,String account,long revision,String request)throws Exception {
        if(request.isEmpty())return false;
        var row=db.findOneByPk(c,intentKey(player,request));if(row.isEmpty())return false;
        if(!row.get().getOwnerAccount().equals(account)||row.get().getOwnerRevision()!=revision)return true;
        return row.get().getCancelled();
    }
    public static UUID validateRequestId(String request){
        var id=UUID.fromString(request);
        if((id.getMostSignificantBits()==0&&id.getLeastSignificantBits()==0)||!id.toString().equals(request))throw new IllegalArgumentException("匹配请求编号无效");
        return id;
    }
    /** 已有的原件照用，没有就从键起一份、记下首次落库时刻。 */
    private static GlobalJoinIntentRow firstSeen(Connection c,GlobalJoinIntentRow key,Optional<GlobalJoinIntentRow> stored)throws SQLException {
        return stored.isPresent()?stored.get():key.toBuilder().setCreatedMs(now(c)).build();
    }
    private static GlobalJoinIntentRow intentKey(long player, String request) {
        var id=validateRequestId(request);
        return GlobalJoinIntentRow.newBuilder().setPlayerId(player).setRequestId(request)
                .setRequestHigh(id.getMostSignificantBits()).setRequestLow(id.getLeastSignificantBits()).build();
    }
    /** 预查最多看这么多张排队的票。每个副本每轮都要问，不封顶的话排队的人越多、副本越多越重。 */
    private static final int CENSUS_ROWS=10_000;
    /** 此刻有人排队的队列，没人的一页都不用读；排队的人多到没看完时为空，调用方照读每一段。 */
    Optional<Set<PlayModeCatalog.Pool>> occupiedPools(Deadline deadline){
        return tx(deadline,c->{
            Set<PlayModeCatalog.Pool> pools=new HashSet<>();long rows=0;
            try(var q=c.prepareStatement("SELECT mode,config_id,team_size,COUNT(*) FROM (SELECT mode,config_id,team_size FROM match_global_ticket WHERE state=1 LIMIT "+CENSUS_ROWS+") queued GROUP BY mode,config_id,team_size")){
                q.setQueryTimeout(1);
                try(var r=q.executeQuery()){while(r.next()){pools.add(new PlayModeCatalog.Pool(r.getInt(1),(int)r.getLong(2),r.getInt(3)));rows+=r.getLong(4);}}
            }
            return rows<CENSUS_ROWS?Optional.of(pools):Optional.empty();
        });
    }
    /**
     * 一段里排队的单位，按入队先后一页；散票各算一个单位。过期的也在里面，由调用方终止。只读不加锁，正确性只在 {@link #claim}。
     * @param after 上一页的最后一个；null = 从队首读
     */
    List<GlobalQueueUnitRow> slice(PoolSegmentPlanner.Segment segment,PoolSegmentPlanner.Window window,GlobalQueueUnitRow after,int limit,Deadline deadline){
        var pool=segment.pool();List<Object> args=new ArrayList<>(List.of(pool.mode(),Integer.toUnsignedLong(pool.configId()),pool.players()));
        var where=new StringBuilder();
        if(segment.region()!=0){where.append(" AND preferred_region=?");args.add(Integer.toUnsignedLong(segment.region()));}
        // 用入队时刻而不是玩家号取模：它在索引里，单位行上也有
        if(segment.role()==PoolSegmentPlanner.Role.SUB){where.append(" AND MOD(enqueued_ms,?)=?");args.add(segment.subPools());args.add(segment.sub());}
        if(window.afterMs()!=0){where.append(" AND enqueued_ms>?");args.add(window.afterMs());}
        if(window.untilMs()!=0){where.append(" AND enqueued_ms<=?");args.add(window.untilMs());}
        long from=after==null?0:after.getEnqueuedMs();args.add(from);args.add(from);
        if(GlobalQueueUnits.used(pool.mode())){
            args.add(after==null?"":after.getUnitId());args.add(limit);
            return tx(deadline,c->db.findAll(c,GlobalQueueUnitRow.class,"state=1 AND mode=? AND config_id=? AND target_size=?"+where
                    +" AND enqueued_ms>=? AND (enqueued_ms>? OR unit_id>?) ORDER BY enqueued_ms,unit_id LIMIT ?",args.toArray()));
        }
        args.add(PbMysql.uint64(after==null?0:after.getOriginalTickets(0).getPlayerId()));args.add(limit);
        return tx(deadline,c->db.findAll(c,GlobalTicketRow.class,"state=1 AND mode=? AND config_id=? AND team_size=? AND queue_unit_id=''"+where
                +" AND enqueued_ms>=? AND (enqueued_ms>? OR player_id>?) ORDER BY enqueued_ms,player_id LIMIT ?",args.toArray())).stream().map(GlobalQueueUnits::solo).toList();
    }
    /** 终止测速没有续上的散票，回真正终止了几张；正好被成局、撤销或续测抢先的不动。 */
    int expireTickets(List<GlobalTicketRow> tickets,Deadline deadline){
        return tx(deadline,c->{
            int expired=0;long stamp=now(c);
            try(var q=c.prepareStatement("UPDATE match_global_ticket SET state=4 WHERE player_id=? AND ticket=? AND state=1 AND queue_unit_id='' AND expires_ms<=?")){
                q.setQueryTimeout(1);
                for(var ticket:tickets.stream().sorted((a,b)->Long.compareUnsigned(a.getPlayerId(),b.getPlayerId())).toList()){
                    q.setObject(1,PbMysql.uint64(ticket.getPlayerId()));q.setString(2,ticket.getTicket());q.setLong(3,stamp);expired+=q.executeUpdate();
                }
            }
            return expired;
        });
    }
    /** 永远成不了局的单位整单关掉，队伍才解得了锁：测速没有续上的，或者有成员的票已经不在单位里的。回关掉了几个。 */
    int closeDeadUnits(Collection<String> unitIds,Deadline deadline){
        int closed=0;
        for(String id:unitIds){
            if(deadline.expired())break;
            if(tx(c->{var unit=units.find(c,id,false);return unit!=null&&unit.getState()==1&&(unit.getExpiresMs()<=now(c)||units.broken(c,unit));})&&cancelUnit(null,id))closed++;
        }
        return closed;
    }
    public List<GlobalTicketRow> readyCandidates(long afterMs,long afterPlayer) {
        return readyCandidates(afterMs,afterPlayer,com.game.common.workshard.WorkShard.SqlFilter.ALL);
    }
    /** 已建房票巡检按 player_id % 64 分片，分片条件置于 LIMIT 之前。 */
    public List<GlobalTicketRow> readyCandidates(long afterMs,long afterPlayer,com.game.common.workshard.WorkShard.SqlFilter shardFilter) {
        var filter=shardFilter==null?com.game.common.workshard.WorkShard.SqlFilter.ALL:shardFilter;
        if(filter.isNone())return List.of();
        return tx(c->db.findAllInShards(c,GlobalTicketRow.class,filter,"state=3 AND (enqueued_ms>? OR (enqueued_ms=? AND player_id>?)) ORDER BY enqueued_ms,player_id LIMIT 8",
                afterMs,afterMs,PbMysql.uint64(afterPlayer)));
    }
    /** 整组校验/占用与创建成局行同一事务；取消与另一个副本成局竞争同一玩家行锁。 */
    public GlobalFormationRow claim(List<GlobalTicketRow> expected, GlobalFormationRow formation, boolean direct) {
        return tx(c -> claim(c,expected,formation,direct));
    }
    private GlobalFormationRow claim(Connection c,List<GlobalTicketRow> expected, GlobalFormationRow formation, boolean direct)throws Exception {
            owners(c,expected);
            for(var target:expected){noWatching(c,target.getPlayerId());if(target.getZoneId()==0||target.getZoneId()!=GlobalQueueUnits.home(c,target.getPlayerId()))throw new SQLException("原匹配票home与已锁路由不同，禁止补当前区");}
            if(!direct)for(var target:expected)if(target.getTeamId()==0)com.game.common.player.MatchEntryAuthority.requireNoPendingLaunches(c,List.of(target.getPlayerId()),"",0,3);
            if(!direct)units.claim(c,expected,formation);
            List<GlobalTicketRow> sorted = expected.stream().sorted((a,b) -> Long.compareUnsigned(a.getPlayerId(),b.getPlayerId())).toList();
            Map<Long,GlobalTicketRow> locked = new HashMap<>();
            for (var target : sorted) locked.put(target.getPlayerId(), locked(c,target.getPlayerId()));
            long stamp = now(c);
            Map<Long, GlobalMember> preset = new HashMap<>();
            for (var member : formation.getMembersList()) preset.put(member.getPlayerId(), member);
            var members = GlobalFormationRow.newBuilder().mergeFrom(formation).clearMembers();
            for (var target : expected) {
                var row = locked.get(target.getPlayerId());
                if (direct) {
                    if (row.getState()!=4) throw new IllegalStateException("整组成员已有票据");
                    var p = db.findOneByPk(c, GlobalProfileRow.newBuilder().setPlayerId(target.getPlayerId()).build()).orElseThrow();
                    var profile=GlobalProbeProfile.parseFrom(p.getPayload());
                    if(!profile.getOwnerAccount().equals(target.getOwnerAccount())||profile.getOwnerRevision()!=target.getOwnerRevision()
                            ||!p.getPayload().equals(target.getProfile()))throw new SecurityException("直接开局原探测身份已被替换");
                    row = target.toBuilder().setTicket(target.getTicket().isEmpty()?UUID.randomUUID().toString():target.getTicket()).setState(1).setEnqueuedMs(stamp)
                            .setProfile(p.getPayload()).setExpiresMs(p.getExpiresMs()).build();
                } else if (row.getState() != 1 || !row.getTicket().equals(target.getTicket()) || row.getNotBeforeMs() > stamp
                        ||!row.getProfile().equals(target.getProfile())||!row.getOwnerAccount().equals(target.getOwnerAccount())||row.getOwnerRevision()!=target.getOwnerRevision())
                    throw new IllegalStateException("成局时票据已变更");
                if (row.getExpiresMs() <= stamp || !GlobalRegionPolicy.latencies(GlobalProbeProfile.parseFrom(row.getProfile()),stamp,config.hardLatencyMs()).containsKey(formation.getRegion()))
                    throw new IllegalStateException("成局时 RTT 已失效");
                db.updateByPk(c, row.toBuilder().setState(2).setFormationId(formation.getBattleId()).setSelectedRegion(formation.getRegion()).build());
                members.addMembers(preset.getOrDefault(row.getPlayerId(), GlobalMember.getDefaultInstance()).toBuilder()
                        .setPlayerId(row.getPlayerId()).setTicket(row.getTicket()));
            }
            if(!direct)requireStillMatched(expected,locked,formation,stamp);
            boolean rankedMode=ranked!=null&&formation.getMode()==com.game.proto.match.MatchMode.MATCH_MODE_PVP_TEAM_VALUE;
            var season=rankedMode?rankedContext(c,members,locked,stamp):null;
            if(rankedMode)members.setRankedContext(season.toByteString());
            // 期限 = 提交时刻 + 备战那一段 + 模板的战斗时长：长副本不能被固定的五分钟掐断
            long deadline=stamp+WORK_LEASE_MS+battleSeconds.applyAsInt(formation.getConfigId())*1000L;
            var result = members.setState(1).setCreatedMs(stamp).setDeadlineMs(deadline).setRetryMs(stamp).build();
            db.insert(c,result);
            // 停招要改全部闸条、等所有还没提交的成局，所以闸最后才锁，攥着它的时间最短
            if(rankedMode&&!ranked.track(c,result.getBattleId(),season.getSeasonId()))throw new IllegalStateException("the ranked season has stopped forming battles");
            return result;
    }
    /** 论剑的一局在提交点冻结赛季上下文，备战与建房照抄。禁招位与能否观摩按各人入队时的评分快照算，和撮合用的是同一份。 */
    private com.game.proto.RankedMatchContext rankedContext(Connection c,GlobalFormationRow.Builder formation,Map<Long,GlobalTicketRow> locked,long stamp)throws SQLException {
        List<Long> roster=new ArrayList<>();int[] teams=new int[formation.getMembersCount()];Map<Long,Long> ratings=new HashMap<>();
        for(var member:formation.getMembersList()){
            teams[roster.size()]=member.getTeamIndex();roster.add(member.getPlayerId());
            ratings.put(member.getPlayerId(),locked.get(member.getPlayerId()).getRatingCenti());
        }
        return ranked.buildRankedContext(c,roster,teams,ratings,stamp).orElseThrow(()->new IllegalStateException("the ranked season is not open"));
    }
    /** 排队凑出来的一局在提交点再核一遍：只认锁住的原票与数据库时钟，首选机房按此刻还有效的测速重算。 */
    private void requireStillMatched(List<GlobalTicketRow> expected,Map<Long,GlobalTicketRow> locked,GlobalFormationRow formation,long stamp)throws Exception {
        Map<String,List<MatchScope.Member>> matched=new LinkedHashMap<>();boolean local=true;long waited=Long.MAX_VALUE;var zones=mergedZones.get();
        for(var target:expected){
            var row=locked.get(target.getPlayerId());
            if(!GlobalRegionPolicy.sameLane(expected.getFirst(),row))throw new IllegalStateException("a ticket moved to another queue before the claim");
            matched.computeIfAbsent(row.getQueueUnitId().isEmpty()?Long.toUnsignedString(row.getPlayerId()):row.getQueueUnitId(),unit->new ArrayList<>())
                    .add(new MatchScope.Member(scope.node(zones.resolveFinalZone(row.getZoneId())),row.getEnqueuedMs()));
            local&=GlobalRegionPolicy.preferred(GlobalProbeProfile.parseFrom(row.getProfile()),stamp)==formation.getRegion();
            waited=Math.min(waited,stamp-row.getEnqueuedMs());
        }
        // 只有一个单位时没有陌生人：不用等跨机房，也不受范围约束
        if(matched.size()>1){
            if(!local&&waited<config.waitSeconds()*1000L)throw new IllegalStateException("a member has not waited long enough for a cross-region battle");
            if(scope.admit(List.copyOf(matched.values()),stamp)==null)throw new IllegalStateException("the members may not share a battle across zones yet");
        }
        // 对战两侧按队伍分复核，在单位提交里做
        if(!com.game.common.team.TeamPolicyContract.isSidedMode(formation.getMode())&&!GlobalRegionPolicy.spreadEligible(locked.values(),stamp,rating))
            throw new IllegalStateException("the rating spread exceeds the tolerance");
    }
    /** 瑞兽迎春等限时活动在持久准入提交点核对数据库权威时钟超出开放区间 [start, end) 时抛出。 */
    public static final class OutsideActivityWindowException extends RuntimeException {
        public OutsideActivityWindowException(String message) {
            super(message);
        }
        /** 事务外壳会再包一层，沿 cause 找回原因；没有返回 null。 */
        public static OutsideActivityWindowException in(Throwable failure) {
            for (int depth = 0; failure != null && depth < 16; depth++, failure = failure.getCause()) {
                if (failure instanceof OutsideActivityWindowException found) return found;
            }
            return null;
        }
    }

    private static void verifyFestivalBeastWindow(GlobalFormationRow formation, long stamp) throws Exception {
        if (formation == null || formation.getActivityContext().isEmpty()) {
            throw new IllegalArgumentException("瑞兽迎春活动上下文缺失");
        }
        var actx = com.game.proto.BattleActivityContext.parseFrom(formation.getActivityContext());
        if (actx.getKind() != com.game.proto.eBattleActivityKind.BATTLE_ACTIVITY_KIND_FESTIVAL_BEAST
                || !actx.hasFestivalBeast()) {
            throw new IllegalArgumentException("瑞兽迎春活动上下文非法");
        }
        var fb = actx.getFestivalBeast();
        if (fb.getEffectiveStartAtMs() == 0
                || Long.compareUnsigned(fb.getEffectiveEndAtMs(), fb.getEffectiveStartAtMs()) <= 0
                || Long.compareUnsigned(stamp, fb.getEffectiveStartAtMs()) < 0
                || Long.compareUnsigned(stamp, fb.getEffectiveEndAtMs()) >= 0) {
            throw new OutsideActivityWindowException("瑞兽迎春不在开放时间窗内");
        }
    }

    public GlobalDirectIntentRow direct(GlobalDirectIntentRow key) { return tx(c->{
        if(DirectIntentKinds.ownedBySession(key.getKind()))owner(c,key.getOwnerId(),key.getOwnerAccount(),key.getOwnerRevision());
        var row=db.findOneByPk(c,key).orElse(null);
        if(row!=null&&(!row.getOwnerAccount().equals(key.getOwnerAccount())||row.getOwnerRevision()!=key.getOwnerRevision()))throw new SecurityException("旧归属的开局意图不能重放");
        return row;
    }); }
    public GlobalDirectIntentRow prepareDirect(GlobalDirectIntentRow key,ByteString payload,List<GlobalTicketRow> members,GlobalFormationRow formation){return tx(c->prepareDirect(c,key,payload,members,formation));}
    private GlobalDirectIntentRow prepareDirect(Connection c,GlobalDirectIntentRow key,ByteString payload,List<GlobalTicketRow> members,GlobalFormationRow formation)throws Exception {
        owners(c,members);
        if(key.getKind()==DirectIntentKinds.GUILD_ACTIVITY)GlobalActivityLaunchAuthority.lock(c,payload,members);
        if(DirectIntentKinds.ownedBySession(key.getKind())&&members.stream().noneMatch(t->t.getPlayerId()==key.getOwnerId()&&t.getOwnerAccount().equals(key.getOwnerAccount())&&t.getOwnerRevision()==key.getOwnerRevision()))throw new SecurityException("直接准入原发起者不在名单");
        var prior=db.findOneByPkForUpdate(c,key);
        if(prior.isPresent()){
            var original=prior.get();if(!original.getPayload().equals(payload)||!original.getOwnerAccount().equals(key.getOwnerAccount())||original.getOwnerRevision()!=key.getOwnerRevision()||original.getCancelled())throw new SecurityException("原direct请求已变更或取消");
            if(original.getBattleId()!=0||original.getAdmissionPrepared()&&original.hasStartOriginal())return original;
            throw new SQLException("旧direct缺原始准入原件，不能补当前名单");
        }
        requireNewRoot();com.game.common.player.MatchEntryAuthority.requireFree(c,members.stream().map(GlobalTicketRow::getPlayerId).toList(),"",key.getKind()==DirectIntentKinds.GUILD_ACTIVITY?key.getRequestLow():0,3);
        List<GlobalTicketRow> pending=new ArrayList<>();long stamp=now(c);
        if(key.getKind()==DirectIntentKinds.FESTIVAL_BEAST)verifyFestivalBeastWindow(formation,stamp);
        for(var member:members.stream().sorted((a,b)->Long.compareUnsigned(a.getPlayerId(),b.getPlayerId())).toList())if(locked(c,member.getPlayerId()).getState()!=4)throw new SQLException("直接准入成员已有原票占用");
        for(var member:members){var profile=db.findOneByPk(c,GlobalProfileRow.newBuilder().setPlayerId(member.getPlayerId()).build()).orElseThrow();
            if(!profile.getPayload().equals(member.getProfile())||profile.getExpiresMs()<=stamp)throw new SQLException("直接准入原profile已变或过期");
            pending.add(member.toBuilder().setTicket(member.getTicket().isEmpty()?UUID.randomUUID().toString():member.getTicket()).clearRequestId().clearQueueUnitId().clearFormationId().clearSelectedRegion().setZoneId(GlobalQueueUnits.home(c,member.getPlayerId())).setState(0).setEnqueuedMs(stamp).build());
        }
        var roles=pending.stream().map(t->com.game.proto.ObserverExitOriginal.newBuilder().setPlayerId(t.getPlayerId()).setOwnerAccount(t.getOwnerAccount()).setOwnerRevision(t.getOwnerRevision()).build()).toList();
        var exits=com.game.common.player.ObserverExitAuthority.capture(c,roles,3);
        for(var row:pending)db.updateByPk(c,row);
        var original=key.toBuilder().setPayload(payload).setCreatedMs(stamp).setAdmissionPrepared(true).setStartOriginal(GlobalDirectStartOriginal.newBuilder().setFormation(formation).addAllTickets(pending))
            .addAllObserverExits(exits.stream().map(com.game.proto.ObserverExitOriginal::toByteString).toList()).build();db.insert(c,original);return original;
    }
    public GlobalFormationRow completeDirect(GlobalDirectIntentRow key){
        var seen=tx(c->db.findOneByPk(c,key).orElseThrow());
        if(!seen.hasStartOriginal()||!seen.getAdmissionPrepared())throw new IllegalStateException("直接准入缺永久原件");
        return tx(c->{var members=seen.getStartOriginal().getTicketsList();owners(c,members);for(var member:members)noWatching(c,member.getPlayerId());
            if(key.getKind()==DirectIntentKinds.GUILD_ACTIVITY&&!seen.getCancelled())GlobalActivityLaunchAuthority.lock(c,seen.getPayload(),members);
            GlobalChallengeRow invite=null;if(key.getKind()==DirectIntentKinds.CHALLENGE){invite=db.findOneByPkForUpdate(c,GlobalChallengeRow.newBuilder().setChallengeId(key.getRequestLow()).build()).orElseThrow();if(invite.getState()!=4&&invite.getState()!=2)throw new SQLException("原挑战决定并非接受待续");}
            var original=db.findOneByPkForUpdate(c,key).orElseThrow();
            if(!original.getStartOriginal().equals(seen.getStartOriginal())||!original.getPayload().equals(seen.getPayload()))throw new SQLException("原direct准入已被替换");
            if(original.getBattleId()!=0)return db.findOneByPk(c,GlobalFormationRow.newBuilder().setBattleId(original.getBattleId()).build()).orElseThrow();
            for(var bytes:original.getObserverExitsList())if(!com.game.common.player.ObserverExitAuthority.provedClosed(c,com.game.proto.ObserverExitOriginal.parseFrom(bytes),3))throw new SQLException("原direct退出观战仍无正证明");
            long stamp=now(c);boolean aborted=original.getCancelled()||members.stream().anyMatch(t->t.getExpiresMs()<=stamp);
            if(!aborted&&key.getKind()==DirectIntentKinds.FESTIVAL_BEAST){
                try{verifyFestivalBeastWindow(original.getStartOriginal().getFormation(),stamp);}
                catch(OutsideActivityWindowException ignored){aborted=true;}
            }
            for(var member:members){var p=db.findOneByPk(c,GlobalProfileRow.newBuilder().setPlayerId(member.getPlayerId()).build());if(p.isEmpty()||!p.get().getPayload().equals(member.getProfile())||p.get().getExpiresMs()<=stamp)aborted=true;}
            for(var member:members.stream().sorted((a,b)->Long.compareUnsigned(a.getPlayerId(),b.getPlayerId())).toList()){
                var actual=locked(c,member.getPlayerId());if(!actual.equals(member)||actual.getState()!=0)throw new SQLException("原direct pending票已变");db.updateByPk(c,actual.toBuilder().setState(4).build());
            }
            // 赛事的意图键就是「哪一场、第几局、哪次就绪」；对局已不是那次就绪（释放过、换了局次、已开打）就把这次意图按过期关掉
            var tournament=!aborted&&key.getKind()==DirectIntentKinds.TOURNAMENT&&tournaments!=null
                    ?tournaments.lockLaunch(c,key.getOwnerId(),key.getRequestLow(),key.getRequestHigh()):null;
            if(key.getKind()==DirectIntentKinds.TOURNAMENT&&tournaments!=null&&tournament==null)aborted=true;
            if(aborted){db.updateByPk(c,original.toBuilder().setCancelled(true).setAdmissionCompleted(true).build());if(invite!=null)db.updateByPk(c,invite.toBuilder().setState(3).build());return GlobalFormationRow.newBuilder().setState(5).build();}
            var result=claim(c,members,original.getStartOriginal().getFormation(),true);db.updateByPk(c,original.toBuilder().setBattleId(result.getBattleId()).setAdmissionCompleted(true).build());
            if(tournament!=null)tournaments.bindLaunch(c,tournament,result.getBattleId());
            if(invite!=null)db.updateByPk(c,invite.toBuilder().setState(2).setBattleId(result.getBattleId()).build());return result;
        });
    }
    /** 后台续跑的准入：整队开战由 team 沿自己的 launch 重放，其余类型都在这里。 */
    private static final String PENDING_DIRECT="admission_prepared=1 AND admission_completed=0 AND battle_id=0 AND kind>"+DirectIntentKinds.PLAYER_LAUNCH;
    public GlobalDirectIntentRow pendingDirectUpper(){return pendingDirectUpper(com.game.common.workshard.WorkShard.SqlFilter.ALL);}
    public GlobalDirectIntentRow pendingDirectUpper(com.game.common.workshard.WorkShard.SqlFilter shardFilter){
        var filter=shardFilter==null?com.game.common.workshard.WorkShard.SqlFilter.ALL:shardFilter;
        if(filter.isNone())return null;
        return tx(c->{var rows=db.findAllInShards(c,GlobalDirectIntentRow.class,filter,PENDING_DIRECT+" ORDER BY kind DESC,owner_id DESC,request_high DESC,request_low DESC LIMIT 1");return rows.isEmpty()?null:rows.getFirst();});
    }
    public List<GlobalDirectIntentRow> pendingDirects(int kind,long owner,long high,long low,GlobalDirectIntentRow upper){
        return pendingDirects(kind,owner,high,low,upper,com.game.common.workshard.WorkShard.SqlFilter.ALL);
    }
    public List<GlobalDirectIntentRow> pendingDirects(int kind,long owner,long high,long low,GlobalDirectIntentRow upper,com.game.common.workshard.WorkShard.SqlFilter shardFilter){
        var filter=shardFilter==null?com.game.common.workshard.WorkShard.SqlFilter.ALL:shardFilter;
        if(filter.isNone())return List.of();
        return tx(c->db.findAllInShards(c,GlobalDirectIntentRow.class,filter,
        PENDING_DIRECT+" AND (kind>? OR (kind=? AND (owner_id>? OR (owner_id=? AND (request_high>? OR (request_high=? AND request_low>?)))))) AND (kind<? OR (kind=? AND (owner_id<? OR (owner_id=? AND (request_high<? OR (request_high=? AND request_low<=?)))))) ORDER BY kind,owner_id,request_high,request_low LIMIT 8",
        kind,kind,PbMysql.uint64(owner),PbMysql.uint64(owner),PbMysql.uint64(high),PbMysql.uint64(high),PbMysql.uint64(low),upper.getKind(),upper.getKind(),PbMysql.uint64(upper.getOwnerId()),PbMysql.uint64(upper.getOwnerId()),PbMysql.uint64(upper.getRequestHigh()),PbMysql.uint64(upper.getRequestHigh()),PbMysql.uint64(upper.getRequestLow())));
    }
    /** 新意图仅此处捕获目标归属；旧邀请/接受绝不再用当前归属补原件。 */
    private SessionContext newTarget(Connection c,long player)throws SQLException {
        try(var q=c.prepareStatement("SELECT account,owner_revision,trade_listing_id FROM player WHERE player_id=? FOR UPDATE")) {
            q.setQueryTimeout(3);q.setObject(1,PbMysql.uint64(player));
            try(var row=q.executeQuery()) {
                if(!row.next()||!"0".equals(row.getString(3)))throw new SecurityException("切磋目标不存在或已经冻结");
                long revision=Long.parseUnsignedLong(row.getString(2));String account=row.getString(1);
                if(revision<=0||account==null||account.isEmpty())throw new SecurityException("目标归属原件缺失或超出Java修订范围");
                return SessionContext.newBuilder().setPlayerId(player).setAccount(account).setOwnerRevision(revision).build();
            }
        }
    }
    public GlobalChallengeRow invite(SessionContext session,long challenge,long target,int configId,long ttl) {
        return invite(session,challenge,target,configId,ttl,ByteString.EMPTY);
    }
    public GlobalChallengeRow invite(SessionContext session,long challenge,long target,int configId,long ttl,ByteString customRulesPayload) {
        if(challenge==0||target==0||target==session.getPlayerId()||ttl<=0)throw new IllegalArgumentException("切磋邀请参数无效");
        ByteString rulesPayload=customRulesPayload==null?ByteString.EMPTY:customRulesPayload;
        return tx(c->{
            SessionContext recipient;
            com.game.common.player.PlayerRouteAuthority.lock(c,List.of(target,session.getPlayerId()),3);
            if(Long.compareUnsigned(target,session.getPlayerId())<0){recipient=newTarget(c,target);actor(c,session);}
            else {actor(c,session);recipient=newTarget(c,target);}
            long stamp=now(c);
            var pending=db.findAll(c,GlobalChallengeRow.class,"target_id=? AND state NOT IN (2,3) AND (state<>1 OR expires_ms>?) ORDER BY expires_ms,challenge_id LIMIT 1 FOR UPDATE",PbMysql.uint64(target),stamp);
            if(!pending.isEmpty()) {
                var previous=pending.getFirst();
                if(previous.getState()!=1)throw new IllegalStateException("目标邀请状态未知");
                if(previous.getChallengerId()!=session.getPlayerId()||previous.getConfigId()!=configId
                        ||!previous.getChallengerAccount().equals(session.getAccount())||previous.getChallengerRevision()!=session.getOwnerRevision()
                        ||!previous.getTargetAccount().equals(recipient.getAccount())||previous.getTargetRevision()!=recipient.getOwnerRevision()
                        ||!previous.getCustomRulesPayload().equals(rulesPayload))
                    return null;
                return previous;
            }
            requireNewRoot();var row=GlobalChallengeRow.newBuilder().setChallengeId(challenge).setChallengerId(session.getPlayerId()).setTargetId(target).setConfigId(configId)
                    .setChallengerAccount(session.getAccount()).setChallengerRevision(session.getOwnerRevision())
                    .setTargetAccount(recipient.getAccount()).setTargetRevision(recipient.getOwnerRevision()).setCreatedMs(stamp).setExpiresMs(Math.addExact(stamp,ttl)).setState(1)
                    .setCustomRulesPayload(rulesPayload).build();
            db.insert(c,row);return row;
        });
    }
    /**
     * 切磋应答确定作不出决定（事务已回滚）：{@link #notTarget()} = 应答者不是被挑战者；其余 = 邀请不存在、已过期、已作过别的决定，或双方归属已变
     * （同基线 {@code ErrChallengeExpired} / {@code ErrDirectConflict} / {@code ErrOriginalPlayer}，客户端一律看到「已过期」）。
     */
    public static final class ChallengeRefusedException extends IllegalStateException {
        private final boolean notTarget;
        ChallengeRefusedException(boolean notTarget,String message){super(message);this.notTarget=notTarget;}
        public boolean notTarget(){return notTarget;}
        /** 事务外壳会再包一层，沿 cause 找回原因；归属核对失败抛的是 SecurityException，也算。没有返回 null。 */
        public static ChallengeRefusedException in(Throwable failure){
            for(int depth=0;failure!=null&&depth<16;depth++,failure=failure.getCause()){
                if(failure instanceof ChallengeRefusedException found)return found;
                if(failure instanceof SecurityException)return new ChallengeRefusedException(false,failure.getMessage());
            }
            return null;
        }
    }
    private GlobalChallengeRow invitation(Connection c,SessionContext session,long challenge)throws Exception {
        var key=GlobalChallengeRow.newBuilder().setChallengeId(challenge).build();
        var seen=db.findOneByPk(c,key).orElseThrow(()->new ChallengeRefusedException(false,"challenge invite does not exist"));
        if(seen.getTargetId()!=session.getPlayerId())throw new ChallengeRefusedException(true,"challenge invite belongs to another player");
        if(!seen.getTargetAccount().equals(session.getAccount())||seen.getTargetRevision()!=session.getOwnerRevision())
            throw new SecurityException("原切磋目标身份已失效");
        owners(c,List.of(GlobalTicketRow.newBuilder().setPlayerId(seen.getChallengerId()).setOwnerAccount(seen.getChallengerAccount()).setOwnerRevision(seen.getChallengerRevision()).build(),
                GlobalTicketRow.newBuilder().setPlayerId(seen.getTargetId()).setOwnerAccount(seen.getTargetAccount()).setOwnerRevision(seen.getTargetRevision()).build()));
        var actual=db.findOneByPkForUpdate(c,key).orElseThrow();
        if(!seen.toBuilder().clearState().clearResponsePayload().clearBattleId().build().equals(actual.toBuilder().clearState().clearResponsePayload().clearBattleId().build()))
            throw new IllegalStateException("切磋原件被替换");
        if(actual.getState()==1&&actual.getExpiresMs()<=now(c))throw new ChallengeRefusedException(false,"challenge invite expired");
        return actual;
    }
    public GlobalChallengeRow invitation(SessionContext session,long challenge){return tx(c->invitation(c,session,challenge));}
    public GlobalChallengeRow decideChallenge(SessionContext session,long challenge,ByteString response,boolean accept,List<GlobalTicketRow> members,GlobalFormationRow formation) {
        return decideChallenge(session,challenge,response,accept,members,formation,Deadline.after(3000));
    }
    /** @param deadline 请求截止，过了就不开事务、不提交（同 {@link #teamReplay(GlobalDirectIntentRow, ByteString, ByteString, Deadline)}） */
    public GlobalChallengeRow decideChallenge(SessionContext session,long challenge,ByteString response,boolean accept,List<GlobalTicketRow> members,GlobalFormationRow formation,Deadline deadline) {
        if(response.isEmpty())throw new IllegalArgumentException("切磋决定原件为空");
        try {
            var request=com.game.proto.match.RespondChallengeRequest.parseFrom(response);
            if(request.getChallengeId()!=challenge||request.getPlayerId()!=session.getPlayerId()||request.getAccept()!=accept)
                throw new IllegalArgumentException("切磋决定正文与原身份参数不同");
        }catch(com.google.protobuf.InvalidProtocolBufferException invalid){throw new IllegalArgumentException("切磋决定正文损坏",invalid);}
        return tx(deadline,c->{
            var original=invitation(c,session,challenge);
            if(original.getState()!=1) {
                if((original.getState()!=2&&original.getState()!=3&&original.getState()!=4)||!original.getResponsePayload().equals(response))throw new ChallengeRefusedException(false,"challenge invite already decided otherwise");
                return original;
            }
            var key=GlobalDirectIntentRow.newBuilder().setKind(DirectIntentKinds.CHALLENGE).setOwnerId(original.getTargetId()).setRequestLow(challenge)
                    .setOwnerAccount(original.getTargetAccount()).setOwnerRevision(original.getTargetRevision()).build();
            GlobalChallengeRow result;
            if(accept) {
                if(members.size()!=2||formation==null||formation.getConfigId()!=original.getConfigId()
                        ||members.get(0).getPlayerId()!=original.getChallengerId()||members.get(1).getPlayerId()!=original.getTargetId()
                        ||!members.get(0).getOwnerAccount().equals(original.getChallengerAccount())||members.get(0).getOwnerRevision()!=original.getChallengerRevision()
                        ||!members.get(1).getOwnerAccount().equals(original.getTargetAccount())||members.get(1).getOwnerRevision()!=original.getTargetRevision())
                    throw new SecurityException("切磋名单与邀请原归属不同");
                prepareDirect(c,key,response,members,formation);
                result=original.toBuilder().setState(4).setResponsePayload(response).build();
            } else {
                db.insert(c,key.toBuilder().setPayload(response).build());
                result=original.toBuilder().setState(3).setResponsePayload(response).build();
            }
            db.updateByPk(c,result);return result;
        });
    }
    /** 只有真库用例直接用：{@link #reserveTeam} 里成局的那一段，省掉整队原件。 */
    GlobalFormationRow reserveDirect(GlobalDirectIntentRow key,ByteString payload,List<GlobalTicketRow> members,GlobalFormationRow formation) {
        if(!DirectIntentKinds.valid(key.getKind())||key.getOwnerId()==0||(key.getRequestHigh()==0&&key.getRequestLow()==0)||payload.isEmpty()||members.isEmpty()||members.size()>10)throw new IllegalArgumentException("直接开局原意图无效");
        return tx(c->reserveDirect(c,key,payload,members,formation));
    }
    /** 独立 3 s 预算，目前只有测试在用；请求路径（整队开战）一律用带截止的重载，否则调用方放弃之后仍会提交。 */
    public GlobalFormationRow teamReplay(GlobalDirectIntentRow key,ByteString payload,ByteString launch) {return teamReplay(key,payload,launch,Deadline.after(3000));}
    /** @param deadline 请求截止（整队开战：team 那一跳带来的剩余预算），过了就不开事务、不提交（mmorpg client-request-ordering.md §6.1） */
    public GlobalFormationRow teamReplay(GlobalDirectIntentRow key,ByteString payload,ByteString launch,Deadline deadline) {
        return tx(deadline,c->{
            owner(c,key.getOwnerId(),key.getOwnerAccount(),key.getOwnerRevision());
            var originalLaunch=GlobalTeamLaunchAuthority.original(launch);GlobalTeamLaunchAuthority.bind(key,originalLaunch,payload);
            var queued=units.find(c,GlobalQueueUnits.teamId(originalLaunch),false);
            if(queued!=null){
                if(!queued.getLaunchOriginal().equals(launch)||!originalLaunch.getRequest().toByteString().equals(payload))throw new SecurityException("原整队单位载荷不同");
                return queued.getBattleId()==0?GlobalFormationRow.newBuilder().setState(queued.getState()==4?5:2).build():db.findOneByPk(c,GlobalFormationRow.newBuilder().setBattleId(queued.getBattleId()).build()).orElseThrow();
            }
            var prior=db.findOneByPk(c,key);if(prior.isEmpty())return null;
            if(!prior.get().getOwnerAccount().equals(key.getOwnerAccount())||prior.get().getOwnerRevision()!=key.getOwnerRevision()||!prior.get().getPayload().equals(payload))
                throw new SecurityException("原整队意图已改变");
            var original=GlobalTeamLaunchAuthority.original(launch);
            try(var q=c.prepareStatement("SELECT original_proto FROM team_launch WHERE request_id=?")) {
                q.setQueryTimeout(3);q.setString(1,original.getRequest().getRequestId());
                try(var row=q.executeQuery()){if(!row.next()||!launch.equals(ByteString.copyFrom(row.getBytes(1))))throw new SecurityException("整队重放原件与SQL不同");}
            }
            if(prior.get().getBattleId()==0){if(prior.get().getAdmissionPrepared()&&prior.get().hasStartOriginal()&&prior.get().getStartOriginal().getTeamLaunchOriginal().equals(launch))return null;throw new SQLException("原Team意图未完成且缺首次准入原件");}
            return db.findOneByPk(c,GlobalFormationRow.newBuilder().setBattleId(prior.get().getBattleId()).build()).orElseThrow();
        });
    }
    /** 独立 3 s 预算，目前只有测试在用；请求路径（整队开战）一律用带截止的重载，否则调用方放弃之后仍会提交。 */
    public GlobalDirectIntentRow prepareTeam(GlobalDirectIntentRow key,ByteString raw,List<GlobalTicketRow> members,GlobalFormationRow formation){return prepareTeam(key,raw,members,formation,Deadline.after(3000));}
    /** @param deadline 请求截止，过了就不开事务、不提交（同 {@link #teamReplay(GlobalDirectIntentRow, ByteString, ByteString, Deadline)}） */
    public GlobalDirectIntentRow prepareTeam(GlobalDirectIntentRow key,ByteString raw,List<GlobalTicketRow> members,GlobalFormationRow formation,Deadline deadline){
        var launch=GlobalTeamLaunchAuthority.original(raw);GlobalTeamLaunchAuthority.bind(key,launch,launch.getRequest().toByteString());return tx(deadline,c->{owners(c,members);
            if(GlobalTeamLaunchAuthority.lock(c,launch,raw,members)>=4)throw new SQLException("终局Team不能首次准备准入");
            var prior=db.findOneByPkForUpdate(c,key);
            if(prior.isPresent()){
                var original=prior.get();if(!original.getOwnerAccount().equals(key.getOwnerAccount())||original.getOwnerRevision()!=key.getOwnerRevision()||!original.getPayload().equals(launch.getRequest().toByteString())||!original.hasStartOriginal()||!original.getStartOriginal().getTeamLaunchOriginal().equals(raw))throw new SQLException("Team首次准入原件不同或缺失");return original;
            }
            requireNewRoot();for(var member:members){if(locked(c,member.getPlayerId()).getState()!=4)throw new SQLException("Team首次准入角色已有票");var profile=db.findOneByPk(c,GlobalProfileRow.newBuilder().setPlayerId(member.getPlayerId()).build()).orElseThrow();if(!profile.getPayload().equals(member.getProfile())||profile.getExpiresMs()<=now(c))throw new SQLException("Team首次准入网络原件已变");}
            var original=key.toBuilder().setPayload(launch.getRequest().toByteString()).setAdmissionPrepared(true).setStartOriginal(GlobalDirectStartOriginal.newBuilder().setTeamLaunchOriginal(raw).setFormation(formation).addAllTickets(members)).build();db.insert(c,original);return original;
        });
    }
    /** 退出原证明齐后才可安全终结失效Team；部分队伍沿共用永久unit取消，满队沿固定F5零建房原件。 */
    public boolean closeObsoleteTeam(GlobalDirectIntentRow prepared,Deadline deadline){return tx(deadline,c->{
        var start=prepared.getStartOriginal();var launch=GlobalTeamLaunchAuthority.original(start.getTeamLaunchOriginal());var members=start.getTicketsList();owners(c,members);
        if(GlobalTeamLaunchAuthority.lock(c,launch,start.getTeamLaunchOriginal(),members)>=4)return true;
        var original=db.findOneByPkForUpdate(c,prepared).orElseThrow();if(!original.getStartOriginal().equals(start))throw new SQLException("Team准入原件已经替换");if(original.getBattleId()!=0||original.getAdmissionCompleted())return false;
        for(var exit:launch.getObserverExitsList())if(!com.game.common.player.ObserverExitAuthority.provedClosed(c,exit,3))throw new SQLException("Team退出正证明仍未齐");
        long stamp=now(c);boolean obsolete=original.getCancelled();
        for(var member:members){var profile=db.findOneByPk(c,GlobalProfileRow.newBuilder().setPlayerId(member.getPlayerId()).build());var receipt=db.findOneByPk(c,intentKey(member.getPlayerId(),launch.getRequest().getRequestId()));
            if(member.getExpiresMs()<=stamp||profile.isEmpty()||profile.get().getExpiresMs()<=stamp||!profile.get().getPayload().equals(member.getProfile())||receipt.isPresent()&&receipt.get().getCancelled())obsolete=true;
        }
        if(!obsolete)return false;
        if(com.game.common.player.TeamQueueAuthority.queues(launch)){
            if(com.game.common.player.TeamQueueAuthority.cancel(c,launch,start.getTeamLaunchOriginal().toByteArray(),3)!=com.game.common.player.TeamQueueAuthority.Result.CANCELLED)throw new SQLException("Team失效原unit仍不能证明安全取消");
        }else{
            var f=start.getFormation();if(f.getBattleId()==0||!f.getCreateRequest().isEmpty())throw new SQLException("失效满队缺少零建房的固定原件");
            var terminal=f.toBuilder().setState(5).setCreatedMs(stamp).setRetryMs(stamp).build();db.insert(c,terminal);
            db.updateByPk(c,original.toBuilder().setBattleId(f.getBattleId()).setCancelled(true).setAdmissionCompleted(true).build());
            try(var q=c.prepareStatement("UPDATE team_launch SET state=5,battle_id=?,updated_ms=? WHERE request_id=? AND original_proto=?")){q.setQueryTimeout(3);q.setObject(1,PbMysql.uint64(f.getBattleId()));q.setLong(2,stamp);q.setString(3,launch.getRequest().getRequestId());q.setBytes(4,start.getTeamLaunchOriginal().toByteArray());if(q.executeUpdate()!=1)throw new SQLException("失效Team原launch不同");}
        }return true;
    });}
    /** 独立 3 s 预算，目前只有测试在用；请求路径（整队开战）一律用带截止的重载，否则调用方放弃之后仍会提交。 */
    public GlobalFormationRow reserveTeam(GlobalDirectIntentRow key,ByteString payload,ByteString launch,List<GlobalTicketRow> members,GlobalFormationRow formation) {
        return reserveTeam(key,payload,launch,members,formation,Deadline.after(3000));
    }
    /** @param deadline 请求截止，过了就不开事务、不提交（同 {@link #teamReplay(GlobalDirectIntentRow, ByteString, ByteString, Deadline)}） */
    public GlobalFormationRow reserveTeam(GlobalDirectIntentRow key,ByteString payload,ByteString launch,List<GlobalTicketRow> members,GlobalFormationRow formation,Deadline deadline) {
        var original=GlobalTeamLaunchAuthority.original(launch);
        GlobalTeamLaunchAuthority.bind(key,original,payload);
        return tx(deadline,c->{owners(c,members);int state=GlobalTeamLaunchAuthority.lock(c,original,launch,members);
            if(state>=4&&db.findOneByPk(c,key).isEmpty())throw new IllegalStateException("已终局整队launch不能创建新Match意图");
            for(var exit:original.getObserverExitsList())if(!com.game.common.player.ObserverExitAuthority.provedClosed(c,exit,3))throw new SQLException("整队直开缺少永久退出正证明");
            return reserveDirect(c,key,payload,members,formation);});
    }
    public void validateTeamLaunch(ByteString launch,List<GlobalTicketRow> members){
        var original=GlobalTeamLaunchAuthority.original(launch);tx(c->{owners(c,members);if(GlobalTeamLaunchAuthority.lock(c,original,launch,members)>=4)throw new SQLException("整队原launch已终局");return null;});
    }
    /** 独立 3 s 预算，目前只有测试在用；请求路径（整队开战）一律用带截止的重载，否则调用方放弃之后仍会提交。 */
    public GlobalFormationRow enqueueTeam(GlobalDirectIntentRow key,ByteString launch,List<GlobalTicketRow> members) {return enqueueTeam(key,launch,members,Deadline.after(3000));}
    /** @param deadline 请求截止，过了就不开事务、不提交（同 {@link #teamReplay(GlobalDirectIntentRow, ByteString, ByteString, Deadline)}） */
    public GlobalFormationRow enqueueTeam(GlobalDirectIntentRow key,ByteString launch,List<GlobalTicketRow> members,Deadline deadline) {
        var original=GlobalTeamLaunchAuthority.original(launch);GlobalTeamLaunchAuthority.bind(key,original,original.getRequest().toByteString());int target=com.game.common.player.TeamQueueAuthority.poolPlayers(original);
        if(!com.game.common.player.TeamQueueAuthority.queues(original)||original.getRequest().getTargetTeamSize()>com.game.common.team.TeamPolicyContract.CAPACITY)throw new IllegalArgumentException("整队补位目标无效");
        return tx(deadline,c->{
            owners(c,members);for(var member:members)noWatching(c,member.getPlayerId());
            if(GlobalTeamLaunchAuthority.lock(c,original,launch,members)>=4)throw new IllegalStateException("终局launch不得重新排队");
            String unitId=GlobalQueueUnits.teamId(original);var prior=units.find(c,unitId,false);
            if(prior!=null){if(!prior.getLaunchOriginal().equals(launch))throw new SecurityException("整队单位原件不同");return GlobalFormationRow.newBuilder().setBattleId(prior.getBattleId()).setState(prior.getState()==4?5:prior.getState()==3?4:2).build();}
            requireNewRoot();db.insertIgnore(c,key.toBuilder().setPayload(original.getRequest().toByteString()).build());
            var intent=db.findOneByPkForUpdate(c,key).orElseThrow();
            if(intent.getCancelled()||intent.getBattleId()!=0||!intent.getPayload().equals(original.getRequest().toByteString())||!intent.getOwnerAccount().equals(key.getOwnerAccount())||intent.getOwnerRevision()!=key.getOwnerRevision())throw new SecurityException("整队补位原意图已决定或归属不同");
            for(var member:members){var receipt=db.findOneByPk(c,intentKey(member.getPlayerId(),original.getRequest().getRequestId()));
                if(receipt.isPresent()){
                    if(!receipt.get().getOwnerAccount().equals(member.getOwnerAccount())||receipt.get().getOwnerRevision()!=member.getOwnerRevision())throw new SecurityException("整队原Join回执属于不同归属");
                    if(receipt.get().getCancelled()){
                        if(com.game.common.player.TeamQueueAuthority.cancel(c,original,launch.toByteArray(),3)!=com.game.common.player.TeamQueueAuthority.Result.CANCELLED)throw new SQLException("整队原取消尚无安全证明");
                        return GlobalFormationRow.newBuilder().setState(5).build();
                    }
                    throw new SQLException("同UUID已有其他不可覆盖的Join原回执");
                }
            }
            for(var bytes:original.getObserverExitsList())if(!com.game.common.player.ObserverExitAuthority.provedClosed(c,bytes,3))throw new SQLException("整队原退出证明未齐");
            long stamp=now(c);List<GlobalTicketRow> rows=new ArrayList<>();
            for(var member:members){
                var old=locked(c,member.getPlayerId());if(old.getState()!=4)throw new IllegalStateException("整队补位成员已有票据");
                var profile=db.findOneByPk(c,GlobalProfileRow.newBuilder().setPlayerId(member.getPlayerId()).build()).orElseThrow();
                if(profile.getExpiresMs()<=stamp||!profile.getPayload().equals(member.getProfile()))throw new IllegalStateException("整队补位探测原件已变");
                var row=member.toBuilder().setState(1).setTeamSize(target).setRequestId(original.getRequest().getRequestId()).setEnqueuedMs(stamp).setNotBeforeMs(stamp)
                    .setZoneId(original.getZonesOrThrow(member.getPlayerId())).setQueueUnitId(unitId).build();
                db.updateByPk(c,row);rows.add(row);
                // 整队成员的回执落库时人已经在排，没有后续步骤
                db.insert(c,intentKey(row.getPlayerId(),row.getRequestId()).toBuilder().setOwnerAccount(row.getOwnerAccount()).setOwnerRevision(row.getOwnerRevision()).setTicketRecord(row.toByteString()).setCreatedMs(stamp).setAdmissionCompleted(true).build());
            }
            units.create(c,rows,launch);
            db.updateByPk(c,intent.toBuilder().setAdmissionCompleted(true).build());
            try(var q=c.prepareStatement("UPDATE team_launch SET state=2,battle_id=0,updated_ms=? WHERE request_id=? AND original_proto=?")){q.setQueryTimeout(3);q.setLong(1,stamp);q.setString(2,original.getRequest().getRequestId());q.setBytes(3,launch.toByteArray());if(q.executeUpdate()!=1)throw new SQLException("整队排队原launch已改变");}
            return GlobalFormationRow.newBuilder().setState(2).build();
        });
    }
    public com.game.proto.team.TeamMatchIntent teamIntent(GlobalDirectIntentRow key,ByteString payload){
        String requestId=new UUID(key.getRequestHigh(),key.getRequestLow()).toString();
        return tx(c->{owner(c,key.getOwnerId(),key.getOwnerAccount(),key.getOwnerRevision());
            var direct=db.findOneByPk(c,key);
            if(direct.isEmpty()){
                var join=db.findOneByPk(c,intentKey(key.getOwnerId(),requestId));
                if(join.isPresent()){
                    if(!join.get().getOwnerAccount().equals(key.getOwnerAccount())||join.get().getOwnerRevision()!=key.getOwnerRevision()){
                        return com.game.proto.team.TeamMatchIntent.newBuilder().setRequestId(requestId).setState(6).build();
                    }
                    if(join.get().getCancelled()){
                        return com.game.proto.team.TeamMatchIntent.newBuilder().setRequestId(requestId).setState(5).build();
                    }
                }
                return null;
            }
            if(!direct.get().getOwnerAccount().equals(key.getOwnerAccount())||direct.get().getOwnerRevision()!=key.getOwnerRevision()){
                // 现主人查到过户前原件：返回 state=6 供客户端释放本机意图，禁止现主人沿此请求重开
                return com.game.proto.team.TeamMatchIntent.newBuilder().setRequestId(requestId).setState(6).build();
            }
            if(!payload.isEmpty()&&!payload.equals(direct.get().getPayload()))throw new IllegalArgumentException("整队查询原意图参数不同");
            if(direct.get().getBattleId()!=0)return null;
            var request=com.game.proto.team.StartTeamMatchRequest.parseFrom(direct.get().getPayload());
            var unit=units.find(c,"t:"+Long.toUnsignedString(request.getExpectedTeamId())+":"+request.getRequestId(),false);
            if(unit==null){
                if(direct.get().getCancelled())return com.game.proto.team.TeamMatchIntent.newBuilder().setRequestId(request.getRequestId()).setState(5).build();
                if(direct.get().getAdmissionPrepared())return com.game.proto.team.TeamMatchIntent.newBuilder().setRequestId(request.getRequestId()).setState(1).build();
                return null;
            }
            return com.game.proto.team.TeamMatchIntent.newBuilder().setRequestId(request.getRequestId()).setBattleId(unit.getBattleId()).setState(unit.getState()==1?2:unit.getState()==2?3:unit.getState()==3?4:5).build();});
    }
    private GlobalFormationRow reserveDirect(Connection c,GlobalDirectIntentRow key,ByteString payload,List<GlobalTicketRow> members,GlobalFormationRow formation)throws Exception {
            if(DirectIntentKinds.ownedBySession(key.getKind())&&members.stream().noneMatch(t->t.getPlayerId()==key.getOwnerId()&&t.getOwnerAccount().equals(key.getOwnerAccount())&&t.getOwnerRevision()==key.getOwnerRevision()))
                throw new SecurityException("开局发起原身份不在名单内");
            owners(c,members);
            if(DirectIntentKinds.ownedBySession(key.getKind()))owner(c,key.getOwnerId(),key.getOwnerAccount(),key.getOwnerRevision());
            db.insertIgnore(c,key.toBuilder().setPayload(payload).build());
            var original=db.findOneByPkForUpdate(c,key).orElseThrow();
            if(!original.getPayload().equals(payload))throw new IllegalArgumentException("相同业务意图内容不同");
            if(!original.getOwnerAccount().equals(key.getOwnerAccount())||original.getOwnerRevision()!=key.getOwnerRevision())throw new SecurityException("旧归属开局原意图不能重放");
            if(original.getCancelled())throw new IllegalArgumentException("活动原请求已持久撤销");
            if(original.getBattleId()!=0)return db.findOneByPk(c,GlobalFormationRow.newBuilder().setBattleId(original.getBattleId()).build()).orElseThrow();
            var result=claim(c,members,formation,true);
            db.updateByPk(c,original.toBuilder().setBattleId(result.getBattleId()).setAdmissionCompleted(true).build());return result;
    }
    /** 与reserveDirect争原PK；先取消留下完整原payload墓碑，已成局只能返回固定battle，不取消战斗。 */
    public GlobalDirectIntentRow cancelActivity(GlobalDirectIntentRow key,ByteString payload) {
        if(key.getKind()!=DirectIntentKinds.GUILD_ACTIVITY||key.getOwnerId()==0||(key.getRequestHigh()==0&&key.getRequestLow()==0)||payload.isEmpty())
            throw new IllegalArgumentException("活动取消原件无效");
        return tx(c->{
            db.insertIgnore(c,key.toBuilder().setPayload(payload).build());
            var original=db.findOneByPkForUpdate(c,key).orElseThrow();
            if(!original.getPayload().equals(payload))throw new IllegalArgumentException("活动取消原请求内容不同");
            if(original.getBattleId()!=0) {
                if(original.getCancelled())throw new IllegalStateException("已成局活动存在矛盾的取消墓碑");
                return original;
            }
            var tombstone=original.toBuilder().setCancelled(true).build();db.updateByPk(c,tombstone);return tombstone;
        });
    }
    public static GlobalDirectIntentRow directUuidKey(int kind,long owner,String request) {
        var id=validateRequestId(request);
        return GlobalDirectIntentRow.newBuilder().setKind(kind).setOwnerId(owner).setRequestHigh(id.getMostSignificantBits()).setRequestLow(id.getLeastSignificantBits()).build();
    }
    public GlobalFormationRow formation(long battle) {
        return tx(c -> db.findOneByPk(c, GlobalFormationRow.newBuilder().setBattleId(battle).build()).orElse(null));
    }
    public List<GlobalFormationRow> pending() {
        return pending(com.game.common.workshard.WorkShard.SqlFilter.ALL);
    }
    /** 成局推进按 battle_id % 64 分片，分片条件置于 LIMIT 之前。 */
    public List<GlobalFormationRow> pending(com.game.common.workshard.WorkShard.SqlFilter shardFilter) {
        var filter=shardFilter==null?com.game.common.workshard.WorkShard.SqlFilter.ALL:shardFilter;
        if(filter.isNone())return List.of();
        // 有建房原件又过了截止的局归到期恢复裁决：再给它发租约只会把取证排期一直往后推
        return tx(c -> {long stamp=now(c);return db.findAllInShards(c,GlobalFormationRow.class,filter,"state IN (1,2,3) AND retry_ms<=? AND (COALESCE(OCTET_LENGTH(create_request),0)=0 OR deadline_ms=0 OR deadline_ms>?) ORDER BY retry_ms LIMIT 32",
                stamp,stamp);});
    }
    /** 这一局此刻不归本副本推进：租约在别的副本手里，或已过截止只能由到期恢复裁决。不是故障，事务外壳会再包一层。 */
    static final class WorkUnavailableException extends IllegalStateException {
        WorkUnavailableException(String message){super(message);}
        static boolean in(Throwable failure){
            for(int depth=0;failure!=null&&depth<16;depth++,failure=failure.getCause())if(failure instanceof WorkUnavailableException)return true;
            return false;
        }
    }
    /** retry_ms 是到期时间也是单调工作代次；不续租，所有出站准入截止须早于该代次。 */
    public GlobalFormationRow acquireWork(long battle) {
        return tx(c->{var f=db.findOneByPkForUpdate(c,GlobalFormationRow.newBuilder().setBattleId(battle).build()).orElseThrow();long stamp=now(c);
            if(f.getState()>=4||f.getRetryMs()>stamp)throw new WorkUnavailableException("another replica holds the formation work lease");
            if(!f.getCreateRequest().isEmpty()&&f.getDeadlineMs()>0&&f.getDeadlineMs()<=stamp)throw new WorkUnavailableException("the formation is past its deadline; only expired recovery may decide it");
            var work=f.toBuilder().setRetryMs(stamp+WORK_LEASE_MS);
            if(f.getState()==1&&f.getRetryMs()!=f.getCreatedMs())work.setState(3);
            var result=work.build();db.updateByPk(c,result);return result;});
    }
    private void requireWork(Connection c,GlobalFormationRow actual,GlobalFormationRow work)throws Exception {
        if(actual.getState()>=4||work.getRetryMs()==0||actual.getRetryMs()!=work.getRetryMs()||actual.getRetryMs()<=now(c))
            throw new IllegalStateException("成局工作租约已经失效");
    }
    public void checkWork(GlobalFormationRow work){tx(c->{var f=db.findOneByPk(c,GlobalFormationRow.newBuilder().setBattleId(work.getBattleId()).build()).orElseThrow();requireWork(c,f,work);return null;});}
    /** 原能力与完整v1正文在同一SQL提交，且早于任何Create。adopted是另一次真实回执，不用支持能力冒充。 */
    public GlobalFormationRow saveIntent(GlobalFormationRow formation,byte[] request,
            com.game.proto.QueryBattleCreationResponse preflight) {
        return tx(c->{
            var old=db.findOneByPkForUpdate(c,GlobalFormationRow.newBuilder().setBattleId(formation.getBattleId()).build()).orElseThrow();
            requireWork(c,old,formation);
            var create=com.game.proto.CreateBattleRequest.parseFrom(request);
            validateCreateBinding(old,create);
            if(create.getOutcomeProtocolVersion()!=1||preflight==null||preflight.getSupportedOutcomeProtocolVersion()!=1
                    ||!preflight.getTargetInstanceId().equals(old.getInstanceId())
                    ||preflight.getState()!=com.game.proto.BattleCreationState.BATTLE_CREATION_ABSENT
                    ||create.getBattleId()!=old.getBattleId()||!create.getPlacementOperationId().equals(old.getOperationId())
                    ||!create.getTargetInstanceId().equals(old.getInstanceId())||create.getDeadlineMs()!=old.getDeadlineMs())
                throw new SecurityException("建房前能力、UUID或固定v1正文不同");
            if(old.getState()!=1)throw new IllegalStateException("原建房意图已经提交，不能替换前置能力");
            var terminal=com.game.match.completion.pb.BattleCompletionRow.newBuilder().setBattleId(old.getBattleId())
                    .setFormatVersion(1).setPlacementOperationId(old.getOperationId()).setTargetInstanceId(old.getInstanceId())
                    .setOutcomeProtocolVersion(1).setPreflightSupportedVersion(1).setPreflightInstanceId(preflight.getTargetInstanceId()).build();
            db.insert(c,terminal);
            var saved=old.toBuilder().setCreateRequest(ByteString.copyFrom(request))
                    .setSpectatePublic(com.game.match.spectate.SpectateVisibilityPolicy.isPublic(create.getSpectateVisibility())).clearPrepared()
                    .addAllPrepared(formation.getPreparedList()).setState(2).build();
            db.updateByPk(c,saved);return saved;
        });
    }

    public com.game.match.completion.pb.BattleCompletionRow terminal(long battle) {
        return tx(c->db.findOneByPk(c,com.game.match.completion.pb.BattleCompletionRow.newBuilder().setBattleId(battle).build()).orElse(null));
    }
    public void adopted(GlobalFormationRow formation,int version,String instance) {
        tx(c->{
            var f=db.findOneByPkForUpdate(c,GlobalFormationRow.newBuilder().setBattleId(formation.getBattleId()).build()).orElseThrow();
            var key=com.game.match.completion.pb.BattleCompletionRow.newBuilder().setBattleId(f.getBattleId()).build();
            var t=db.findOneByPkForUpdate(c,key).orElseThrow();
            if(!instance.equals(f.getInstanceId())||t.getOutcomeProtocolVersion()!=1
                    ||!t.getPreflightInstanceId().equals(instance)||t.getPreflightSupportedVersion()!=1)
                throw new SecurityException("执行端回执原UUID或前置原件不同");
            if(t.getAdoptedOutcomeObserved()&&t.getAdoptedOutcomeProtocolVersion()!=version)
                throw new SecurityException("执行端实际adopted观察冲突，不得覆盖原回执");
            db.updateByPk(c,t.toBuilder().setAdoptedOutcomeObserved(true).setAdoptedOutcomeProtocolVersion(version).build());return null;
        });
        // 真实0先提交观察再拒绝，不让异常回滚把它伪装成“从未见到回包”。
        if(version!=1)throw new SecurityException("执行端未实际采用原v1协议");
    }

    /** 同unsigned全员P、原票、formation锁提交唯一终局；RPC原件没有Kafka位点。 */
    public com.game.match.completion.pb.BattleCompletionRow commitOutcome(com.game.proto.match.CommitBattleOutcomeRequest request) {
        return commitOutcome(request,Deadline.after(3000));
    }
    /**
     * 落 COMPLETE，或回放已有终局。原执行实例冻结的原件只会原样重放：内容不合格又过了截止加宽限时当场写作废并回给它，
     * 它才能收尾删房；截止之前、以及版本错位（新版 match 可能认得）照旧拒绝，对方稍后重放。
     */
    public com.game.match.completion.pb.BattleCompletionRow commitOutcome(com.game.proto.match.CommitBattleOutcomeRequest request,Deadline deadline) {
        Map<Long,com.game.proto.BattleSettlementData> parsed=Map.of();IllegalArgumentException malformed=null;
        try{parsed=com.game.match.rating.BattleCompletionStore.validateTerminal(request.getRawResultPayload());}
        catch(IllegalArgumentException bad){malformed=bad;}
        final var settlements=parsed;final var rejected=malformed;
        final boolean skewed=com.game.match.rating.BattleCompletionStore.versionSkew(request);
        String[] voided={null};
        var committed=tx(deadline,c->{
            voided[0]=null;
            // 永久终局不可回退：晚到的原回包不再依赖当前owner/下一局票据，也不改变它们。原件不合格也要先看它：对方拿到已有的作废才能删房。
            var known=db.findOneByPk(c,completionKey(request.getBattleId())).orElse(null);
            if(known!=null&&known.getTerminalDecision()!=0)return replayOutcome(c,known,request);
            if(rejected!=null&&skewed)throw rejected;
            var scope=lockForAbort(c,request.getBattleId());
            var f=scope.formation();var t=scope.terminal();var tickets=scope.tickets();
            if(t==null)throw new java.util.NoSuchElementException("the battle has no outcome fence row");
            if(t.getTerminalDecision()!=0)return replayOutcome(c,t,request);
            if(!f.getOperationId().equals(request.getPlacementOperationId())||!f.getInstanceId().equals(request.getTargetInstanceId())
                    ||t.getOutcomeProtocolVersion()!=1||t.getPreflightSupportedVersion()!=1||!t.getPreflightInstanceId().equals(f.getInstanceId())
                    ||t.getAdoptedOutcomeObserved()&&t.getAdoptedOutcomeProtocolVersion()!=1)
                throw new SecurityException("终局原operation/实例/前置围栏不符");
            if(f.getState()==5||f.getCreateRequest().isEmpty())throw new SecurityException("原成局不允许完成");
            var create=com.game.proto.CreateBattleRequest.parseFrom(f.getCreateRequest());
            validateCreateBinding(f,create);
            var event=rejected!=null?null:com.game.proto.contracts.kafka.BattleResultEvent.parseFrom(request.getRawResultPayload());
            long stamp=now(c);
            String problem=event==null?rejected.getMessage():contentProblem(f,create,event,settlements);
            if(problem!=null) {
                if(skewed||!adjudicable(f,t)||!DeadlineAbort.due(f.getDeadlineMs(),stamp))throw new IllegalArgumentException(problem);
                abortInTx(c,scope,false,stamp,com.game.match.metrics.MatchMetrics.TerminalAbort.REJECTED_ORIGINAL);voided[0]=problem;
                return db.findOneByPk(c,completionKey(f.getBattleId())).orElseThrow();
            }
            List<GlobalTicketRow> completedTickets=new ArrayList<>();
            for(var member:f.getMembersList()) {
                var ticket=tickets.get(member.getPlayerId());var value=settlements.get(member.getPlayerId());
                if(ticket==null||ticket.getFormationId()!=f.getBattleId()||!ticket.getTicket().equals(member.getTicket())
                        ||value==null)throw new SecurityException("终局全员来源或原票身份不同");
                var raw=ByteString.copyFrom(com.game.common.token.NetworkProbes.bytes(value));
                db.insert(c,com.game.match.completion.pb.BattlePlayerCompletionRow.newBuilder().setBattleId(f.getBattleId()).setPlayerId(member.getPlayerId())
                        .setOriginal(raw).setOriginalDigest(com.game.match.rating.BattleCompletionStore.digest(raw))
                        .setOwnerAccount(ticket.getOwnerAccount()).setOwnerRevision(ticket.getOwnerRevision()).setIssuedAtMs(stamp).setRetryMs(stamp).build());
                var completedTicket=ticket.toBuilder().setState(3).build();
                db.updateByPk(c,completedTicket);completedTickets.add(completedTicket);
            }
            var completed=t.toBuilder().setTerminalDecision(1).setOriginal(request.getRawResultPayload())
                    .setOriginalDigest(com.game.match.rating.BattleCompletionStore.digest(request.getRawResultPayload()))
                    .setPlayerCount(settlements.size()).setIssuedAtMs(stamp).setSourceKind(2).setRetryMs(stamp).build();
            if(f.getState()<4)units.finished(c,f,completedTickets,true,stamp,0);
            if(create.getRecordReplay()||request.hasReplay())
                com.game.match.report.BattleReportStore.writeInTransaction(c,create,event,request.hasReplay()?request.getReplay():null,stamp);
            com.game.match.puzzle.TacticalPuzzleStore.recordBattleCompletionInTx(c,create,event,stamp);
            db.updateByPk(c,completed);db.updateByPk(c,f.toBuilder().setState(4).setRetryMs(NO_RETRY_MS).build());return completed;
        });
        if(voided[0]!=null) {
            observeAbort(request.getBattleId(),com.game.match.metrics.MatchMetrics.TerminalAbort.REJECTED_ORIGINAL,"original resubmitted by its battle");
            log.error("[match] battle aborted after its deadline because the outcome frozen by the battle can never commit: battle={} reason={}; "
                    +"the result is void for every member, check the battle/match versions and the settlement limits",Long.toUnsignedString(request.getBattleId()),voided[0]);
        }
        return committed;
    }
    /**
     * 已有终局：原操作、原实例对得上就原样回放。COMPLETE 只核摘要——原件过了保留期会清空，摘要就是原字节的 SHA-256。
     * 作废不核能力证据：人工作废的局正是证据不合格的那些，拒收的话执行端永远收不了尾。
     */
    private static com.game.match.completion.pb.BattleCompletionRow replayOutcome(Connection c,com.game.match.completion.pb.BattleCompletionRow terminal,
            com.game.proto.match.CommitBattleOutcomeRequest request) {
        if(terminal.getOutcomeProtocolVersion()!=1||terminal.getTerminalDecision()!=1&&terminal.getTerminalDecision()!=2
                ||!terminal.getPlacementOperationId().equals(request.getPlacementOperationId())
                ||!terminal.getTargetInstanceId().equals(request.getTargetInstanceId()))throw new SecurityException("终局重放原局身份不同");
        if(terminal.getTerminalDecision()==1) {
            if(terminal.getPreflightSupportedVersion()!=1||terminal.getAdoptedOutcomeObserved()&&terminal.getAdoptedOutcomeProtocolVersion()!=1)
                throw new SecurityException("终局重放原局身份不同");
            if(!terminal.getOriginalDigest().equals(com.game.match.rating.BattleCompletionStore.digest(request.getRawResultPayload())))
                throw new SecurityException("终局重放不是原字节");
            com.game.match.report.BattleReportStore.checkDuplicateReplay(c,request);
        }
        return terminal;
    }
    /** 结果正文与持久建房原件哪里对不上；合格返回 null。只看原件与成局行，重放多少次结论都一样。 */
    private static String contentProblem(GlobalFormationRow f,com.game.proto.CreateBattleRequest create,com.game.proto.contracts.kafka.BattleResultEvent event,
            Map<Long,com.game.proto.BattleSettlementData> settlements) {
        if(create.getOutcomeProtocolVersion()!=1||event.getBattleId()!=f.getBattleId()||event.getMatchMode()!=f.getMode()
                ||event.getBattleConfigId()!=f.getConfigId()||!event.getActivityContext().equals(create.getActivityContext())||event.getFinishedAtMs()==0)
            return "the outcome does not match the persisted create request, or has no finish time";
        if(settlements.size()!=f.getMembersCount())return "the outcome does not settle exactly the original members";
        Map<Long,Integer> teams=new HashMap<>();for(var player:create.getPlayersList())teams.put(player.getPlayerId(),player.getTeamIndex());
        for(var member:f.getMembersList()) {
            var value=settlements.get(member.getPlayerId());
            if(value==null||!Objects.equals(teams.get(member.getPlayerId()),value.getPlayerTeamIndex()))return "the outcome settles a member on another side or misses one";
        }
        return null;
    }

    /** 场景查终局用。decision 同 terminal_decision；expected = 已有终局，或自动路径还会给它落终局（假 = 这一局永远不会有结算）。 */
    public record TerminalState(int decision,boolean expected) {}
    /** 先读成局再读终局：两次读之间刚好落定时读到的就是终局，不会把「刚作废」看成「永远不会有终局」。 */
    public TerminalState terminalState(long battle,Deadline deadline) {
        return tx(deadline,c->{
            var f=db.findOneByPk(c,GlobalFormationRow.newBuilder().setBattleId(battle).build()).orElse(null);
            var terminal=db.findOneByPk(c,completionKey(battle)).orElse(null);
            int decision=terminal==null?0:terminal.getTerminalDecision();
            if(decision<0||decision>2)throw new SQLException("illegal persisted terminal decision "+decision);
            return new TerminalState(decision,decision!=0||f!=null&&adjudicable(f,terminal));
        });
    }

    /** Create提交与COMPLETE提交都核同一持久原件，不能让出站前校验替代终局事务校验。 */
    private static void validateCreateBinding(GlobalFormationRow formation,com.game.proto.CreateBattleRequest create) {
        String problem=FormationOriginal.bindingProblem(formation,create);
        if(!problem.isEmpty())throw new SecurityException("the create request does not match its formation: "+problem);
    }

    /** 自动路径裁决得了的形状（f = 成局行，t = 终局行）；{@link #adjudicable} 在锁内再核完整建房原件。 */
    private static final String RECOVERABLE_SHAPE="t.outcome_protocol_version=1 AND t.preflight_supported_version=1 AND f.operation_id<>'' AND f.instance_id<>''"
            +" AND t.placement_operation_id=f.operation_id AND t.target_instance_id=f.instance_id AND t.preflight_instance_id=f.instance_id"
            +" AND (t.adopted_outcome_observed=0 OR t.adopted_outcome_protocol_version=1)";
    /** 一轮固定上界，持续新成局不能让失败旧项永远等不到下一轮；候选不授予写权限。 */
    public record TerminalDeadlineBatch(long upperBattle,List<Long> battles) {}
    public TerminalDeadlineBatch terminalDeadlineCandidates(long afterBattle,long upperBattle) {
        return tx(c->{
            long stamp=now(c),cutoff=stamp>=TERMINAL_OUTCOME_GRACE_MS?stamp-TERMINAL_OUTCOME_GRACE_MS:0,upper=upperBattle;
            String candidates=" FROM match_global_formation f JOIN match_battle_completion t ON t.battle_id=f.battle_id "
                    +"WHERE f.state IN (2,3,4) AND f.retry_ms<=? AND f.deadline_ms>0 AND f.deadline_ms<=? AND t.terminal_decision=0 AND OCTET_LENGTH(f.create_request)>0 AND "+RECOVERABLE_SHAPE;
            if(upper==0)try(var query=c.prepareStatement("SELECT f.battle_id"+candidates+" ORDER BY f.battle_id DESC LIMIT 1")) {
                query.setQueryTimeout(3);query.setLong(1,stamp);query.setLong(2,cutoff);
                try(var rows=query.executeQuery()){if(rows.next())upper=Long.parseUnsignedLong(rows.getString(1));}
            }
            if(upper==0)return new TerminalDeadlineBatch(0,List.of());
            List<Long> result=new ArrayList<>();
            try(var query=c.prepareStatement("SELECT f.battle_id"+candidates
                    +" AND f.battle_id>? AND f.battle_id<=? ORDER BY f.battle_id LIMIT 16")) {
                query.setQueryTimeout(3);query.setLong(1,stamp);query.setLong(2,cutoff);query.setObject(3,PbMysql.uint64(afterBattle));query.setObject(4,PbMysql.uint64(upper));
                try(var rows=query.executeQuery()){while(rows.next())result.add(Long.parseUnsignedLong(rows.getString(1)));}
            }
            return new TerminalDeadlineBatch(upper,List.copyOf(result));
        });
    }

    // ---- 作废（ABORT）：四个自动入口加人工处置，一种写法 ----

    /** 一次裁决的结论。decision 同 terminal_decision（0 = 还没有终局）；written = 由这次事务写下。 */
    private record Settled(int decision,boolean written,DeadlineAbort.Verdict verdict) {
        static final Settled NONE=new Settled(0,false,DeadlineAbort.Verdict.KEEP),ABORTED=new Settled(2,true,DeadlineAbort.Verdict.KEEP);
    }
    private record AbortScope(GlobalFormationRow formation,com.game.match.completion.pb.BattleCompletionRow terminal,
                              Map<Long,GlobalTicketRow> tickets,Map<String,GlobalQueueUnitRow> units) {}
    @FunctionalInterface private interface AbortRule { Settled decide(Connection c,AbortScope scope,long stamp)throws Exception; }

    private static com.game.match.completion.pb.BattleCompletionRow completionKey(long battle){
        return com.game.match.completion.pb.BattleCompletionRow.newBuilder().setBattleId(battle).build();
    }
    /** 执行节点明确采用了别的终局协议：这一局的结果归那套协议，不能由这里作废。 */
    private static void requireAdoptedV1(com.game.match.completion.pb.BattleCompletionRow terminal) {
        if(terminal.getAdoptedOutcomeObserved()&&terminal.getAdoptedOutcomeProtocolVersion()!=1)
            throw new SecurityException("the battle node adopted a non-v1 outcome protocol; the battle cannot be aborted here");
    }
    /** 锁序与 COMPLETE 相同：玩家 → 排队单位 → 原票 → 成局 → 终局。 */
    private AbortScope lockForAbort(Connection c,long battle)throws Exception {
        var seen=db.findOneByPk(c,GlobalFormationRow.newBuilder().setBattleId(battle).build()).orElseThrow();
        List<GlobalTicketRow> originals=new ArrayList<>();
        for(var member:seen.getMembersList())originals.add(db.findOneByPk(c,GlobalTicketRow.newBuilder().setPlayerId(member.getPlayerId()).build()).orElseThrow());
        owners(c,originals);
        Map<String,GlobalQueueUnitRow> originalUnits=seen.getState()<4?units.beforeFinish(c,originals):Map.of();
        Map<Long,GlobalTicketRow> tickets=new HashMap<>();
        for(var original:originals.stream().sorted((a,b)->Long.compareUnsigned(a.getPlayerId(),b.getPlayerId())).toList())
            tickets.put(original.getPlayerId(),locked(c,original.getPlayerId()));
        var f=db.findOneByPkForUpdate(c,GlobalFormationRow.newBuilder().setBattleId(battle).build()).orElseThrow();
        return new AbortScope(f,db.findOneByPkForUpdate(c,completionKey(battle)).orElse(null),tickets,originalUnits);
    }
    /**
     * 自动路径能不能给这一局落终局：在途，形状合格（{@link #RECOVERABLE_SHAPE} 的同一规则），且完整建房原件与成局对得上。
     * 截止作废、失活作废与场景查终局共用；不看时间。形状合格却对不上原件的局谁也裁决不了，只能人工处置。
     */
    static boolean adjudicable(GlobalFormationRow f,com.game.match.completion.pb.BattleCompletionRow t) {
        return f.getState()>=2&&f.getState()<=4&&!f.getCreateRequest().isEmpty()&&FormationOriginal.fenceProblem(f,t).isEmpty()
                &&FormationOriginal.createProblem(f,FormationOriginal.decode(f)).isEmpty();
    }
    /** 已有终局就原样返回；否则拿齐锁再复核一次，交给 rule 判要不要作废。 */
    private Settled adjudicate(long battle,AbortRule rule) {
        return tx(c->{
            // 先认已有的终局，再看采用回执：采用了别的协议的局会由人工作废，来问的人（帮会取消）要读得到
            var known=db.findOneByPk(c,completionKey(battle)).orElse(null);
            if(known!=null){if(known.getTerminalDecision()!=0)return new Settled(known.getTerminalDecision(),false,DeadlineAbort.Verdict.KEEP);requireAdoptedV1(known);}
            var scope=lockForAbort(c,battle);var terminal=scope.terminal();
            if(terminal==null)return Settled.NONE;
            if(terminal.getTerminalDecision()!=0)return new Settled(terminal.getTerminalDecision(),false,DeadlineAbort.Verdict.KEEP);
            requireAdoptedV1(terminal);
            if(scope.formation().getState()<2||scope.formation().getState()>4)return Settled.NONE;
            return rule.decide(c,scope,now(c));
        });
    }
    private static boolean canRequeue(GlobalQueueUnitRow unit,long stamp) {
        return unit==null||unit.getExpiresMs()>stamp&&(unit.getTeamId()==0||unit.getTargetSize()>unit.getMemberCount());
    }
    /**
     * 唯一的作废写法：终局行（issued_at_ms = 落库时刻，保留期按它算）、全员作废结算、原票、排队单位、成局行、赛事对局在同一笔事务里。
     *
     * @param requeue 房间确认没建成时为真：可回队的单位保留原入队时刻回队；已经开打的局一律只放票
     */
    private GlobalFormationRow abortInTx(Connection c,AbortScope scope,boolean requeue,long stamp,com.game.match.metrics.MatchMetrics.TerminalAbort cause)throws Exception {
        var f=scope.formation();var fence=scope.terminal();
        // 身份与协议版本按成局行写：自动作废时本来就相等；人工处置的局围栏行可能缺失或对不上，不写齐，读终局的各方就认不出这份作废。预检与采用回执留作证据
        var ended=(fence==null?completionKey(f.getBattleId()):fence).toBuilder().setPlacementOperationId(f.getOperationId()).setTargetInstanceId(f.getInstanceId())
                .setOutcomeProtocolVersion(1).setTerminalDecision(2).setIssuedAtMs(stamp).setSourceKind(abortSource(cause)).setResultPublished(true).setRetryMs(stamp).build();
        if(fence==null)db.insert(c,ended);else db.updateByPk(c,ended);
        writeVoidPersonalCompletionsInTx(c,f,FormationOriginal.decode(f),scope.tickets(),stamp);
        List<GlobalTicketRow> after=new ArrayList<>();
        for(var member:f.getMembersList().stream().sorted((a,b)->Long.compareUnsigned(a.getPlayerId(),b.getPlayerId())).toList()) {
            var row=scope.tickets().get(member.getPlayerId());
            if(row==null||row.getFormationId()!=f.getBattleId()||!row.getTicket().equals(member.getTicket()))throw new SecurityException("the aborted battle's original ticket has changed");
            var next=row.toBuilder().setState(4);
            if(requeue&&f.getRequeueOnFailure()&&canRequeue(scope.units().get(row.getQueueUnitId()),stamp))
                next.setState(1).setFormationId(0).setSelectedRegion(0).setNotBeforeMs(stamp+1000);
            var saved=next.build();db.updateByPk(c,saved);after.add(saved);
        }
        if(f.getState()<4)units.finished(c,f,after,false,stamp,0);
        var released=f.toBuilder().setState(5).build();db.updateByPk(c,released);
        releaseTournament(c,f,true,0);
        releaseRanked(c,f,true,stamp);
        return released;
    }
    private static int abortSource(com.game.match.metrics.MatchMetrics.TerminalAbort cause) {
        return (switch(cause) {
            case DEADLINE,CANCEL,DEADLINE_CAP -> com.game.proto.match.MatchBattleCompletionSourceKind.MATCH_BATTLE_COMPLETION_SOURCE_MATCH_DEADLINE_ABORT;
            case NO_ROOM -> com.game.proto.match.MatchBattleCompletionSourceKind.MATCH_BATTLE_COMPLETION_SOURCE_MATCH_NO_ROOM_ABORT;
            case INSTANCE_GONE -> com.game.proto.match.MatchBattleCompletionSourceKind.MATCH_BATTLE_COMPLETION_SOURCE_MATCH_INSTANCE_GONE_ABORT;
            case REJECTED_ORIGINAL -> com.game.proto.match.MatchBattleCompletionSourceKind.MATCH_BATTLE_COMPLETION_SOURCE_MATCH_REJECTED_ORIGINAL_ABORT;
            case MANUAL -> com.game.proto.match.MatchBattleCompletionSourceKind.MATCH_BATTLE_COMPLETION_SOURCE_MANUAL_ABORT;
        }).getNumber();
    }
    /** 赛事的局没打成：对局退回可重开。与写作废、写发房前失败同一笔事务，不留「成局没了、对局还在打」的窗口。 */
    private void releaseTournament(Connection c,GlobalFormationRow f,boolean voided,long culprit)throws SQLException {
        if(tournaments!=null&&f.getMode()==com.game.proto.match.MatchMode.MATCH_MODE_SEASON_TOURNAMENT_VALUE)
            tournaments.releaseBattle(c,f.getBattleId(),voided,culprit==0?List.of():List.of(culprit));
    }
    /** 论剑的局没有结果：销掉换季在等的那一行；开打以后才作废的，给每个人留一行「已作废」的战果。 */
    private void releaseRanked(Connection c,GlobalFormationRow f,boolean voided,long stamp)throws Exception {
        if(ranked==null||f.getMode()!=com.game.proto.match.MatchMode.MATCH_MODE_PVP_TEAM_VALUE)return;
        if(voided&&!f.getRankedContext().isEmpty()){
            Map<Long,Integer> teams=new LinkedHashMap<>();for(var member:f.getMembersList())teams.put(member.getPlayerId(),member.getTeamIndex());
            ranked.recordVoid(c,f.getBattleId(),com.game.proto.RankedMatchContext.parseFrom(f.getRankedContext()),teams,stamp);
        }
        ranked.forget(c,f.getBattleId());
    }
    /** 截止以前入队、还排着的论剑单位；论剑不论单排整队都有单位行。 */
    private List<GlobalQueueUnitRow> rankedQueuedBefore(long endMs,long afterMs,String afterUnit,int limit,Deadline budget) {
        return tx(budget,c->db.findAll(c,GlobalQueueUnitRow.class,
                "state=1 AND mode=? AND enqueued_ms<? AND (enqueued_ms>? OR (enqueued_ms=? AND unit_id>?)) ORDER BY enqueued_ms,unit_id LIMIT ?",
                com.game.proto.match.MatchMode.MATCH_MODE_PVP_TEAM_VALUE,endMs,afterMs,afterMs,afterUnit,limit));
    }
    @Override public boolean rankedQueuedBefore(long endMs,Deadline budget) {
        return !rankedQueuedBefore(endMs,0,"",1,budget).isEmpty();
    }
    /** 走撤单的正常路径，整队的那边会解锁并得到「整队退出匹配」。一个单位关不掉不挡别的，关完再报第一个错。 */
    @Override public void closeRankedQueuedBefore(long endMs,Deadline budget) {
        long afterMs=0;String afterUnit="";RuntimeException failure=null;
        while(!budget.expired()) {
            var page=rankedQueuedBefore(endMs,afterMs,afterUnit,100,budget);
            for(var unit:page) {
                afterMs=unit.getEnqueuedMs();afterUnit=unit.getUnitId();
                if(budget.expired())break;
                var shards=workShard;
                if(shards!=null&&!shards.owns("ranked-queue:"+unit.getUnitId()))continue;
                try{cancelUnit(null,unit.getUnitId());}
                catch(RuntimeException e){if(failure==null)failure=e;}
            }
            if(page.isEmpty())break;
        }
        if(failure!=null)throw failure;
    }
    /** 提交成功之后才调。battle_id 只进日志，不当指标标签。 */
    private void observeAbort(long battle,com.game.match.metrics.MatchMetrics.TerminalAbort cause,Object evidence) {
        var seen=metrics;if(seen!=null)seen.terminalAborted(cause);
        String id=Long.toUnsignedString(battle);
        if(cause==com.game.match.metrics.MatchMetrics.TerminalAbort.DEADLINE_CAP)
            log.error("[match] battle aborted at the deadline hard cap without proof that it holds no frozen outcome: battle={} evidence={}; "
                    +"a result the battle could not commit in time is void, check the battle node for this battle id",id,evidence);
        else log.info("[match] battle aborted: battle={} cause={} evidence={}",id,cause,evidence);
    }

    /**
     * 在事务与行锁之外，为过了截止加宽限、只差证据的局向原执行节点取证；不满足条件的局不问、不在结果里（按判不了处理）。
     * 排期不在这里看：取证的时刻总早于锁内裁决的时刻，用较早的时刻比排期会让硬上限那一拍跳过持有宽限。
     */
    public Map<Long,DeadlineAbort.Evidence> deadlineEvidence(List<Long> battles) {
        var probe=deadlineProbe;
        if(probe==null||battles.isEmpty())return Map.of();
        List<GlobalFormationRow> waiting=tx(c->{
            long stamp=now(c);List<GlobalFormationRow> rows=new ArrayList<>();
            for(long battle:battles) {
                var f=db.findOneByPk(c,GlobalFormationRow.newBuilder().setBattleId(battle).build()).orElse(null);
                if(f==null||!DeadlineAbort.due(f.getDeadlineMs(),stamp))continue;
                var terminal=db.findOneByPk(c,completionKey(battle)).orElse(null);
                if(terminal!=null&&terminal.getTerminalDecision()==0&&adjudicable(f,terminal))rows.add(f);
            }
            return rows;
        });
        // 原节点连不上时一次要等满时限，逐局串行会让一批失联的局把整页拖成十几秒
        Map<Long,DeadlineAbort.Evidence> found=new java.util.concurrent.ConcurrentHashMap<>();
        try(var asks=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for(var f:waiting)asks.execute(()->{
                try{found.put(f.getBattleId(),probe.evidence(f));}
                catch(RuntimeException failure){log.warn("[match] deadline evidence probe failed battle={}: {}",Long.toUnsignedString(f.getBattleId()),failure.toString());}
            });
        }
        return found;
    }
    /**
     * 帮会取消用：过了截止加宽限，且有「原节点没有冻结终局」的证据或越过硬上限，才作废（{@link DeadlineAbort#judge}）。
     * 每次只问一次、不改取证排期。返回终局决定，0 = 还没有。
     */
    public int resolveTerminalAfterDeadline(long battle) {
        var evidence=deadlineEvidence(List.of(battle)).getOrDefault(battle,DeadlineAbort.Evidence.UNDETERMINED);
        var settled=adjudicate(battle,(c,scope,stamp)->{
            var f=scope.formation();
            if(!adjudicable(f,scope.terminal()))return Settled.NONE;
            var verdict=DeadlineAbort.judge(f.getDeadlineMs(),stamp,f.getRetryMs(),evidence);
            if(!verdict.abort())return Settled.NONE;
            abortInTx(c,scope,false,stamp,verdict.capped()?com.game.match.metrics.MatchMetrics.TerminalAbort.DEADLINE_CAP
                    :com.game.match.metrics.MatchMetrics.TerminalAbort.CANCEL);
            return new Settled(2,true,verdict);
        });
        if(settled.written())observeAbort(battle,settled.verdict().capped()?com.game.match.metrics.MatchMetrics.TerminalAbort.DEADLINE_CAP
                :com.game.match.metrics.MatchMetrics.TerminalAbort.CANCEL,evidence);
        return settled.decision();
    }
    /**
     * 到期恢复用：证据由调用方在锁外取好（{@link #deadlineEvidence}）。要等时把下次取证的时刻写进 retry_ms，与判定同一把锁；
     * 排期晚于锁内时刻（别的副本刚问过，或仍有工作租约）时不裁决、不改排期。返回终局决定，0 = 还没有。
     */
    public int recoverTerminalAfterDeadline(long battle,DeadlineAbort.Evidence evidence) {
        boolean[] mismatched={false};
        var settled=adjudicate(battle,(c,scope,stamp)->{
            var f=scope.formation();
            if(!DeadlineAbort.due(f.getDeadlineMs(),stamp)||f.getRetryMs()>stamp)return Settled.NONE;
            if(!adjudicable(f,scope.terminal())) {
                // 自动路径永远裁决不了它。推后再看，不必每一轮都报；人工处置后自然消失
                db.updateByPk(c,f.toBuilder().setRetryMs(stamp+MISMATCH_RETRY_MS).build());mismatched[0]=true;return Settled.NONE;
            }
            var verdict=DeadlineAbort.judge(f.getDeadlineMs(),stamp,f.getRetryMs(),evidence);
            if(verdict.abort()) {
                abortInTx(c,scope,false,stamp,verdict.capped()?com.game.match.metrics.MatchMetrics.TerminalAbort.DEADLINE_CAP
                        :com.game.match.metrics.MatchMetrics.TerminalAbort.DEADLINE);
                return new Settled(2,true,verdict);
            }
            if(verdict.nextProbeMs()!=0)db.updateByPk(c,f.toBuilder().setRetryMs(verdict.nextProbeMs()).build());
            return new Settled(0,false,verdict);
        });
        var seen=metrics;
        if(mismatched[0]) {
            if(seen!=null)seen.terminalOriginalMismatch();
            log.error("[match] battle can never reach a terminal outcome automatically: battle={}; the persisted create request does not match its formation, "
                    +"its tickets stay occupied until it is handled manually",Long.toUnsignedString(battle));
        }else if(settled.written())observeAbort(battle,settled.verdict().capped()?com.game.match.metrics.MatchMetrics.TerminalAbort.DEADLINE_CAP
                :com.game.match.metrics.MatchMetrics.TerminalAbort.DEADLINE,evidence);
        else if(settled.verdict().nextProbeMs()!=0&&seen!=null)seen.terminalAbortWaited(evidence);
        return settled.decision();
    }
    private static final long MISMATCH_RETRY_MS=60_000L;

    /**
     * 每分钟盘点过了截止、有建房原件却还没有终局的局，只报数、不改状态。
     *
     * @param stranded        形状不合格，自动路径永远不会选它们（原件或能力证据有问题，自动作废可能作废已经打完的一局），只能人工处置
     * @param overdue         形状合格，却已晚过 {@link DeadlineAbort#OVERDUE_MS}：到期恢复跟不上，或原件与成局对不上
     * @param oldestOverdueMs 其中最早的一局超出那个时刻多久
     */
    public record ExpiredAudit(long stranded,long overdue,long oldestOverdueMs) {}
    /** 每个状态只看最早到期的这么多行，积压更多时读数是下界。 */
    private static final int AUDIT_ROWS_PER_STATE=1000;
    public ExpiredAudit auditExpired() {
        return tx(c->{
            long stamp=now(c),late=stamp-DeadlineAbort.OVERDUE_MS,stranded=0,overdue=0,oldest=0;
            for(int state=2;state<=4;state++)try(var query=c.prepareStatement(
                    "SELECT SUM(CASE WHEN f.retry_ms<=? AND f.deadline_ms<=? THEN CASE WHEN "+RECOVERABLE_SHAPE+" THEN 0 ELSE 1 END ELSE 0 END),"
                    +"SUM(CASE WHEN f.deadline_ms<=? AND "+RECOVERABLE_SHAPE+" THEN 1 ELSE 0 END),MIN(CASE WHEN f.deadline_ms<=? AND "+RECOVERABLE_SHAPE+" THEN f.deadline_ms END)"
                    // 对不上原件的局刚被推后，也要算进来
                    +" FROM (SELECT battle_id,operation_id,instance_id,deadline_ms,retry_ms,OCTET_LENGTH(create_request) create_bytes FROM match_global_formation"
                    +" WHERE state=? AND retry_ms<=? ORDER BY retry_ms LIMIT "+AUDIT_ROWS_PER_STATE+") f"
                    +" LEFT JOIN match_battle_completion t ON t.battle_id=f.battle_id"
                    +" WHERE f.deadline_ms>0 AND f.create_bytes>0 AND COALESCE(t.terminal_decision,0)=0")) {
                query.setQueryTimeout(3);
                query.setLong(1,stamp);query.setLong(2,stamp-TERMINAL_OUTCOME_GRACE_MS);query.setLong(3,late);query.setLong(4,late);
                query.setInt(5,state);query.setLong(6,stamp+MISMATCH_RETRY_MS);
                try(var row=query.executeQuery()) {
                    if(!row.next())continue;
                    stranded+=row.getLong(1);overdue+=row.getLong(2);long first=row.getLong(3);
                    if(!row.wasNull())oldest=Math.max(oldest,late-first);
                }
            }
            return new ExpiredAudit(stranded,overdue,oldest);
        });
    }

    // ---- 人工处置：自动路径给不了终局的局（判据见 StrandedCase，手册 docs/ops/match-stranded-formation-runbook.md）----

    /** next = 下一页游标，0 = 到末尾。 */
    public record StrandedPage(List<StrandedFormation> rows,long nextBattle,long nowMs) {}
    /** 过了截止加宽限仍在途的局，按局号翻页；含原件合格、还在等自动恢复的。解不开的行只给局号和原因，不挡别的局。 */
    public StrandedPage strandedFormations(long afterBattle,int limit,Deadline deadline) {
        return tx(deadline,c->{
            long stamp=now(c);List<Long> battles=new ArrayList<>();
            // 圈定范围同 auditExpired：对不上原件的局刚被推后一分钟，也要列出来
            try(var query=c.prepareStatement("SELECT battle_id FROM match_global_formation WHERE state IN (2,3,4) AND retry_ms<=? AND deadline_ms>0 AND deadline_ms<=?"
                    +" AND OCTET_LENGTH(create_request)>0 AND battle_id>? ORDER BY battle_id LIMIT ?")) {
                query.setQueryTimeout(3);query.setLong(1,stamp+MISMATCH_RETRY_MS);query.setLong(2,stamp-TERMINAL_OUTCOME_GRACE_MS);
                query.setObject(3,PbMysql.uint64(afterBattle));query.setInt(4,limit);
                try(var rows=query.executeQuery()){while(rows.next())battles.add(Long.parseUnsignedLong(rows.getString(1)));}
            }
            List<StrandedFormation> found=new ArrayList<>();
            for(long battle:battles) {
                var seen=stranded(c,battle,stamp,false);
                if(seen.hasFormation())found.add(seen.getFormation());
                else if(!seen.getRefusal().isEmpty())found.add(StrandedFormation.newBuilder().setBattleId(battle).setRefusal(seen.getRefusal()).build());
            }
            return new StrandedPage(found,battles.size()<limit?0:battles.getLast(),stamp);
        });
    }
    /** 只读核一局，不加锁。 */
    public ResolveStrandedFormationResponse strandedFormation(long battle,Deadline deadline) {
        return tx(deadline,c->stranded(c,battle,now(c),true).build());
    }
    private ResolveStrandedFormationResponse.Builder stranded(Connection c,long battle,long stamp,boolean withTickets)throws SQLException {
        GlobalFormationRow f;
        try{f=db.findOneByPk(c,GlobalFormationRow.newBuilder().setBattleId(battle).build()).orElse(null);}
        catch(com.game.pbmysql.RowConversionException corrupt) {
            // 行本身坏了，换多少次读都一样；连不上库之类的照常抛出去，由人稍后重试
            log.error("[match] the formation row of a stranded battle cannot be decoded battle={}",Long.toUnsignedString(battle),corrupt);
            return ResolveStrandedFormationResponse.newBuilder().setNowMs(stamp)
                    .setVerdict(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_REFUSED).setRefusal("formation_unreadable");
        }
        if(f==null)return ResolveStrandedFormationResponse.newBuilder().setNowMs(stamp).setVerdict(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_NOT_FOUND);
        List<GlobalTicketRow> tickets=new ArrayList<>();
        if(withTickets)for(var member:f.getMembersList())
            db.findOneByPk(c,GlobalTicketRow.newBuilder().setPlayerId(member.getPlayerId()).build()).ifPresent(tickets::add);
        return StrandedCase.assess(f,db.findOneByPk(c,completionKey(battle)).orElse(null),stamp).answer(tickets,stamp);
    }
    /**
     * 演练（DRY_RUN）或作废（ABORT）。两者是同一笔事务、同一组写入，演练只差最后整笔回滚，所以演练过得去的，执行也过得去。
     * 结论都在回包里；抛出 = 提交结果未知，先查现状再说。
     */
    public ResolveStrandedFormationResponse resolveStranded(ResolveStrandedFormationRequest request,String replica,Deadline deadline) {
        long battle=request.getBattleId();boolean execute=request.getMode()==StrandedFormationMode.STRANDED_FORMATION_MODE_ABORT;
        ResolveStrandedFormationResponse answer;
        try {
            answer=tx(deadline,c->{
                try{return resolveStrandedInTx(c,request,replica,execute);}
                catch(Exception failed) {
                    // 驱动报的错带 SQLState，稍后重试可能就好；不带的是我们自己核出来的数据问题，重试多少次都一样
                    if(failed instanceof SQLException sql&&(sql.getSQLState()!=null||sql instanceof SQLTransientException))throw failed;
                    c.rollback();
                    log.warn("[match] manual resolution could not lock the original rows battle={}",Long.toUnsignedString(battle),failed);
                    // 也可能是别人刚处理完、成员已经开了下一局：照现状回答
                    var current=stranded(c,battle,now(c),true);
                    if(!current.hasFormation()||current.getVerdict()==StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_RESOLVED)return current.build();
                    return current.setVerdict(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_REFUSED).setRefusal(failed instanceof SecurityException?"tickets_not_original"
                            :current.getFormation().getTicketsCount()<current.getFormation().getMemberCount()?"ticket_missing":"originals_inconsistent").build();
                }
            });
        }catch(Deadline.DependencyException failed) {
            if(execute&&failed.getCause() instanceof CommitOutcomeUnknownException) {
                log.error("[match] manual abort commit outcome unknown battle={}, show the battle before anything else",Long.toUnsignedString(battle),failed);
                throw new IllegalStateException("the manual abort commit outcome is unknown; show the battle before anything else");
            }
            log.error("[match] manual resolution failed, nothing was written battle={}",Long.toUnsignedString(battle),failed);
            return ResolveStrandedFormationResponse.newBuilder().setVerdict(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_RETRY).build();
        }
        if(execute&&answer.getVerdict()==StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_ELIGIBLE)
            observeAbort(battle,com.game.match.metrics.MatchMetrics.TerminalAbort.MANUAL,"checked by an operator");
        return answer;
    }
    private ResolveStrandedFormationResponse resolveStrandedInTx(Connection c,ResolveStrandedFormationRequest request,String replica,boolean execute)throws Exception {
        var scope=lockForAbort(c,request.getBattleId());long stamp=now(c);var f=scope.formation();
        var tickets=f.getMembersList().stream().map(member->scope.tickets().get(member.getPlayerId())).toList();
        var seen=StrandedCase.assess(f,scope.terminal(),stamp);var answer=seen.answer(tickets,stamp);
        if(!seen.resolved()&&!seen.digest().equals(request.getExpectDigest()))
            return answer.setVerdict(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_CHANGED).clearRefusal().build();
        if(answer.getVerdict()!=StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_ELIGIBLE)return answer.build();
        for(var ticket:tickets)if(ticket.getFormationId()!=f.getBattleId()||ticket.getState()!=2&&ticket.getState()!=3)
            throw new SecurityException("a member's ticket no longer belongs to this battle");
        abortInTx(c,scope,false,stamp,com.game.match.metrics.MatchMetrics.TerminalAbort.MANUAL);
        db.insert(c,seen.audit(tickets,stamp).setOperatorName(request.getOperatorName()).setReason(request.getReason()).setReplica(replica)
                .setApprovalId(request.getApproval().getApprovalId()).setApprover(request.getApproval().getApprover()).build());
        if(!execute)c.rollback();
        return answer.build();
    }

    /**
     * 原执行实例经两次独立失活观察（{@link BattleInstanceDeathTracker}）确认不在之后，不等截止就作废。
     * 与 {@link #commitOutcome} 竞争同一把行锁，必唯一落一份。返回终局决定，0 = 这一局不归自动路径裁决。
     */
    public int abortConfirmedDeadInstance(long battle) {
        var settled=adjudicate(battle,(c,scope,stamp)->{
            if(!adjudicable(scope.formation(),scope.terminal()))return Settled.NONE;
            abortInTx(c,scope,false,stamp,com.game.match.metrics.MatchMetrics.TerminalAbort.INSTANCE_GONE);return Settled.ABORTED;
        });
        if(settled.written())observeAbort(battle,com.game.match.metrics.MatchMetrics.TerminalAbort.INSTANCE_GONE,DeadlineAbort.Evidence.INSTANCE_GONE);
        return settled.decision();
    }

    /** 在写作废决定（terminal_decision=2）的同一事务里，为每名成员写入七字段作废个人结算，复用个人投递与去重。 */
    private void writeVoidPersonalCompletionsInTx(Connection c, GlobalFormationRow f,
                                                  com.game.proto.CreateBattleRequest create,
                                                  Map<Long, GlobalTicketRow> tickets, long stamp) throws Exception {
        Map<Long, Integer> teams = new HashMap<>();
        if (create != null) {
            for (var player : create.getPlayersList()) {
                teams.put(player.getPlayerId(), player.getTeamIndex());
            }
        }
        for (var member : f.getMembersList()) {
            var ticket = tickets.get(member.getPlayerId());
            int teamIndex = teams.getOrDefault(member.getPlayerId(), member.getTeamIndex());
            var settlement = VoidSettlements.build(
                    f.getBattleId(), member.getPlayerId(), teamIndex, stamp, f.getMode(), f.getConfigId());
            var raw = ByteString.copyFrom(com.game.common.token.NetworkProbes.bytes(settlement));
            var existing = db.findOneByPk(c, com.game.match.completion.pb.BattlePlayerCompletionRow.newBuilder()
                    .setBattleId(f.getBattleId()).setPlayerId(member.getPlayerId()).build());
            if (existing.isEmpty()) {
                db.insert(c, com.game.match.completion.pb.BattlePlayerCompletionRow.newBuilder()
                        .setBattleId(f.getBattleId()).setPlayerId(member.getPlayerId())
                        .setOriginal(raw).setOriginalDigest(com.game.match.rating.BattleCompletionStore.digest(raw))
                        .setOwnerAccount(ticket.getOwnerAccount()).setOwnerRevision(ticket.getOwnerRevision())
                        .setIssuedAtMs(stamp).setRetryMs(stamp).build());
            }
        }
    }

    public void prepared(GlobalFormationRow work, GlobalPreparedEndpoint endpoint) {
        long battle=work.getBattleId();
        tx(c -> {
            var row = db.findOneByPkForUpdate(c,GlobalFormationRow.newBuilder().setBattleId(battle).build()).orElseThrow();
            requireWork(c,row,work);
            if (row.getState() == 1 && row.getPreparedList().stream().noneMatch(e -> e.getPlayerId() == endpoint.getPlayerId()))
                db.updateByPk(c,row.toBuilder().addPrepared(endpoint).build());
            return null;
        });
    }
    public void unknown(GlobalFormationRow work) {
        long battle=work.getBattleId();
        tx(c -> {
            var row = db.findOneByPkForUpdate(c,GlobalFormationRow.newBuilder().setBattleId(battle).build()).orElseThrow();
            requireWork(c,row,work);
            db.updateByPk(c,row.toBuilder().setState(3).build());
            return null;
        });
    }
    public void finish(GlobalFormationRow work, boolean success) {
        finish(work,success,false,0);
    }
    /**
     * 没有发房原件的安全出口：同一事务围栏工作代次、账号原件及全部票据，绝不创建终局行。
     *
     * @param culprit 确定由自己导致失败的成员（不在线、场景以业务码拒绝、配表不一致），0 = 没有。他所在的单位（整队或单排）当场退出匹配，
     *                其余单位保留原入队时刻回队：少一个人的整队再也成不了局，放回队列只会反复拖累别人。
     */
    public GlobalFormationRow finishUncreated(GlobalFormationRow work,long culprit){
        return finish(work,false,true,culprit);
    }
    /**
     * 开打之后这一局下次被恢复循环访问的时刻：截止加宽限之前没有终局可恢复。留着工作租约的值，两分钟就过期，
     * 此后每一轮沿 (state,retry_ms) 的巡检都要读过全部在打的局。
     */
    private static long recoverAt(GlobalFormationRow f){
        return f.getDeadlineMs()>NO_RETRY_MS-TERMINAL_OUTCOME_GRACE_MS?NO_RETRY_MS:f.getDeadlineMs()+TERMINAL_OUTCOME_GRACE_MS;
    }
    private GlobalFormationRow finish(GlobalFormationRow work,boolean success,boolean uncreatedOnly,long culprit){
        long battle=work.getBattleId();
        return tx(c -> {
            // COMPLETE可能早于Create回包。只读同一永久原件即可幂等返回，不能再锁/改已结束unit或下一局票据。
            var committed=db.findOneByPk(c,com.game.match.completion.pb.BattleCompletionRow.newBuilder().setBattleId(battle).build());
            if(uncreatedOnly){
                var original=db.findOneByPk(c,GlobalFormationRow.newBuilder().setBattleId(battle).build()).orElseThrow();
                requireUncreated(original,work,committed.isPresent());
                // SQL 已提交但回包丢失：只重读原失败，不锁/改之后的新票，更不能重开同 battle_id。
                if(original.getState()==5)return original;
            }
            if(committed.isPresent()&&committed.get().getAdoptedOutcomeObserved()&&committed.get().getAdoptedOutcomeProtocolVersion()!=1)
                throw new SecurityException("真实adopted非v1，不能完成或中止");
            if(committed.isPresent()&&committed.get().getTerminalDecision()!=0) {
                if(committed.get().getOutcomeProtocolVersion()!=1||committed.get().getPreflightSupportedVersion()!=1
                        ||committed.get().getTerminalDecision()!=1&&committed.get().getTerminalDecision()!=2)
                    throw new SecurityException("终局裁决不明，不能由迟到finish追认");
                var original=db.findOneByPk(c,GlobalFormationRow.newBuilder().setBattleId(battle).build()).orElseThrow();
                if(!original.getOperationId().equals(work.getOperationId())||!original.getInstanceId().equals(work.getInstanceId())
                        ||!committed.get().getPlacementOperationId().equals(work.getOperationId())
                        ||!committed.get().getTargetInstanceId().equals(work.getInstanceId()))throw new SecurityException("迟到finish原局身份不同");
                if(success!=(committed.get().getTerminalDecision()==1))throw new IllegalStateException("迟到finish与永久SQL终局相反");
                return original;
            }
            List<GlobalTicketRow> originals=new ArrayList<>();
            for(var member:work.getMembersList())originals.add(db.findOneByPk(c,GlobalTicketRow.newBuilder().setPlayerId(member.getPlayerId()).build()).orElseThrow());
            owners(c,originals);
            var originalUnits=units.beforeFinish(c,originals);
            Map<Long,GlobalTicketRow> lockedTickets=new HashMap<>();for(var original:originals.stream().sorted((a,b)->Long.compareUnsigned(a.getPlayerId(),b.getPlayerId())).toList())lockedTickets.put(original.getPlayerId(),locked(c,original.getPlayerId()));
            var f = db.findOneByPkForUpdate(c,GlobalFormationRow.newBuilder().setBattleId(battle).build()).orElseThrow();
            var terminal=db.findOneByPkForUpdate(c,com.game.match.completion.pb.BattleCompletionRow.newBuilder().setBattleId(battle).build());
            if(uncreatedOnly)requireUncreated(f,work,terminal.isPresent());
            if(terminal.isPresent()&&terminal.get().getOutcomeProtocolVersion()==1
                    &&(terminal.get().getAdoptedOutcomeObserved()&&terminal.get().getAdoptedOutcomeProtocolVersion()!=1
                        ||success&&!terminal.get().getAdoptedOutcomeObserved()&&terminal.get().getTerminalDecision()!=1))
                throw new SecurityException("新终局缺少实际adopted或存在真实不兼容回执");
            if(terminal.isPresent()&&terminal.get().getTerminalDecision()!=0) {
                if(!terminal.get().getPlacementOperationId().equals(work.getOperationId())
                        ||!terminal.get().getTargetInstanceId().equals(work.getInstanceId())
                        ||terminal.get().getTerminalDecision()!=1&&terminal.get().getTerminalDecision()!=2)
                    throw new SecurityException("并发终局不是原finish所属原件");
                if(success!=(terminal.get().getTerminalDecision()==1))throw new IllegalStateException("迟到finish与永久SQL终局相反");
                return f;
            }
            if(!success&&terminal.isPresent()&&terminal.get().getOutcomeProtocolVersion()==1)
                throw new IllegalStateException("已有v1 Create但尚无SQL ABORT，保留原票且禁止重排");
            requireWork(c,f,work);
            long stamp=now(c);List<GlobalTicketRow> after=new ArrayList<>();
            var blamed=culprit==0?null:lockedTickets.get(culprit);
            for (var m : f.getMembersList().stream().sorted((a,b) -> Long.compareUnsigned(a.getPlayerId(),b.getPlayerId())).toList()) {
                var row = lockedTickets.get(m.getPlayerId());
                if (row.getFormationId() != battle || !row.getTicket().equals(m.getTicket())) throw new IllegalStateException("成局票据不变量损坏");
                var next = row.toBuilder().setState(success ? 3 : 4);
                boolean canRequeue=canRequeue(originalUnits.get(row.getQueueUnitId()),stamp);
                if(blamed!=null&&(row.getPlayerId()==culprit||!row.getQueueUnitId().isEmpty()&&row.getQueueUnitId().equals(blamed.getQueueUnitId())))canRequeue=false;
                if (!success && f.getRequeueOnFailure()&&canRequeue) next.setState(1).setFormationId(0).setSelectedRegion(0).setNotBeforeMs(stamp+1000);
                db.updateByPk(c,next.build());after.add(next.build());
            }
            units.finished(c,f,after,success,stamp,culprit);
            var finished=f.toBuilder().setState(success ? 4 : 5);
            if(success)finished.setRetryMs(recoverAt(f));
            db.updateByPk(c,finished.build());
            if(!success){releaseTournament(c,f,false,culprit);releaseRanked(c,f,false,stamp);}
            return finished.build();
        });
    }

    /** 固定执行端已明确返回 BATTLE_CREATION_ABORTED（房间未建且墓碑生效）：不等截止就作废，可回队的单位回队。要求仍持有工作租约。 */
    public GlobalFormationRow abortConfirmedNoRoom(GlobalFormationRow work) {
        long battle=work.getBattleId();boolean[] written={false};
        var ended=tx(c->{
            written[0]=false;
            var scope=lockForAbort(c,battle);var terminal=scope.terminal();
            if(terminal==null||!terminal.getPlacementOperationId().equals(work.getOperationId())||!terminal.getTargetInstanceId().equals(work.getInstanceId()))
                throw new SecurityException("the battle to abort is not the original operation or instance");
            if(terminal.getTerminalDecision()==1)throw new IllegalStateException("the battle already completed; it cannot be aborted");
            if(terminal.getTerminalDecision()==2)return scope.formation();
            requireAdoptedV1(terminal);
            requireWork(c,scope.formation(),work);
            written[0]=true;return abortInTx(c,scope,true,now(c),com.game.match.metrics.MatchMetrics.TerminalAbort.NO_ROOM);
        });
        if(written[0])observeAbort(battle,com.game.match.metrics.MatchMetrics.TerminalAbort.NO_ROOM,DeadlineAbort.Evidence.NO_ROOM);
        return ended;
    }
    private static void requireUncreated(GlobalFormationRow original,GlobalFormationRow work,boolean hasCompletion){
        if(!original.getOperationId().equals(work.getOperationId())||!original.getInstanceId().equals(work.getInstanceId())
                ||!original.getMembersList().equals(work.getMembersList())||!original.getCreateRequest().isEmpty()||hasCompletion)
            throw new SecurityException("无发房出口必须核同一成局原件为空且没有终局来源");
    }
    public void releaseReady(long player, String ticket, long battle) {
        tx(c -> { var original=db.findOneByPk(c,GlobalTicketRow.newBuilder().setPlayerId(player).build()).orElseThrow();
            owner(c,player,original.getOwnerAccount(),original.getOwnerRevision());var row=locked(c,player);
            var terminal=db.findOneByPk(c,com.game.match.completion.pb.BattleCompletionRow.newBuilder().setBattleId(battle).build());
            if(terminal.isPresent()&&terminal.get().getOutcomeProtocolVersion()==1&&terminal.get().getTerminalDecision()!=2) {
                var personal=db.findOneByPk(c,com.game.match.completion.pb.BattlePlayerCompletionRow.newBuilder().setBattleId(battle).setPlayerId(player).build());
                if(terminal.get().getTerminalDecision()!=1||personal.isEmpty()||!personal.get().getApplied())throw new IllegalStateException("Inbox未实际APPLIED，保留ready占用");
            }
            if(row.getState()==3 && row.getFormationId()==battle && row.getTicket().equals(ticket))
            db.updateByPk(c,row.toBuilder().setState(4).build()); return null; });
    }
}
