package com.game.match.rating;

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
 * 对局结果消费的运行时（match-spec §5.3、§9.8 启动第 9 步）：起一条 {@value #THREAD_NAME} 线程跑 {@link BattleResultConsumer}；
 * 消费循环意外退出（不是停止）就 5 s 后换一个新的 KafkaConsumer 重来，没提交的记录会被重新消费。
 *
 * <p>topic 在装配期已经核对过（{@link RatingConfiguration#matchResultTopic}），这里一启动就消费。运行中 Kafka 断了，排队与凑单照常、
 * 评分停在当前值，恢复后从已提交位点接着消费。{@code game.match.rating.enabled = false} 只停评分，来源归档照常。
 *
 * <p><b>启停口</b>：它就是进程的 {@link ResultConsumerControl}，本类<b>不带任何 Spring 生命周期接口、不自己启停</b>——次序由 {@code MatchLifecycle}
 * 决定（Dubbo 导出、凑单启动之后才启；数据源销毁之前停）。
 * <ul>
 *   <li>{@link #start()}：在启动线程上调，不阻塞、不抛。幂等。</li>
 *   <li>{@link #stop()}：唤醒轮询、等手上这一条入账结束、等消费线程退出（至多 10 s），没提交的记录留给下次启动重放（入账按 battle_id 幂等）。
 *       幂等；没启动过也能调；不抛异常。必须在数据源销毁之前调。</li>
 * </ul>
 */
public final class BattleResultIngest implements ResultConsumerControl {

    private static final Logger log = LoggerFactory.getLogger(BattleResultIngest.class);

    static final String THREAD_NAME = "match-rating-consumer";
    /** 消费循环意外退出后重启的间隔。 */
    static final Duration RESTART_DELAY = Duration.ofSeconds(5);
    static final Duration POLL_TIMEOUT = Duration.ofSeconds(1);
    /** 入账失败的退避：1 s 起、每次翻倍、封顶 30 s。 */
    static final Duration RETRY_INITIAL = Duration.ofSeconds(1);
    static final Duration RETRY_MAX = Duration.ofSeconds(30);
    /** 一次拉取最多多少条（逐条入账、逐条提交；量很小，不需要大批）。 */
    static final int MAX_POLL_RECORDS = 32;
    private static final long JOIN_TIMEOUT_MS = 10_000;

    private final boolean consumes;
    private final String topic;
    private final Supplier<Consumer<String, byte[]>> consumerFactory;
    private final BattleResultConsumer.Handler handler;
    private final MatchMetrics metrics;
    private final Duration restartDelay;
    private final Duration pollTimeout;

    private volatile boolean running;
    /** 本次运行的停止信号：消费线程的等待挂在它上面，stop() 一放就醒（不靠中断，免得打断在途的事务与消费者的关闭）。 */
    private volatile CountDownLatch stopSignal = new CountDownLatch(1);
    private volatile BattleResultConsumer loop;
    private volatile Thread consumerThread;

    /**
     * @param consumes        本副本消不消费（消费组全服只有一个，金丝雀副本不加入）
     * @param topic           对局结果 topic 的实际名字（已核对过）
     * @param consumerFactory 建 KafkaConsumer（关自动提交、不自动重置位点；每次（重）启动消费循环新建一个，由循环关闭）
     * @param handler         来源归档与入账
     */
    public BattleResultIngest(boolean consumes, String topic, Supplier<Consumer<String, byte[]>> consumerFactory,
                              BattleResultConsumer.Handler handler, MatchMetrics metrics) {
        this(consumes, topic, consumerFactory, handler, metrics, RESTART_DELAY, POLL_TIMEOUT);
    }

    BattleResultIngest(boolean consumes, String topic, Supplier<Consumer<String, byte[]>> consumerFactory,
                       BattleResultConsumer.Handler handler, MatchMetrics metrics, Duration restartDelay, Duration pollTimeout) {
        this.consumes = consumes;
        this.topic = Objects.requireNonNull(topic, "topic");
        this.consumerFactory = Objects.requireNonNull(consumerFactory, "consumerFactory");
        this.handler = Objects.requireNonNull(handler, "handler");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.restartDelay = restartDelay;
        this.pollTimeout = pollTimeout;
    }

    /** 消费的 topic 名（{@code <ns>-battle-result-g<代次>}，缺省 {@code game-battle-result-g<代次>}）。 */
    public String topic() {
        return topic;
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
        return consumes;
    }

    /** 开始消费（幂等；不消费的副本什么都不做）。 */
    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        if (!consumes) {
            log.info("[rating] battle results are not consumed on this replica (canary release track)");
            return;
        }
        running = true;
        // 消费线程只看「本次运行的停止信号」，不看 running：停了再启动之后，上一次运行留下的线程不会把新的 running = true 当成自己的
        CountDownLatch signal = new CountDownLatch(1);
        stopSignal = signal;
        Thread thread = new Thread(() -> consume(signal), THREAD_NAME);
        thread.setDaemon(true);
        consumerThread = thread;
        thread.start();
        log.info("[rating] battle result consumer started topic={}", topic);
    }

    /** 这次运行（由它的停止信号标识）是否已被 {@link #stop()}。 */
    private static boolean stopped(CountDownLatch signal) {
        return signal.getCount() == 0;
    }

    /** 监督：消费循环意外退出（非停止）时换一个新的 KafkaConsumer 重来；未提交的记录会被重新消费。 */
    private void consume(CountDownLatch signal) {
        while (!stopped(signal)) {
            BattleResultConsumer current;
            try {
                current = new BattleResultConsumer(consumerFactory.get(), topic, handler, metrics, pollTimeout, RETRY_INITIAL, RETRY_MAX);
            } catch (RuntimeException e) {
                log.error("[rating] cannot create the battle result consumer, retrying in {}", restartDelay, e);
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
                log.error("[rating] battle result consumer loop failed, restarting in {}", restartDelay, e);
                if (awaitStop(signal, restartDelay)) {
                    return;
                }
            }
        }
    }

    /** 停止消费（幂等；没启动过也能调；不抛异常）。至多等消费线程 10 s。 */
    @Override
    public void stop() {
        synchronized (this) {
            if (!running) {
                return;
            }
            running = false;
            stopSignal.countDown();
        }
        BattleResultConsumer current = loop;
        if (current != null) {
            current.stop();
        }
        Thread thread = consumerThread;
        if (thread != null) {
            join(thread);
        }
        log.info("[rating] battle result consumer stopped");
    }

    /** 已停且消费线程确实退出（维护停机据此放行）。 */
    public synchronized boolean maintenanceStopped(){return !running&&(consumerThread==null||!consumerThread.isAlive());}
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

    /** 消费线程是否在跑（测试与排障用）。 */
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
