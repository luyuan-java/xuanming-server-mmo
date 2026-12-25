package com.game.match.rating;

import com.game.audit.BattleResultTopics;
import com.game.audit.KafkaTopicAdmin;
import com.game.audit.lag.ConsumerGroupProbe;
import com.game.audit.lag.GroupOffsetSnapshot;
import com.game.audit.lag.KafkaGroupOffsetReader;
import com.game.common.KafkaNames;
import com.game.match.MatchInstance;
import com.game.match.MatchProperties;
import com.game.match.MatchTables;
import com.game.match.id.MatchIds;
import com.game.match.metrics.MatchMetrics;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 评分与结果回流的装配（match-spec §5、§9.8）。对别的包只提供一个接口：{@link RatingReader}（排队入队读分、5V5 分队重读）。
 *
 * <p><b>启动</b>（顺序由 bean 依赖链钉住；任一步失败拒启）：
 * <ol>
 *   <li>核对本服务的全部表（启动第 6 步，{@link #matchRatingSchema}）：排在发号租约之后（以 {@link MatchIds} 为参数）、Dubbo 导出之前（上下文刷新完成后才导出）；</li>
 *   <li>存储、读口（{@code match-db} 线程池）、保留期清理线程；</li>
 *   <li>结果消费（启动第 9 步，{@link BattleResultIngest}）：topic 分区数与契约不符拒启；Kafka 不可达照常启动、后台重试。
 *       {@link BattleResultIngest} 自己不带生命周期：它以进程的评分消费启停口 {@code lifecycle.ResultConsumerControl} 的身份交给
 *       {@code MatchLifecycle}，在 Dubbo 导出、凑单启动之后才被启动。</li>
 * </ol>
 * <b>停机</b>：结果消费由 {@code MatchLifecycle} 在等完在途 gather 之后停（{@code SmartLifecycle} 先于一切 bean 销毁），然后 Spring 按依赖逆序
 * 销毁清理线程、读口线程池，最后才关数据源。
 */
@Configuration(proxyBeanMethods = false)
public class RatingConfiguration {
    @Bean(name="matchMaintenanceConsumerStopped")
    public java.util.function.BooleanSupplier maintenanceConsumerStopped(BattleResultIngest ingest){return ingest::maintenanceStopped;}
    @Bean(name="matchMaintenanceConsumerFrontier")
    public BattleResultConsumer.ReadinessControl maintenanceConsumerFrontier(BattleResultIngest ingest){return ingest.maintenanceControl();}

    private static final Logger log = LoggerFactory.getLogger(RatingConfiguration.class);

    /** 匹配服务的全部表已核对过的标记；依赖它的 bean 一定排在核对之后。 */
    public record SchemaReady() {
    }

    /**
     * 启动第 6 步：只读核对 {@link MatchTables} 登记的全部表，与声明不一致即启动失败；表由发布步骤 {@code --migrate} 建。
     * 上下文里若有 {@link MatchRatingTables.SchemaSync} bean 就用它（只有不连 MySQL 的测试会提供）。
     * {@code matchIds} 参数只为保证「占到发号租约之后才碰库」。
     */
    @Bean
    public SchemaReady matchRatingSchema(DataSource dataSource, ObjectProvider<MatchRatingTables.SchemaSync> schemaSync, MatchIds matchIds)
            throws SQLException {
        schemaSync.getIfAvailable(() -> MatchTables::verify).sync(dataSource);
        log.info("match schema verified");
        return new SchemaReady();
    }

    @Bean
    public RatingStore ratingStore(DataSource dataSource,MatchMetrics metrics,SchemaReady matchRatingSchema,
            com.game.match.ranked.RankedTables tables,
            ObjectProvider<com.game.match.global.RatingRankOutbox> outbox,
            ObjectProvider<com.game.match.ranked.RankedStore> rankedStore,
            ObjectProvider<com.game.match.tournament.TournamentStore> tournamentStore,
            ObjectProvider<com.game.match.jianghu.JianghuDuelService> jianghuDuelService){
        return new RatingStore(RatingStore.connections(dataSource),tables.playModes()::roundLimit,
                metrics,System::currentTimeMillis)
                .withCommitHook(outbox.getIfAvailable())
                .withRoleLock(RatingStore::lockRoles)
                .withRankedStore(rankedStore.getIfAvailable())
                .withTournamentStore(tournamentStore.getIfAvailable())
                .withJianghuDuelService(jianghuDuelService.getIfAvailable());}

    /** 读评分（{@link RatingReader} 的唯一实现）：自带 {@code match-db} 线程池，失败回落 1500。 */
    @Bean(destroyMethod = "close")
    public JdbcRatingReader ratingReader(RatingStore ratingStore) {
        return new JdbcRatingReader(ratingStore);
    }

    /** 入账标记的保留期清理（每小时一轮，保留 {@link RatingCleanup#RETENTION}）。{@code game.match.rating.enabled = false} 时也照常清。 */
    @Bean(initMethod = "start", destroyMethod = "close")
    public RatingCleanup ratingCleanup(RatingStore ratingStore, MatchMetrics metrics, ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meters) {
        var cleanup = new RatingCleanup(ratingStore, System::currentTimeMillis).withMetrics(metrics);
        meters.ifAvailable(registry -> com.game.discovery.workshard.LoopLivenessMeters.bind(registry, cleanup.liveness()));
        return cleanup;
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="game.match.global.enabled",havingValue="true")
    public BattleCompletionStore battleCompletionStore(DataSource source, SchemaReady matchRatingSchema) {
        return new BattleCompletionStore(source);
    }

    @Bean(destroyMethod="destroy")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="game.match.global.enabled",havingValue="true")
    public org.apache.dubbo.config.ReferenceConfig<com.game.api.PlayerInboxService> matchBattleInboxClient(
            @org.springframework.beans.factory.annotation.Value("${game.dubbo.inbox-url:}")String url) {
        if(url==null||url.isBlank())throw new IllegalStateException("永久终局恢复需要显式Inbox内部RPC地址");
        var reference=new org.apache.dubbo.config.ReferenceConfig<com.game.api.PlayerInboxService>();
        reference.setInterface(com.game.api.PlayerInboxService.class);reference.setGroup(com.game.api.DubboGroups.INBOX);
        reference.setUrl(url);reference.setRetries(0);reference.setTimeout(3000);reference.setCheck(false);
        reference.setParameters(com.game.api.rpc.DubboReconnectParameters.asMap());return reference;
    }

    @Bean(destroyMethod="close")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="game.match.global.enabled",havingValue="true")
    public OutcomePublisher battleOutcomePublisher(MatchProperties props,KafkaNames names,MatchInstance instance) {
        return new OutcomePublisher(props,names,instance.id());
    }

    @Bean(initMethod="start",destroyMethod="close")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="game.match.global.enabled",havingValue="true")
    public BattleCompletionReplay battleCompletionReplay(BattleCompletionStore source,com.game.match.global.GlobalMatchStore formations,OutcomePublisher publisher,
            @org.springframework.beans.factory.annotation.Qualifier("matchBattleInboxClient")
            org.apache.dubbo.config.ReferenceConfig<com.game.api.PlayerInboxService> inbox, MatchMetrics metrics,
            ObjectProvider<com.game.discovery.workshard.RedisWorkShardMembership> workShard,
            com.game.match.gather.GatherHooks hooks,
            ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meters, org.springframework.core.env.Environment env) {
        String inboxSecret = System.getenv(com.game.api.PlayerInboxService.BATTLE_SECRET_ENV);
        if (inboxSecret == null || inboxSecret.isBlank()) {
            throw new IllegalStateException("缺少环境变量 " + com.game.api.PlayerInboxService.BATTLE_SECRET_ENV
                    + "（全球终局回放投递收件箱的签名密钥），拒绝启动");
        }
        var replay = new BattleCompletionReplay(source,formations,inbox.get(),publisher,
                inboxSecret,System::currentTimeMillis,metrics)
                .withOutboxTuning(env.getProperty("game.match.outcome-outbox.batch",Integer.class,8),
                        env.getProperty("game.match.outcome-outbox.interval-ms",Long.class,500L))
                .withBattleEnded(hooks::onEnded);
        var shards = workShard.getIfAvailable();
        if (shards != null) {
            replay.withWorkShard(shards.membership());
        }
        var live = new com.game.common.workshard.LoopLiveness("match", "terminal_replay", 300L, System::currentTimeMillis);
        var deadlines = new com.game.common.workshard.LoopLiveness("match", "deadline_recovery", 300L, System::currentTimeMillis);
        var registry = meters.getIfAvailable();
        if (registry != null) {
            com.game.discovery.workshard.LoopLivenessMeters.bind(registry, live);
            com.game.discovery.workshard.LoopLivenessMeters.bind(registry, deadlines);
        }
        return replay.withLiveness(live).withDeadlineLiveness(deadlines);
    }

    /** COMPLETE同TX留下的全局去向，和个人Inbox投递独立；仅原字节的RF3/all ACK后标记已投。 */
    static final class OutcomePublisher implements BattleCompletionReplay.Results,AutoCloseable {
        private final org.apache.kafka.clients.producer.Producer<String,byte[]> producer;
        private final String topic;
        OutcomePublisher(MatchProperties props,KafkaNames names,String instance) {
            var kafka=props.kafka();var topics=new BattleResultTopics(names);
            String client=names.matchRatingClientId(instance)+"-terminal";
            try(var admin=new KafkaTopicAdmin(kafka.bootstrapServers(),client+"-admin")) {
                topics.ensureDurable(admin,kafka.topicGeneration(),com.game.audit.AuditTopicInitializer.Mode.CREATE_AND_VERIFY,
                        kafka.replicationFactor(),kafka.initTimeout());
            }
            this.topic=topics.name(kafka.topicGeneration());
            var config=new java.util.Properties();
            config.put("bootstrap.servers",kafka.bootstrapServers());config.put("client.id",client);
            config.put("key.serializer",org.apache.kafka.common.serialization.StringSerializer.class.getName());
            config.put("value.serializer",org.apache.kafka.common.serialization.ByteArraySerializer.class.getName());
            config.put("acks","all");config.put("enable.idempotence","true");config.put("max.in.flight.requests.per.connection","1");
            config.put("max.block.ms","3000");config.put("request.timeout.ms","3000");config.put("delivery.timeout.ms","10000");
            this.producer=new org.apache.kafka.clients.producer.KafkaProducer<>(config);
        }
        @Override public java.util.concurrent.CompletableFuture<Void> publish(com.game.proto.contracts.kafka.BattleResultEvent event,
                com.google.protobuf.ByteString original) {
            var result=new java.util.concurrent.CompletableFuture<Void>();
            var parent = com.game.common.trace.TraceContext.current();
            var producerSpan = parent != null ? parent.newChild() : com.game.common.trace.TraceContext.newRoot();
            long startNano = System.currentTimeMillis() * 1_000_000L;
            var record = new org.apache.kafka.clients.producer.ProducerRecord<>(topic,
                    BattleResultTopics.key(event.getBattleId()), original.toByteArray());
            record.headers().add(com.game.common.trace.TraceContext.TRACEPARENT_HEADER,
                    producerSpan.toTraceparent().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            try{producer.send(record,(metadata,error)->{
                com.game.common.trace.OtlpHttpSpanExporter.recordGlobal(new com.game.common.trace.OtlpHttpSpanExporter.SpanRecord(
                        producerSpan.traceId(), producerSpan.spanId(), producerSpan.parentSpanId(),
                        topic, com.game.common.trace.OtlpHttpSpanExporter.SpanKind.PRODUCER,
                        startNano, System.currentTimeMillis() * 1_000_000L,
                        error != null, error == null ? "" : error.getClass().getSimpleName(),
                        java.util.Map.of("messaging.system", "kafka")));
                if(error==null)result.complete(null);else result.completeExceptionally(error);
            });}
            catch(RuntimeException failure){
                com.game.common.trace.OtlpHttpSpanExporter.recordGlobal(new com.game.common.trace.OtlpHttpSpanExporter.SpanRecord(
                        producerSpan.traceId(), producerSpan.spanId(), producerSpan.parentSpanId(),
                        topic, com.game.common.trace.OtlpHttpSpanExporter.SpanKind.PRODUCER,
                        startNano, System.currentTimeMillis() * 1_000_000L,
                        true, failure.getClass().getSimpleName(),
                        java.util.Map.of("messaging.system", "kafka")));
                result.completeExceptionally(failure);
            }return result;
        }
        @Override public void close(){producer.close(java.time.Duration.ofSeconds(5));}
    }

    /**
     * 对局结果的消费：全球模式下关闭评分仍持续归档来源；显式旧兼容模式关闭评分才停止消费。
     * 只建对象、不启动：它实现 {@code lifecycle.ResultConsumerControl}，启停由 {@code MatchLifecycle} 调它的 {@code start()} / {@code stop()}
     * （启动第 9 步；停机时在等完在途 gather 之后）。上下文里不许有第二个 {@code ResultConsumerControl}。
     * topic、消费组缺省值与两个 client.id 都由注入的 {@link KafkaNames} 给出（带部署命名空间前缀，见 {@link #kafkaIds}）。
     */
    @Bean
    public BattleResultIngest battleResultIngest(MatchProperties props, RatingStore ratingStore, MatchMetrics metrics, MatchInstance instance,
                                                 KafkaNames kafkaNames,@org.springframework.beans.factory.annotation.Value("${game.match.global.enabled:false}")boolean global,
                                                 ObjectProvider<BattleCompletionStore> sources, com.game.match.gather.GatherHooks hooks) {
        MatchProperties.Kafka kafka = props.kafka();
        MatchProperties.Rating rating = props.rating();
        RatingKafkaIds ids = kafkaIds(rating, kafkaNames, instance.id());
        // 消费组全服只有一个，金丝雀副本不加入
        boolean consumes = com.game.common.release.ReleaseTrack.fromEnv().runsGlobalBackgroundWork();
        BattleResultIngest.Settings settings = new BattleResultIngest.Settings(rating.enabled() && consumes, kafka.topicGeneration(),
                kafka.replicationFactor(), kafka.initTimeout(), global && consumes);
        BattleResultConsumer.Handler handler=global
                ? sourceHandler(sources.getObject(),rating.enabled(),ratingStore::apply) : event -> {
                    ratingStore.apply(event);
                    // 全球模式的散场由终局投递告诉观战；本地模式没有那一步，在这里说
                    Thread.startVirtualThread(() -> hooks.onEnded(event.getBattleId()));
                };
        BattleResultIngest ingest = new BattleResultIngest(settings, new BattleResultTopics(kafkaNames),
                () -> new KafkaTopicAdmin(kafka.bootstrapServers(), ids.adminClientId()),
                BattleResultIngest.kafkaConsumers(kafka.bootstrapServers(), ids.group(), ids.clientId()),
                handler, metrics).withReadinessAdmin(()->org.apache.kafka.clients.admin.Admin.create(java.util.Map.of("bootstrap.servers",kafka.bootstrapServers(),"client.id",ids.adminClientId()+"-readiness")));
        ingest.requireDurableTopicBeforeAdmission();
        log.info("[rating] battle result ingest enabled={} topic={} group={}", rating.enabled(), ingest.topic(), ids.group());
        if (!ids.group().startsWith(kafkaNames.prefix())) {
            log.warn("对局结果的消费组 {} 不以部署命名空间前缀 {} 开头：与共用同一 Kafka 的别的部署同名时会互相触发重平衡，将来按前缀配 ACL 时会授权失败",
                    ids.group(), kafkaNames.prefix());
        }
        return ingest;
    }

    /** 评分消费组的积压、停滞与保留缺口：另起线程直接问 broker，消费线程停了、停在缺口上也照样报。不消费的副本没有目标可报。 */
    @Bean
    public ConsumerGroupProbe ratingGroupProbe(MatchProperties props, KafkaNames kafkaNames, MatchInstance instance, BattleResultIngest ingest,
                                               io.micrometer.core.instrument.MeterRegistry meters) {
        var target = new GroupOffsetSnapshot.Target("match_rating", ingest.topic(), props.kafka().topicGeneration(),
                kafkaIds(props.rating(), kafkaNames, instance.id()).group(), BattleResultTopics.PARTITIONS);
        var timing = ConsumerGroupProbe.Timing.DEFAULT;
        return new ConsumerGroupProbe("rating-group-probe", ingest.consumes() ? List.of(target) : List.of(), timing,
                KafkaGroupOffsetReader.supplier(props.kafka().bootstrapServers(), kafkaNames.matchRatingClientId("probe"), timing.timeout()),
                Clock.systemUTC(), meters);
    }

    /** 来源先归档，评分随后可选执行；两笔均成功才允许消费循环提交。 */
    static BattleResultConsumer.SourceHandler sourceHandler(BattleCompletionStore source,boolean ratingEnabled,
                                                           BattleResultConsumer.Handler rating) {
        return received -> {
            source.archive(received);
            if(ratingEnabled)rating.handle(received.event());
        };
    }

    /**
     * 评分消费用到的 Kafka 名字。
     *
     * @param group         实际生效的消费组：配了 {@code game.match.rating.consumer-group} 用配置值，没配用 {@code <ns>-match-rating}
     * @param clientId      消费者的 client.id：{@code <ns>-match-rating-<实例 id>}
     * @param adminClientId 核对对局结果 topic 用的 admin 客户端的 client.id：{@code <ns>-match-admin}
     */
    record RatingKafkaIds(String group, String clientId, String adminClientId) {
    }

    /**
     * 由配置与注入的 {@link KafkaNames} 算出评分消费的 Kafka 名字（纯函数）。缺省命名空间、没配消费组时即 {@code game-match-rating} /
     * {@code game-match-rating-<实例 id>} / {@code game-match-admin}，与引入命名空间之前逐字节相同。
     */
    static RatingKafkaIds kafkaIds(MatchProperties.Rating rating, KafkaNames kafkaNames, String instanceId) {
        String group = rating.consumerGroup() != null ? rating.consumerGroup() : kafkaNames.matchRatingGroup();
        return new RatingKafkaIds(group, kafkaNames.matchRatingClientId(instanceId), kafkaNames.matchAdminClientId());
    }
}
