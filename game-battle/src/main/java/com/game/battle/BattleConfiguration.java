package com.game.battle;

import com.game.audit.AuditTopicContractException;
import com.game.audit.BattleResultTopics;
import com.game.battle.BattleTables.RowReport;
import com.game.battle.admin.BattleAdminAuthFilter;
import com.game.battle.admin.DevBattleBackend;
import com.game.battle.admin.DevRoutingResolver;
import com.game.battle.admission.AdmissionGate;
import com.game.battle.engine.TableBattleData;
import com.game.battle.metrics.BattleMetrics;
import com.game.battle.port.ActivityResultSink;
import com.game.battle.port.BattleResultSink;
import com.game.battle.port.SceneBattleEvents;
import com.game.battle.port.SettlementSink;
import com.game.battle.port.kafka.BattleResultProperties;
import com.game.battle.port.kafka.KafkaBattleResultSink;
import com.game.battle.port.scene.SceneTransport;
import com.game.battle.port.scene.SceneTransportProperties;
import com.game.battle.outbox.OutboxMetrics;
import com.game.discovery.RedisKeys;
import com.game.discovery.RedisProperties;
import org.springframework.beans.factory.ObjectProvider;
import com.game.battle.protocol.BattleMessageIds;
import com.game.battle.push.LobbyAnnouncer;
import com.game.battle.push.PresenceLobbyAnnouncer;
import com.game.battle.room.BattleClock;
import com.game.common.KafkaNames;
import com.game.common.RunMode;
import com.game.common.token.BattleTickets;
import com.game.common.token.DubboCallAuth;
import com.game.contract.MessageIdRegistry;
import com.game.discovery.presence.PlayerPresenceDirectory;
import com.game.discovery.presence.PlayerPushes;
import com.game.net.limit.MessageLimits;
import com.game.net.limit.TableMessageLimits;
import com.game.proto.BattleRewardConfig;
import com.game.table.ConfigTables;
import com.google.protobuf.util.JsonFormat;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * game-battle 的 Spring 装配（battle-node-spec §7.1、§7.11 第 1–3 步）：启动门禁、启动时加载一次的只读数据、指标、准入闸、出站端口与
 * {@link BattleNode}。线程（单逻辑线程 = 直连面唯一的 I/O EventLoop、调度线程、回复执行器）、租约、Dubbo 导出与直连端口都由 {@link BattleNode}
 * 在生命周期里创建和释放，不是 bean。
 *
 * <p><b>启动门禁</b>（任一不过即拒绝启动，都发生在建 bean 阶段、任何端口打开之前）：
 * <ul>
 *   <li>票据密钥 {@value #TICKET_SECRET_ENV}：缺失 / 空白任何模式拒启（§11 N5）；太短、与别的信任域相同由 main 里的
 *       {@link com.game.common.startup.ProductionGate} 判（prod 拒启、dev / test 只 WARN，Q11）；</li>
 *   <li>{@code GAME_DUBBO_SECRET} 缺失拒启（控制面提供方要验调用方 MAC）；</li>
 *   <li>prod 下 {@code game.battle.max-connections = 0} 拒启；{@code handshake-timeout} 越界、{@code table-fingerprint-mode} 写错由
 *       {@link BattleProperties} 绑定时拒启（§11 N18）；</li>
 *   <li>配表加载 / {@code TableBattleData} 构造失败拒启；四张关键战斗表为空只打 ERROR、Item 为空只打 WARN，<b>不拒启</b>（同基线）；
 *       上下行消息号缺任何一个拒启；PVE 奖励配置读不到、JSON 不合法或引用了不存在的币种 / 道具拒启。</li>
 * </ul>
 * 运行模式读 {@code game.run-mode}（{@code GAME_RUN_MODE}），不认识的值按 prod 处理并 WARN（§11 N8）。
 *
 * <p>出站端口：{@link SceneBattleEvents} / {@link SettlementSink} / {@link ActivityResultSink} 自 6.3 起是真实传输（{@link SceneTransport}）；
 * {@link BattleResultSink} 自 6.4 起是 Kafka 生产方（{@link KafkaBattleResultSink}，match-spec §5.4）。测试提供同类型的 bean 时这里的缺省实现让位
 * （{@link ConditionalOnMissingBean}）。
 *
 * <p>对局结果 topic 的启动门禁：分区数与契约不符即拒启（同样在任何端口打开之前）；Kafka 不可达<b>不</b>拒启——启动线程最多等
 * {@code game.battle.result.init-timeout}，之后结果事件写兜底日志，有事件要发时每 30 s 再核对一次。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({BattleProperties.class, SceneTransportProperties.class, BattleResultProperties.class,GlobalBattleProperties.class})
public class BattleConfiguration {

    private static final Logger log = LoggerFactory.getLogger(BattleConfiguration.class);

    /** jar 内缺省的 PVE 奖励配置：由 ContractSync 从 mmorpg {@code bin/etc/battle_rewards.json} 同步，不许手改。 */
    private static final String DEFAULT_REWARD_CONFIG = "battle_rewards.json";
    private static final int MAX_REWARD_CONFIG_BYTES = 1024 * 1024;

    /** 票据签名密钥（只从环境变量读，必填）。 */
    public static final String TICKET_SECRET_ENV = "GAME_BATTLE_TOKEN_SECRET";

    /** 运行模式（{@code game.run-mode}）；不认识的值按 prod 并告警。 */
    @Bean
    public RunMode battleRunMode(@Value("${game.run-mode:prod}") String value) {
        if (!RunMode.isRecognized(value)) {
            log.warn("game.run-mode（GAME_RUN_MODE）取值不认识，按 prod 运行（dev 管理接口回 403、启动自检按 prod 判定）: '{}'", value);
        }
        return RunMode.parse(value);
    }

    /**
     * 票据签名器（房间签票与直连面验签共用一个实例）。密钥只从环境变量读；门禁见类注释。签名用密钥原始字节（不去空白）。
     */
    @Bean
    public BattleTickets battleTickets(Environment environment) {
        String secret = environment.getProperty(TICKET_SECRET_ENV);
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException(TICKET_SECRET_ENV + " 未配置或为空白（任何运行模式都必填）");
        }
        return BattleTickets.ofUtf8(secret);
    }

    /**
     * 控制面提供方要求调用方鉴权：密钥只从环境变量 {@code GAME_DUBBO_SECRET} 读，缺失即拒启（game-api 的提供方过滤器缺密钥时导出也会失败，
     * 这里在建 bean 阶段就给出明确原因）。过滤器自己读环境变量，这个 bean 只作启动校验。
     */
    @Bean
    public DubboCallAuth battleDubboCallAuth(Environment environment) {
        return DubboCallAuth.requireFromEnvValue(environment.getProperty(DubboCallAuth.SECRET_ENV));
    }

    /** 配置表快照（加载失败拒启）。 */
    @Bean
    public ConfigTables battleConfigTables(@Value("${game.table-dir:config-data/tables}") String tableDir) {
        Path dir = Path.of(tableDir);
        ConfigTables tables = ConfigTables.load(dir);
        log.info("配置表已加载 dir={}", dir.toAbsolutePath().normalize());
        return tables;
    }

    /**
     * 启动时加载一次的只读数据（§6.4、§7.11 第 3 步）：{@code TableBattleData}（构造失败拒启）与指纹、限频表、消息号（缺号拒启）；
     * 打出七张战斗表的行数与指纹。奖励配置也只在这里读一次，改了要重启。
     */
    @Bean
    public BattleTables battleTables(ConfigTables battleConfigTables, @Value("${game.battle.reward-config-path:}") String rewardConfigPath) {
        RowReport report = RowReport.of(battleConfigTables.rowCounts());
        log.info("battle 战斗表加载完成: {}", report.summary());
        if (report.itemEmpty()) {
            log.warn("battle Item 表为空：战斗内道具一律不可用（ITEM 行动会被拒）");
        }
        if (!report.emptyCritical().isEmpty()) {
            log.error("battle 关键战斗表为空 {}：回合引擎将无法开局，请检查表数据目录（不拒绝启动，同基线）", report.emptyCritical());
        }
        BattleRewardConfig rewards = loadRewardConfig(rewardConfigPath);
        TableBattleData data;
        try {
            data = new TableBattleData(battleConfigTables, rewards);
        } catch (RuntimeException e) {
            throw new IllegalStateException("拒绝启动：战斗配表不可用（TableBattleData 构造失败）", e);
        }
        log.info("battle 战斗配表指纹: table_fingerprint={}", data.fingerprint());
        log.info("battle reward config loaded: source={} profiles={}", rewardConfigSource(rewardConfigPath), rewards.getProfilesCount());
        MessageLimits limits = TableMessageLimits.from(battleConfigTables.messageLimiter());
        BattleMessageIds ids = BattleMessageIds.resolve(MessageIdRegistry.loadFromClasspath());
        return new BattleTables(data, data.fingerprint(), limits, ids);
    }

    /**
     * 读 PVE 奖励配置（JSON，结构是契约 {@code BattleRewardConfig}）：路径为空读 jar 内缺省，否则读那个文件。读不到、空文件、超过 1 MiB、
     * JSON 不合法（含不认识的字段）都抛异常拒启；币种、道具与默认档由 {@link TableBattleData} 对着配表校验。
     */
    static BattleRewardConfig loadRewardConfig(String path) {
        try (InputStream in = path.isBlank()
                ? BattleConfiguration.class.getResourceAsStream("/" + DEFAULT_REWARD_CONFIG) : Files.newInputStream(Path.of(path))) {
            byte[] content = in.readNBytes(MAX_REWARD_CONFIG_BYTES + 1);
            if (content.length == 0 || content.length > MAX_REWARD_CONFIG_BYTES) {
                throw new IOException("file is empty or exceeds 1 MiB");
            }
            BattleRewardConfig.Builder config = BattleRewardConfig.newBuilder();
            JsonFormat.parser().merge(new String(content, StandardCharsets.UTF_8), config);
            return config.build();
        } catch (IOException e) { // JSON 不合法是 InvalidProtocolBufferException，也在这里
            throw new IllegalStateException("Battle reward config rejected: " + rewardConfigSource(path), e);
        }
    }

    private static String rewardConfigSource(String path) {
        return path.isBlank() ? "classpath:" + DEFAULT_REWARD_CONFIG : path;
    }

    /** battle 指标，注册到 actuator 提供的注册表（Prometheus 导出，§9）。 */
    @Bean
    public BattleMetrics battleMetrics(MeterRegistry meterRegistry) {
        return new BattleMetrics(meterRegistry);
    }

    /** 建房准入闸（进程唯一；{@link BattleNode} 开 / 关，控制面读）。 */
    @Bean
    public AdmissionGate battleAdmissionGate() {
        return new AdmissionGate();
    }

    /** 大厅公告 177 / 143 的 gate 回落：查在线目录取当前会话，一条 {@code GatePush{message_batch}} 保序（§7.7、Q3）。 */
    @Bean
    @ConditionalOnMissingBean(LobbyAnnouncer.class)
    public LobbyAnnouncer battleLobbyAnnouncer(RedissonClient redis, RedisKeys redisKeys, BattleMetrics battleMetrics) {
        return new PresenceLobbyAnnouncer(new PlayerPushes(redis, redisKeys, new PlayerPresenceDirectory(redis, redisKeys)), battleMetrics);
    }

    /** 观战中继帧：Redis 分片 pub/sub + 最新帧键（mmorpg battle-spectate-tiered-fanout.md §15.7），房间打开中继开关之后才有帧。 */
    @Bean
    @ConditionalOnMissingBean(com.game.battle.port.SpectateFrameSink.class)
    public com.game.battle.port.SpectateFrameSink battleSpectateFrames(RedissonClient redis, RedisKeys redisKeys, BattleMetrics battleMetrics) {
        return new com.game.battle.port.RedisSpectateFrameSink(new com.game.discovery.spectate.SpectateFrameChannel(redis, redisKeys), BattleClock.SYSTEM,
                battleMetrics);
    }

    /** battle 侧发件箱与结算投递的指标（scene-battle-spec §9）。 */
    @Bean
    public OutboxMetrics battleOutboxMetrics(MeterRegistry meterRegistry) {
        return new OutboxMetrics(meterRegistry);
    }

    /**
     * battle → scene 的真实传输（批次 6.3，scene-battle-spec §7.15–§7.17）：{@code battle-outbox} 线程、按节点直连的 {@code SceneBattleService} 客户端、
     * 定位器与 scene 目录，外加一条清扫直连客户端缓存的后台守护线程（{@code battle-scene-sweep}）。启动门禁：{@code game.battle.scene-rpc-timeout}
     * 必须大于 Redis 单条命令最坏耗时（§7.3、§10.4）。Spring 销毁它时（{@link BattleNode} 停机之后）有界排空结算发件箱、停清扫线程、销毁直连客户端。
     * {@code results} 是对局结果的发布端口：活动结果通道经它按 {@code channel=activity} 发布，普通局由房间按 {@code plain} 发布。
     */
    @Bean(destroyMethod = "close")
    public SceneTransport battleSceneTransport(RedissonClient redis, RedisKeys redisKeys, BattleMetrics battleMetrics,
                                               OutboxMetrics battleOutboxMetrics, SceneTransportProperties transportProps,
                                               ObjectProvider<RedisProperties> redisProps, BattleResultSink results) {
        RedisProperties redisSettings = redisProps.getIfAvailable(() -> new RedisProperties(null, null, null, null, null, null, null));
        transportProps.requireAbove(redisSettings.worstCaseCommandMillis());
        return new SceneTransport(redis, redisKeys, battleMetrics, battleOutboxMetrics, transportProps, results);
    }

    /** 确认事件 → scene：Dubbo {@code SceneBattleService.confirmBattle}（6.3，Q13；实例不符时回落定位器，D28）。 */
    @Bean
    @ConditionalOnMissingBean(SceneBattleEvents.class)
    public SceneBattleEvents battleSceneEvents(SceneTransport battleSceneTransport) {
        return battleSceneTransport.sceneEvents();
    }

    /** 结算 → scene：先落 Redis、后投递、未销账就有界重投（6.3 的结算发件箱）。 */
    @Bean
    @ConditionalOnMissingBean(SettlementSink.class)
    public SettlementSink battleSettlementSink(SceneTransport battleSceneTransport) {
        return battleSceneTransport.settlementSink();
    }

    /** 活动局结果：持久副本 + 发布 + 重发（6.3 的 battle 侧，Q11；消费方随 4.6）。 */
    @Bean
    @ConditionalOnMissingBean(ActivityResultSink.class)
    public ActivityResultSink battleActivityResultSink(SceneTransport battleSceneTransport) {
        return battleSceneTransport.activityResults();
    }

    /**
     * 对局结果 → Kafka（批次 6.4，match-spec §5.4；落实 battle-node-spec Q12）：普通局由房间在 {@code battle-logic} 上交来，活动局由活动结果通道在
     * {@code battle-outbox} 上交来（首发 + 重发）；发送在专用的 {@code battle-result-out} 线程上。topic {@code <ns>-battle-result-g<代次>}
     * （缺省命名空间下即 {@code game-battle-result-g<代次>}，由注入的 {@link KafkaNames} 构造 {@link BattleResultTopics} 给出），
     * 代次 {@code game.battle.result.topic-generation}（{@code GAME_BATTLE_RESULT_TOPIC_GENERATION}）必须与 game-match 一致。
     *
     * <p>第一次核对 topic 在这里（建 bean 的启动线程上）同步做：分区数与契约不符 → 拒启；Kafka 不可达 → 最多等
     * {@code game.battle.result.init-timeout}，告警后照常启动（结果事件写兜底日志，之后有事件要发时每 30 s 再核对一次）。Spring 销毁它时
     * （battle 节点停机、{@link SceneTransport} 关闭之后——后者依赖本 bean，先销毁）有界地发完队列、关生产者，没发完的写兜底日志。
     *
     * <p>{@code clients} 是测试的替换口（{@code MockProducer} + 假的 topic 管理）；生产不提供这个 bean，用真 Kafka 客户端。
     * 客户端 id 是 {@link KafkaNames#battleResultClientId}：{@code <ns>-battle-result-<通告地址>-<控制面端口>}（缺省命名空间下即
     * {@code game-battle-result-…}；admin 客户端再加 {@code -admin}），带控制面通告地址与端口，便于在 broker 日志里认出是哪个 battle 实例。
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(BattleResultSink.class)
    public KafkaBattleResultSink battleResultSink(BattleResultProperties resultProps, BattleProperties props,
                                                  @Value("${game.advertise-host}") String advertiseHost, BattleMetrics battleMetrics,
                                                  ObjectProvider<KafkaBattleResultSink.Clients> clients, KafkaNames kafkaNames,
                                                  GlobalBattleProperties global) {
        String clientId = kafkaNames.battleResultClientId(advertiseHost, props.rpcPort());
        KafkaBattleResultSink sink = new KafkaBattleResultSink(
                clients.getIfAvailable(() -> KafkaBattleResultSink.Clients.kafka(resultProps.bootstrapServers(), clientId)),
                new BattleResultTopics(kafkaNames), resultProps.topicGeneration(), resultProps.replicationFactor(),
                resultProps.initTimeout(), battleMetrics,global.enabled());
        try {
            sink.start();
        } catch (AuditTopicContractException e) {
            sink.close();
            throw new IllegalStateException("拒绝启动：" + e.getMessage(), e);
        }
        log.info("对局结果经 Kafka 发布 kafka={} topic={} client_id={} 已核对={}", resultProps.bootstrapServers(), sink.topic(), clientId,
                sink.verified());
        return sink;
    }

    /** 要 Redis / 端口 / 节点身份的部件的工厂（测试换成假实现）。 */
    @Bean
    @ConditionalOnMissingBean(BattleInfrastructure.class)
    public BattleInfrastructure battleInfrastructure(RedissonClient redis, RedisKeys redisKeys) {
        return BattleInfrastructure.production(redis, redisKeys);
    }

    /**
     * battle 节点（{@code SmartLifecycle}：Spring 在全部 bean 建好之后启动它）。{@code battleDubboCallAuth} 只为保证 Dubbo 密钥门禁先过。
     */
    @Bean(destroyMethod="destroy")
    @ConditionalOnMissingBean(name="battleOutcomeClient")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="game.battle.global-match.enabled",havingValue="true")
    public org.apache.dubbo.config.ReferenceConfig<com.game.api.MatchInternalService> battleOutcomeClient(
            @Value("${game.dubbo.match-url:}")String url) {
        if(url==null||url.isBlank())throw new IllegalStateException("新终局需要显式Match内部RPC地址");
        var reference=new org.apache.dubbo.config.ReferenceConfig<com.game.api.MatchInternalService>();
        reference.setInterface(com.game.api.MatchInternalService.class);reference.setGroup(com.game.api.DubboGroups.MATCH);
        reference.setUrl(url);reference.setRetries(0);reference.setTimeout(3000);reference.setCheck(false);
        reference.setParameters(com.game.api.rpc.DubboReconnectParameters.asMap());return reference;
    }

    @Bean
    public BattleNode battleNode(BattleProperties props, RunMode battleRunMode, @Value("${game.advertise-host}") String advertiseHost,
                                 BattleTables battleTables, BattleTickets battleTickets, LobbyAnnouncer lobby,
                                 SceneBattleEvents sceneEvents, SettlementSink settlements, ActivityResultSink activityResults,
                                 BattleResultSink results, com.game.battle.port.SpectateFrameSink spectateFrames, AdmissionGate battleAdmissionGate, BattleMetrics battleMetrics,
                                 BattleInfrastructure battleInfrastructure, DubboCallAuth battleDubboCallAuth,GlobalBattleProperties global,
                                 @org.springframework.beans.factory.annotation.Qualifier("battleOutcomeClient")
                                 ObjectProvider<org.apache.dubbo.config.ReferenceConfig<com.game.api.MatchInternalService>> outcomeClient,
                                 @Value("${MMORPG_MATCH_OUTCOME_SECRET_BATTLE:}") String outcomeSecret,
                                 @Value("${" + BattleFaultPoint.PROPERTY + ":}") String faultPoint) {
        props.requireAllowedIn(battleRunMode);
        if(battleRunMode==RunMode.PROD&&!global.enabled())throw new IllegalStateException("生产 battle 必须启用全球机房与探测门禁");
        if(global.enabled())results=new SignedOutcomeSink(results,outcomeClient.getObject().get(),
                outcomeSecret);
        return new BattleNode(props, battleRunMode, advertiseHost, battleTables, battleTickets,
                new OutboundPorts(lobby, sceneEvents, settlements, activityResults, results, spectateFrames), battleAdmissionGate, battleMetrics,
                BattleClock.SYSTEM, battleInfrastructure).withGlobal(global)
                .withFaultPoint(BattleFaultPoint.resolve(faultPoint, battleRunMode));
    }

    /** 仅装配协议转换；旧Kafka发布保留，新版只有验证过的SQL回执可越过终局闸。 */
    static final class SignedOutcomeSink implements BattleResultSink {
        private final BattleResultSink legacy;
        private final com.game.api.MatchInternalService match;
        private final String secret;
        private final com.game.discovery.serviceauth.ServiceCallSignatures replies;
        SignedOutcomeSink(BattleResultSink legacy,com.game.api.MatchInternalService match,String secret) {
            this.legacy=legacy;this.match=match;this.secret=secret;
            this.replies=new com.game.discovery.serviceauth.ServiceCallSignatures(java.util.Map.of("match",secret),System::currentTimeMillis);
        }
        @Override public void publish(com.game.proto.contracts.kafka.BattleResultEvent event,Channel channel){legacy.publish(event,channel);}
        @Override public java.util.concurrent.CompletableFuture<Void> publishConfirmed(com.game.proto.contracts.kafka.BattleResultEvent event,
                com.google.protobuf.ByteString original,Channel channel){return legacy.publishConfirmed(event,original,channel);}
        @Override public java.util.concurrent.CompletableFuture<com.game.proto.match.BattleOutcomeDecision> commitOutcome(
                com.game.proto.CreateBattleRequest creation,com.game.proto.contracts.kafka.BattleResultEvent event,com.google.protobuf.ByteString original) {
            return commitOutcome(creation, event, original, null);
        }
        @Override public java.util.concurrent.CompletableFuture<com.game.proto.match.BattleOutcomeDecision> commitOutcome(
                com.game.proto.CreateBattleRequest creation,com.game.proto.contracts.kafka.BattleResultEvent event,com.google.protobuf.ByteString original,
                com.game.proto.BattleReplayEnvelope replay) {
            if(creation.getOutcomeProtocolVersion()!=1||creation.getBattleId()!=event.getBattleId())
                return java.util.concurrent.CompletableFuture.failedFuture(new SecurityException("终局原建房身份不同"));
            var builder=com.game.proto.match.CommitBattleOutcomeRequest.newBuilder().setBattleId(creation.getBattleId())
                    .setPlacementOperationId(creation.getPlacementOperationId()).setTargetInstanceId(creation.getTargetInstanceId())
                    .setRawResultPayload(original);
            if(replay!=null&&creation.getRecordReplay())builder.setReplay(replay);
            var request=builder.build();
            var signed=com.game.discovery.serviceauth.ServiceCallSignatures.sign(com.game.api.MatchInternalService.OUTCOME_METHOD,
                    request,"battle",secret,System.currentTimeMillis());
            return match.commitBattleOutcome(signed).thenApply(response->{
                if(!"match".equals(replies.verify(com.game.api.MatchInternalService.OUTCOME_METHOD+"/reply",response))
                        ||!response.getRequestDigest().equals(com.game.discovery.serviceauth.ServiceCallSignatures.digest(request))
                        ||response.getDecisionValue()!=1&&response.getDecisionValue()!=2)
                    throw new SecurityException("Match终局回执未知或未绑定原全文");
                return response.getDecision();
            });
        }
    }

    /** 存活探针的一项（{@code management.endpoint.health.group.liveness}）。 */
    @Bean
    public HealthIndicator logicLoopHealthIndicator(BattleNode battleNode) {
        return () -> (battleNode.logicStalled() ? Health.down() : Health.up()).build();
    }

    // ---------------------------------------------------------------- dev / test 管理接口（§7.12）

    /** dev 管理接口经它取控制面的进程内入口（节点没在运行时为空）。 */
    @Bean
    public DevBattleBackend devBattleBackend(BattleNode battleNode) {
        return battleNode::controlPlane;
    }

    /** dev 建房 / 登记观众时补全快照路由（读在线目录、位置记录与 scene 目录；只在 Tomcat 线程上用）。 */
    @Bean
    public DevRoutingResolver devRoutingResolver(RedissonClient redis, RedisKeys redisKeys) {
        return DevRoutingResolver.redis(redis, redisKeys);
    }

    /** 只注册在 {@code /admin/*}（容器按规范路径匹配）；令牌只从环境变量 {@code GAME_ADMIN_TOKEN} 读。 */
    @Bean
    public FilterRegistrationBean<BattleAdminAuthFilter> battleAdminAuthFilter(Environment environment) {
        BattleAdminAuthFilter filter = new BattleAdminAuthFilter(environment.getProperty(BattleAdminAuthFilter.TOKEN_ENV));
        if (!filter.tokenConfigured()) {
            log.warn("运维令牌 {} 未配置：管理端口 /admin/**（含 dev 建房接口）一律 503", BattleAdminAuthFilter.TOKEN_ENV);
        }
        FilterRegistrationBean<BattleAdminAuthFilter> registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/admin/*");
        return registration;
    }
}
