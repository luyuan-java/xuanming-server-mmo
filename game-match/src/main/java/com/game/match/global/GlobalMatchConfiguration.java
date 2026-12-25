package com.game.match.global;

import com.alibaba.druid.pool.DruidDataSource;
import com.game.api.BattleNodeService;
import com.game.api.proto.BattleNodeInfo;
import com.game.common.RunMode;
import com.game.discovery.NodeDirectory;
import com.game.match.MatchProperties;
import com.game.match.dispatch.*;
import com.game.match.gather.*;
import com.game.match.id.MatchIds;
import com.game.match.port.*;
import com.game.match.rating.RatingReader;
import com.game.proto.match.*;
import java.util.ArrayList;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods=false)
@EnableConfigurationProperties({GlobalMatchProperties.class,GlobalRankProperties.class})
public class GlobalMatchConfiguration {
    // BPP 创建早于属性占位符处理器，直接从 Environment 读取，不能在这里注入 @Value。
    @Bean static BeanPostProcessor globalConnectionPolicy(Environment environment){return new ConnectionPolicy(
            environment.getProperty("game.match.global.require-ti-db",Boolean.class,true));}
    private static final class ConnectionPolicy implements BeanPostProcessor,Ordered {
        private final boolean required;ConnectionPolicy(boolean required){this.required=required;}
        public int getOrder(){return Ordered.LOWEST_PRECEDENCE;}
        public Object postProcessBeforeInitialization(Object bean,String name){
            if(!required||!(bean instanceof DataSource))return bean;
            if(!(bean instanceof DruidDataSource pool)||pool.isInited())throw new IllegalStateException("全球匹配强读策略必须先于 Druid 初始化");
            var statements=pool.getConnectionInitSqls()==null?new ArrayList<String>():new ArrayList<>(pool.getConnectionInitSqls());
            statements.add("SET SESSION tidb_snapshot='',tidb_read_staleness=0,tidb_low_resolution_tso=OFF,tidb_read_consistency='strict',tidb_replica_read='leader',tidb_txn_mode='pessimistic',transaction_isolation='READ-COMMITTED',sql_mode=CONCAT(@@SESSION.sql_mode,',STRICT_TRANS_TABLES'),innodb_lock_wait_timeout=3");
            pool.setConnectionInitSqls(statements);return bean;
        }
    }
    @Bean Object globalProductionGate(GlobalMatchProperties props,@Value("${game.run-mode:prod}")String mode){
        if(RunMode.parse(mode)==RunMode.PROD&&!props.requireTiDb())
            throw new IllegalStateException("production matching requires strong TiDB reads: game.match.global.require-ti-db must be true");return new Object();}
    /** 合过服的两个区算同一个区，撮合范围按它解析；启动时读不到就起不来。 */
    @Bean(destroyMethod="close")
    com.game.discovery.zone.MergedZoneCache mergedZoneCache(DataSource source,io.micrometer.core.instrument.MeterRegistry meters){
        return new com.game.discovery.zone.MergedZoneCache(source,meters);}
    @Bean
    MatchScope matchScope(GlobalMatchProperties config,com.game.table.ConfigTables matchConfigTables){
        return new MatchScope(matchConfigTables.zoneGroup().all(),config.scopeGroupSeconds()*1000L,config.scopeGlobalSeconds()*1000L);}
    @Bean
    GlobalMatchStore globalMatchStore(DataSource source,GlobalMatchProperties config,MatchProperties properties,
            com.game.match.rating.RatingConfiguration.SchemaReady matchRatingSchema,com.game.match.metrics.MatchMetrics metrics,
            com.game.match.ranked.PlayModeCatalog playModes,MatchScope scope,com.game.discovery.zone.MergedZoneCache mergedZones,
            ObjectProvider<com.game.match.tournament.TournamentStore> tournamentStore,ObjectProvider<com.game.match.ranked.RankedStore> rankedStore,
            com.game.discovery.workshard.RedisWorkShardMembership workShard)throws java.sql.SQLException{
        return new GlobalMatchStore(source,config,properties).withScope(scope,mergedZones::current).withMetrics(metrics).withBattleSeconds(playModes::battleSeconds)
                .withTournamentStore(tournamentStore.getIfAvailable()).withRanked(rankedStore.getIfAvailable()).withWorkShard(workShard.membership());}
    /** 人工处置滞留成局的入口；环境名与密钥都配了才开。 */
    @Bean
    StrandedFormationOps strandedFormationOps(GlobalMatchStore store,Environment environment,com.game.match.MatchInstance instance,
            io.micrometer.core.instrument.MeterRegistry meters,@Value("${game.match.manual-resolution.environment:}")String target,
            @Value("${game.match.manual-resolution.allow-unapproved:false}")boolean allowUnapproved,@Value("${game.run-mode:prod}")String mode){
        return new StrandedFormationOps(store,target,environment.getProperty(com.game.api.MatchInternalService.STRANDED_SECRET_ENV),allowUnapproved,
                RunMode.parse(mode),environment.getProperty("HOSTNAME",instance.id()),meters,System::currentTimeMillis);}
    @Bean(initMethod="start",destroyMethod="close")
    com.game.discovery.workshard.RedisWorkShardMembership matchWorkShardMembership(
            org.redisson.api.RedissonClient redis, com.game.discovery.RedisKeys keys,
            com.game.match.MatchInstance instance,
            ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meters){
        var membership = new com.game.discovery.workshard.RedisWorkShardMembership(
                redis, keys, com.game.discovery.NodeTypes.MATCH, 0, instance.id());
        var registry = meters.getIfAvailable();
        if (registry != null) {
            com.game.discovery.workshard.LoopLivenessMeters.bindOwnedShards(registry, "match", "match_terminal_result", membership.membership());
            com.game.discovery.workshard.LoopLivenessMeters.bindOwnedShards(registry, "match", "match_terminal_player", membership.membership());
            com.game.discovery.workshard.LoopLivenessMeters.bindOwnedShards(registry, "match", "match_rank_removal", membership.membership());
            com.game.discovery.workshard.LoopLivenessMeters.bindOwnedShards(registry, "match", "match_formation", membership.membership());
            com.game.discovery.workshard.LoopLivenessMeters.bindOwnedShards(registry, "match", "match_ready_ticket", membership.membership());
        }
        return membership;
    }
    @Bean(initMethod="start",destroyMethod="close")
    MatchRetentionPurge matchRetentionPurge(DataSource source,GlobalMatchStore schema,com.game.match.metrics.MatchMetrics metrics,
            com.game.discovery.workshard.RedisWorkShardMembership workShard,io.micrometer.core.instrument.MeterRegistry meters){
        var purge=new MatchRetentionPurge(source,workShard.membership(),metrics);
        com.game.discovery.workshard.LoopLivenessMeters.bind(meters,purge.liveness());return purge;}
    @Bean(initMethod="start",destroyMethod="close")
    RatingRankOutbox ratingRankOutbox(DataSource source,GlobalRankProperties config,GlobalMatchStore schema,
            ObjectProvider<com.game.match.ranked.RankedStore> rankedStore,
            ObjectProvider<com.game.match.metrics.MatchMetrics> matchMetrics,
            ObjectProvider<com.game.discovery.workshard.RedisWorkShardMembership> workShard,
            ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meters){
        var outbox = new RatingRankOutbox(source,config)
                .withRankedStore(rankedStore.getIfAvailable())
                .withMetrics(matchMetrics.getIfAvailable());
        var shards = workShard.getIfAvailable();
        if (shards != null) {
            outbox.withWorkShard(shards.membership());
        }
        var live = new com.game.common.workshard.LoopLiveness("match", "rank_outbox", 300L, System::currentTimeMillis);
        var registry = meters.getIfAvailable();
        if (registry != null) {
            com.game.discovery.workshard.LoopLivenessMeters.bind(registry, live);
        }
        return outbox.withLiveness(live);}
    @Bean(initMethod="start",destroyMethod="close")
    GlobalMatchService globalMatchService(GlobalMatchStore store,GlobalMatchProperties config,MatchProperties props,NodeDirectory<BattleNodeInfo> directory,
            MatchIds ids,RatingReader ratings,ScenePreparer scenes,NodeCalls<BattleNodeService> calls,PlayerStatusReader players,GatherHooks hooks,
            com.game.match.spectate.SqlSpectateStore spectators,com.game.match.metrics.MatchMetrics metrics,
            ObjectProvider<com.game.match.script.BattleScriptResolver> scriptResolver,
            ObjectProvider<com.game.match.ranked.RankedStore> rankedStore,
            ObjectProvider<com.game.match.ranked.RankedTables> rankedTables,
            ObjectProvider<com.game.match.tournament.TournamentStore> tournamentStore,
            com.game.match.ranked.PlayModeCatalog playModes,com.game.table.ConfigTables matchConfigTables,
            MatchScope scope,com.game.discovery.zone.MergedZoneCache mergedZones,
            @Value("${game.match.global.battle-pod-namespace:}")String battlePodNamespace,
            ObjectProvider<com.game.match.jianghu.JianghuDuelService> duels,
            ObjectProvider<com.game.discovery.workshard.RedisWorkShardMembership> workShard,
            ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meters){
        var svc = new GlobalMatchService(store,config,props,directory,ids,ratings,scenes,calls,players,hooks)
                .withScope(scope,mergedZones::current).withSpectators(spectators).withMetrics(metrics)
                .withBattleScriptResolver(scriptResolver.getIfAvailable())
                .withRanked(rankedStore.getIfAvailable(),rankedTables.getIfAvailable())
                .withTournamentStore(tournamentStore.getIfAvailable())
                .withPlayModes(playModes)
                .withDuelStarted((battle, duel) -> duels.ifAvailable(service -> service.publishDuelStarted(battle, duel)))
                .withDuelFees(duel -> com.game.match.jianghu.JianghuDuelService.prepareFee(matchConfigTables.jianghuRule().find(1).orElse(null), duel));
        BattlePods.inCluster(System.getenv(), battlePodNamespace).ifPresent(svc::withPodLookup);
        store.bindDeadlineProbe(svc::deadlineEvidence);
        var shards = workShard.getIfAvailable();
        if (shards != null) {
            svc.withWorkShard(shards.membership());
        }
        var live = new com.game.common.workshard.LoopLiveness("match", "global_match_round", 60L, System::currentTimeMillis);
        var registry = meters.getIfAvailable();
        if (registry != null) {
            com.game.discovery.workshard.LoopLivenessMeters.bind(registry, live);
        }
        return svc.withLiveness(live);}
}
