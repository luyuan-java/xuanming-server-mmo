package com.game.match.rating;

import com.game.audit.AuditTopicContractException;
import com.game.audit.AuditTopicInitializer;
import com.game.audit.BattleResultTopics;
import com.game.audit.TopicAdmin;
import com.game.match.lifecycle.ResultConsumerControl;
import com.game.match.metrics.MatchMetrics;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.Properties;
import java.util.function.Supplier;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 评分回流的运行时（match-spec §5.3、§5.4、§9.8 启动第 9 步；基线 {@code msvc.go:101-134}）：核对对局结果 topic，然后起一条
 * {@value #THREAD_NAME} 线程跑 {@link BattleResultConsumer}。写法同 game-data 的 {@code DataNode}。
 *
 * <ul>
 *   <li><b>topic 的主人是 game-match</b>：{@link AuditTopicInitializer.Mode#OWN}——缺就建（3 分区）、核对分区数、把保留期校正到 7 天并读回。
 *       game-battle（生产方）只核对分区数。</li>
 *   <li><b>第一次核对在启动线程上同步做</b>：分区数与契约不符（{@link AuditTopicContractException}）直接抛出、进程拒绝启动——要升代次
 *       （{@code GAME_BATTLE_RESULT_TOPIC_GENERATION}，game-battle 与 game-match 一起改）。</li>
 *   <li><b>Kafka 不可达不拒启</b>（评分是软数据，不能拖死匹配）：最多等 {@code game.match.kafka.init-timeout} 后照常启动，后台每 30 s 重试核对，
 *       通过后再起消费者；期间排队 / 凑单照常、评分停在当前值，恢复后从已提交位点（新消费组从最早）补消费，不丢结果。</li>
 *   <li>消费循环意外退出（不是停止）：5 s 后换一个新的 KafkaConsumer 重来，没提交的记录会被重新消费。</li>
 *   <li>{@code game.match.rating.enabled = false}：全球模式仍消费并归档完整来源，只停评分；显式旧兼容模式才不消费。</li>
 * </ul>
 *
 * <p><b>启停口</b>：它就是进程的 {@link ResultConsumerControl}，只有 {@link #start()} / {@link #stop()} 两个方法，本类<b>不带任何 Spring 生命周期接口、
 * 不自己启停</b>——什么时候启、什么时候停由 {@code MatchLifecycle} 决定（规格的次序：Dubbo 导出、凑单启动之后才启；在途 gather 等完之后、
 * 数据源销毁之前才停）。
 * <ul>
 *   <li>{@link #start()}：在启动线程上调。<b>有界阻塞</b>——第一次核对至多等 {@code init-timeout}（缺省 10 s，Kafka 可达时是毫秒级）；
 *       只在 topic 与契约不符时抛（= 拒绝启动），Kafka 不可达不抛。幂等。</li>
 *   <li>{@link #stop()}：唤醒轮询、等手上这一条入账结束、等消费线程退出（至多 10 s），没提交的记录留给下次启动重放（入账按 battle_id 幂等）。
 *       幂等；没启动过也能调；不抛异常。必须在数据源销毁之前调。</li>
 * </ul>
 */
public final class BattleResultIngest implements ResultConsumerControl {

    private static final Logger log = LoggerFactory.getLogger(BattleResultIngest.class);

    static final String THREAD_NAME = "match-rating-consumer";
    static final String INIT_THREAD_NAME = "match-rating-init";
    /** Kafka 不可达时后台重试核对的间隔（同基线 30 s）。 */
    static final Duration INIT_RETRY = Duration.ofSeconds(30);
    /** 消费循环意外退出后重启的间隔。 */
    static final Duration RESTART_DELAY = Duration.ofSeconds(5);
    static final Duration POLL_TIMEOUT = Duration.ofSeconds(1);
    /** 可恢复故障的退避：1 s 起、每次翻倍、封顶 30 s。 */
    static final Duration RETRY_INITIAL = Duration.ofSeconds(1);
    static final Duration RETRY_MAX = Duration.ofSeconds(30);
    /** 一次拉取最多多少条（逐条入账、逐条提交；量很小，不需要大批）。 */
    static final int MAX_POLL_RECORDS = 32;
    private static final long JOIN_TIMEOUT_MS = 10_000;

    /**
     * 连接与开关（装配时从 {@code MatchProperties} 取）。
     *
     * @param enabled           {@code game.match.rating.enabled}
     * @param topicGeneration   topic 代次（≥ 1）
     * @param replicationFactor 新建 topic 的副本数
     * @param initTimeout       核对 / 创建 topic 一次的上限
     */
    public record Settings(boolean enabled, int topicGeneration, short replicationFactor, Duration initTimeout,boolean requireDurability) {
        public Settings(boolean enabled,int topicGeneration,short replicationFactor,Duration initTimeout){
            this(enabled,topicGeneration,replicationFactor,initTimeout,false);
        }
    }

    private final Settings settings;
    private final BattleResultTopics topics;
    private final Supplier<TopicAdmin> adminFactory;
    private final Supplier<Consumer<String, byte[]>> consumerFactory;
    private final BattleResultConsumer.Handler handler;
    private final MatchMetrics metrics;
    private final Duration initRetry;
    private final Duration restartDelay;
    private final Duration pollTimeout;
    private final String topic;

    private volatile boolean running;
    private volatile boolean durabilityVerified;
    /** 本次运行的停止信号：后台线程的等待都挂在它上面，stop() 一放就醒（不靠中断，免得打断在途的事务与消费者的关闭）。 */
    private volatile CountDownLatch stopSignal = new CountDownLatch(1);
    private volatile BattleResultConsumer loop;
    private Thread initThread;
    private volatile Thread consumerThread;

    /**
     * @param topics          对局结果 topic 的规格（由本进程注入的 {@code KafkaNames} 构造：基名 {@code <ns>-battle-result}）
     * @param adminFactory    建 topic 管理客户端（每次核对新建一个、用完关闭）
     * @param consumerFactory 建 KafkaConsumer（关自动提交、不自动重置位点；每次（重）启动消费循环新建一个，由循环关闭）
     * @param handler         入账（{@code ratingStore::apply}）
     */
    public BattleResultIngest(Settings settings, BattleResultTopics topics, Supplier<TopicAdmin> adminFactory,
                              Supplier<Consumer<String, byte[]>> consumerFactory, BattleResultConsumer.Handler handler, MatchMetrics metrics) {
        this(settings, topics, adminFactory, consumerFactory, handler, metrics, INIT_RETRY, RESTART_DELAY, POLL_TIMEOUT);
    }

    BattleResultIngest(Settings settings, BattleResultTopics topics, Supplier<TopicAdmin> adminFactory,
                       Supplier<Consumer<String, byte[]>> consumerFactory, BattleResultConsumer.Handler handler, MatchMetrics metrics,
                       Duration initRetry, Duration restartDelay, Duration pollTimeout) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.topics = Objects.requireNonNull(topics, "topics");
        this.adminFactory = Objects.requireNonNull(adminFactory, "adminFactory");
        this.consumerFactory = Objects.requireNonNull(consumerFactory, "consumerFactory");
        this.handler = Objects.requireNonNull(handler, "handler");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.initRetry = initRetry;
        this.restartDelay = restartDelay;
        this.pollTimeout = pollTimeout;
        this.topic = topics.name(settings.topicGeneration());
    }

    /** 消费的 topic 名（{@code <ns>-battle-result-g<代次>}，缺省 {@code game-battle-result-g<代次>}）。 */
    public String topic() {
        return topic;
    }
    /** 装配阶段同步执行，早于matcher与RPC准入；即使关闭评分消费也不能绕过结果日志策略。 */
    public void requireDurableTopicBeforeAdmission(){
        if(!settings.requireDurability())return;
        try(TopicAdmin admin=adminFactory.get()){
            topics.ensureDurable(admin,settings.topicGeneration(),AuditTopicInitializer.Mode.OWN,settings.replicationFactor(),settings.initTimeout());
            durabilityVerified=true;
        }
    }

    /**
     * 生产用的 KafkaConsumer 工厂：关自动提交（入账成功才提交）、不自动重置位点、
     * 不许自动建 topic（自动建出来的是 broker 默认分区数）。同组的多个 match 实例分摊分区，每条结果只被一个实例消费。
     *
     * @param group    消费组（{@code game.match.rating.consumer-group}，缺省 {@code <ns>-match-rating}，缺省命名空间下即 {@code game-match-rating}）
     * @param clientId Kafka 客户端标识（只进 broker 日志与客户端指标）
     */
    public static Supplier<Consumer<String, byte[]>> kafkaConsumers(String bootstrapServers, String group, String clientId) {
        return () -> {
            Properties p = new Properties();
            p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
            p.put(ConsumerConfig.GROUP_ID_CONFIG, group);
            p.put(ConsumerConfig.CLIENT_ID_CONFIG, clientId);
            p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
            p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "none"); // 从哪里读由消费循环定：没提交过的从头读，越界的停下来等人
            p.put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, "false");
            p.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, Integer.toString(MAX_POLL_RECORDS));
            p.put(ConsumerConfig.FETCH_MAX_WAIT_MS_CONFIG, "500");
            return new KafkaConsumer<>(p, new StringDeserializer(), new ByteArrayDeserializer());
        };
    }

    /** 本副本消不消费对局结果（启不启动由 {@link #start()}）。 */
    boolean consumes() {
        return settings.enabled() || settings.requireDurability();
    }

    /**
     * 核对 topic 并开始消费（幂等；开关关闭时什么都不做）。第一次核对在调用线程上同步做，至多等 {@code init-timeout}。
     *
     * @throws AuditTopicContractException topic 的分区数与契约不符、或保留期校正不过来（进程拒绝启动）
     */
    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        if(settings.requireDurability()&&!durabilityVerified)requireDurableTopicBeforeAdmission();
        if (!consumes()) {
            log.warn("[rating] battle results are not consumed on this replica (game.match.rating.enabled=false, or a canary replica)");
            return;
        }
        running = true;
        CountDownLatch signal = new CountDownLatch(1);
        stopSignal = signal;
        boolean verified;
        try {
            // 第一次核对在启动线程上同步做：分区契约不符直接抛出、进程拒绝启动
            verified = verify();
        } catch (RuntimeException e) {
            running = false;
            throw e;
        }
        // 后台线程只看「本次运行的停止信号」，不看 running：停了再启动之后，上一次运行留下的线程不会把新的 running = true 当成自己的
        initThread = new Thread(() -> {
            boolean ok = verified;
            while (!stopped(signal) && !ok) {
                try {
                    if (signal.await(initRetry.toMillis(), TimeUnit.MILLISECONDS)) {
                        return;
                    }
                    ok = verify();
                } catch (InterruptedException e) {
                    return;
                } catch (AuditTopicContractException e) {
                    log.error("[rating] 对局结果 topic 与契约不符，消费者不启动（评分停更），需人工处理：{}", e.getMessage());
                    return;
                }
            }
            startConsumer(signal);
        }, INIT_THREAD_NAME);
        initThread.setDaemon(true);
        initThread.start();
    }

    /** 这次运行（由它的停止信号标识）是否已被 {@link #stop()}。 */
    private static boolean stopped(CountDownLatch signal) {
        return signal.getCount() == 0;
    }

    /** @return true = 核对通过；false = Kafka 暂时不可达（稍后重试）。分区数不符抛 {@link AuditTopicContractException}。 */
    private boolean verify() {
        try (TopicAdmin admin = adminFactory.get()) {
            if(settings.requireDurability())topics.ensureDurable(admin,settings.topicGeneration(),AuditTopicInitializer.Mode.OWN,
                    settings.replicationFactor(),settings.initTimeout());
            else topics.ensure(admin, settings.topicGeneration(), AuditTopicInitializer.Mode.OWN, settings.replicationFactor(),settings.initTimeout());
            return true;
        } catch (AuditTopicContractException e) {
            throw e;
        } catch (RuntimeException e) {
            // 连不上、地址解析不了（容器 / k8s 服务名尚未注册）等：都可恢复，稍后重试；只有契约不符才拒绝启动
            log.warn("[rating] 对局结果 topic {} 暂时核对不了（Kafka 不可达），评分暂停更新，{} 后重试：{}", topic, initRetry, e.toString());
            return false;
        }
    }

    private synchronized void startConsumer(CountDownLatch signal) {
        if (stopped(signal)) {
            return;
        }
        Thread thread = new Thread(() -> {
            // 监督：消费循环意外退出（非停止）时换一个新的 KafkaConsumer 重来；未提交的记录会被重新消费
            while (!stopped(signal)) {
                BattleResultConsumer current;
                try {
                    current = new BattleResultConsumer(consumerFactory.get(), topic, handler, metrics, pollTimeout, RETRY_INITIAL, RETRY_MAX,
                            settings.requireDurability() ? BattleResultConsumer.FailurePolicy.SQL_CONFIRMED
                                    : BattleResultConsumer.FailurePolicy.LEGACY_REJECT_POISON);
                } catch (RuntimeException e) {
                    log.error("[rating] 创建对局结果的 KafkaConsumer 失败，{} 后重试", restartDelay, e);
                    if (awaitStop(signal, restartDelay)) {
                        return;
                    }
                    continue;
                }
                loop = current;
                if (stopped(signal)) {
                    // stop() 可能在发布这个循环之前读的 loop：自己收尾（run 会订阅后立即退出并关闭消费者）
                    current.stop();
                }
                try {
                    current.run();
                } catch (RuntimeException e) {
                    log.error("[rating] 对局结果消费循环异常，{} 后重启", restartDelay, e);
                    if (awaitStop(signal, restartDelay)) {
                        return;
                    }
                }
            }
        }, THREAD_NAME);
        thread.setDaemon(true);
        consumerThread = thread;
        thread.start();
        log.info("[rating] 对局结果消费者已启动 topic={}", topic);
    }

    /** 停止消费（幂等；没启动过也能调；不抛异常）。至多等消费线程 10 s。 */
    @Override
    public void stop() {
        Thread init;
        synchronized (this) {
            if (!running) {
                return;
            }
            running = false;
            init = initThread;
            // 在锁里放信号：startConsumer（同一把锁）要么在这之前已经把消费线程建好，要么看得到信号、不再建
            stopSignal.countDown();
        }
        if (init != null) {
            // 可能正卡在一次核对里（至多 init-timeout）：打断它
            init.interrupt();
            join(init);
        }
        BattleResultConsumer current = loop;
        if (current != null) {
            current.stop();
        }
        Thread thread = consumerThread;
        if (thread != null) {
            join(thread);
        }
        log.info("[rating] 对局结果消费者已停止");
    }

    /** 已 {@link #start()} 且尚未 {@link #stop()}（开关关闭、或启动时因契约不符抛出的，恒为 false）。 */
    /** 只有最近真实请求完成双轮代次与位点核验的当前循环才保留frontier；授权入口使用maintenanceControl。 */
    public synchronized boolean maintenanceStopped(){return !running&&(initThread==null||!initThread.isAlive())&&(consumerThread==null||!consumerThread.isAlive());}
    public BattleResultConsumer.ReadinessControl maintenanceControl(){return new BattleResultConsumer.ReadinessControl(){
        @Override public com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness read(com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerGroupReadiness seed){return maintenanceReadiness(seed);}
        @Override public void withReady(com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerGroupReadiness seed,com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness expected,Runnable open){
            var observed=maintenanceReadiness(seed);BattleResultConsumer current=loop;if(!observed.equals(expected)||!running||current==null)throw new IllegalStateException("开放前实际Kafka资格已改变");
            current.withMaintenanceReady(seed,expected,()->{if(!running||loop!=current)throw new IllegalStateException("consumer owner已替换");open.run();});
        }
    };}
    private java.util.function.Supplier<org.apache.kafka.clients.admin.Admin> readinessAdmin;
    public BattleResultIngest withReadinessAdmin(java.util.function.Supplier<org.apache.kafka.clients.admin.Admin> factory){this.readinessAdmin=Objects.requireNonNull(factory);return this;}
    /** 真实cluster/topic ID由同配置Admin核验；模板只提供P0期望，不能替代观测。 */
    public com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness maintenanceReadiness(com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerGroupReadiness seed){
        BattleResultConsumer current=loop;if(!running||current==null||readinessAdmin==null)throw new IllegalStateException("消费者或真实Kafka元数据接线未就绪");
        var report=current.maintenanceReadiness(seed);
        var admin=readinessAdmin.get();try{
            String cluster=admin.describeCluster(new org.apache.kafka.clients.admin.DescribeClusterOptions().timeoutMs(3000)).clusterId().get(3,TimeUnit.SECONDS);
            var description=admin.describeTopics(java.util.List.of(topic),new org.apache.kafka.clients.admin.DescribeTopicsOptions().timeoutMs(3000)).allTopicNames().get(3,TimeUnit.SECONDS).get(topic);
            if(description==null||description.topicId().equals(org.apache.kafka.common.Uuid.ZERO_UUID))throw new IllegalStateException("Kafka topic ID未知");
            var id=java.nio.ByteBuffer.allocate(16).putLong(description.topicId().getMostSignificantBits()).putLong(description.topicId().getLeastSignificantBits()).array();
            var expected=new java.util.HashSet<Integer>();for(var part:report.getGroups(0).getExpectedPartitionsList()){
                if(!part.getClusterId().equals(com.google.protobuf.ByteString.copyFromUtf8(cluster))||!part.getTopicId().equals(com.google.protobuf.ByteString.copyFrom(id))||!part.getTopicName().equals(topic)||!expected.add(part.getPartition()))throw new IllegalStateException("Kafka实际cluster/topic与P0历史身份不同");
            }
            var actual=new java.util.HashSet<Integer>();for(var partition:description.partitions())actual.add(partition.partition());if(!expected.equals(actual))throw new IllegalStateException("P0遗漏实际topic分区");
            var currentReport=current.maintenanceReadiness(seed);if(loop!=current||!running||!report.equals(currentReport))throw new IllegalStateException("Kafka元数据核验期间consumer代次已改变");return report;
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("消费者元数据核验被取消");}
        catch(Exception failure){throw new IllegalStateException("消费者真实Kafka元数据资格失败");}
        finally{admin.close(Duration.ofSeconds(3));}
    }
    public byte[] maintenanceFrontier(){BattleResultConsumer current=loop;return running&&current!=null?current.maintenanceFrontier():new byte[0];}
    public boolean isRunning() {
        return running;
    }

    /** 消费线程是否已经起来（核对通过之后才为真；测试与排障用）。 */
    boolean consuming() {
        Thread thread = consumerThread;
        return thread != null && thread.isAlive();
    }

    private static void join(Thread thread) {
        try {
            thread.join(JOIN_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 等一段时间或等到停止。@return true = 已停止（或被中断），调用方退出 */
    private static boolean awaitStop(CountDownLatch signal, Duration delay) {
        try {
            return signal.await(delay.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
    }
}
