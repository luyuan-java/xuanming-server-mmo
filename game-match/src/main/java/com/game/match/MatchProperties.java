package com.game.match;

import com.game.api.match.MatchBudgets;
import com.game.match.gather.FingerprintMode;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * game-match 业务配置（{@code game.match.*}；match-spec §10.1）。缺省值与基线 {@code go/match/etc/match_service.yaml} / {@code cfg.go} 相同；不合法即拒启。
 *
 * <p><b>不在这里的</b>：各跳超时、matched TTL 公式、补偿续期、开战锁、战斗最长时限、落点记录 TTL 是代码常量（{@link MatchBudgets}）——
 * 它们出现在跨进程不等式里，改一处要连带核对，不适合做成运行期配置（M21）。运行模式读 {@code game.run-mode}；秘密只从环境变量读。
 *
 * <p>「键必须在 Dungeon 表里」这类要查配置表的校验不在本类（本类不碰配置表），由启动检查做。
 *
 * @param worker                客户端请求与内部接口的工作池（{@link Worker}）
 * @param requestBudget         整请求预算（缺省 4500 ms = gate 调 match 的 5 s Dubbo 超时 − 500；须在 [500 ms, 4500 ms] 内：
 *                              先于调用方超时结束，in-band 结果才不会被吞掉）
 * @param matcher               凑单循环（{@link Matcher}）
 * @param challengeTtl          切磋邀请的 TTL（缺省 60 s；客户端可见：156 的 {@code expires_at_ms}）
 * @param rating                评分（{@link Rating}）
 * @param tableFingerprintMode  战斗配表指纹的比对策略（缺省 warn；枚举绑定，写错拒启）
 * @param kafka                 对局结果 topic 的连接（{@link Kafka}）
 * @param spectate              观战（{@link Spectate}；批次 6.5）
 */
@ConfigurationProperties("game.match")
public record MatchProperties(
        Worker worker,
        Duration requestBudget,
        Matcher matcher,
        Duration challengeTtl,
        Rating rating,
        FingerprintMode tableFingerprintMode,
        Kafka kafka,
        Spectate spectate,
        Integer scriptReviewRetentionDays,
        Boolean offlineHostedPvp) {

    /** 整请求预算的区间。上限就是缺省值：gate 调 match 的 Dubbo 超时是 5 s。 */
    public static final Duration MIN_REQUEST_BUDGET = Duration.ofMillis(500);
    public static final Duration MAX_REQUEST_BUDGET = Duration.ofMillis(MatchBudgets.DEFAULT_REQUEST_BUDGET_MS);
    /** 剧本审核流水保留期（天）：缺省 180，0 = 缺省，允许范围 30..365（battle-script.md §6.4）。 */
    public static final int DEFAULT_SCRIPT_REVIEW_RETENTION_DAYS = 180;
    public static final int MIN_SCRIPT_REVIEW_RETENTION_DAYS = 30;
    public static final int MAX_SCRIPT_REVIEW_RETENTION_DAYS = 365;

    /** 全部取缺省。 */
    public MatchProperties() {
        this(null, null, null, null, null, null, null, null, null, null);
    }

    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public MatchProperties {
        worker = worker == null ? new Worker(null, null) : worker;
        requestBudget = positiveOr(requestBudget, MAX_REQUEST_BUDGET, "request-budget");
        if (requestBudget.compareTo(MIN_REQUEST_BUDGET) < 0 || requestBudget.compareTo(MAX_REQUEST_BUDGET) > 0) {
            throw new IllegalArgumentException("game.match.request-budget 必须在 [" + MIN_REQUEST_BUDGET + ", " + MAX_REQUEST_BUDGET
                    + "] 内（gate 调 match 的 Dubbo 超时 5 s 先到会让客户端看到信封 1003 而不是 in-band 结果）: " + requestBudget);
        }
        matcher = matcher == null ? new Matcher(null) : matcher;
        challengeTtl = positiveOr(challengeTtl, Duration.ofSeconds(60), "challenge-ttl");
        requireWholeMillis(challengeTtl, "challenge-ttl");
        rating = rating == null ? new Rating(null, null, null) : rating;
        tableFingerprintMode = tableFingerprintMode == null ? FingerprintMode.WARN : tableFingerprintMode;
        kafka = kafka == null ? new Kafka(null, null, null, null) : kafka;
        spectate = spectate == null ? new Spectate(null, null) : spectate;
        if (scriptReviewRetentionDays == null || scriptReviewRetentionDays == 0) {
            scriptReviewRetentionDays = DEFAULT_SCRIPT_REVIEW_RETENTION_DAYS;
        } else if (scriptReviewRetentionDays < MIN_SCRIPT_REVIEW_RETENTION_DAYS
                || scriptReviewRetentionDays > MAX_SCRIPT_REVIEW_RETENTION_DAYS) {
            throw new IllegalArgumentException("game.match.script-review-retention-days 必须在 ["
                    + MIN_SCRIPT_REVIEW_RETENTION_DAYS + ", " + MAX_SCRIPT_REVIEW_RETENTION_DAYS
                    + "] 天内（0 = 缺省 180 天）: " + scriptReviewRetentionDays);
        }
        offlineHostedPvp = Boolean.TRUE.equals(offlineHostedPvp);
    }

    /**
     * 工作池（{@code game.match.worker.*}）：客户端请求、{@code MatchTeamService} 的前三个方法、{@code MatchInternalService} 都在它上面阻塞等 Redis / MySQL。
     *
     * @param threads 线程数（缺省 16）
     * @param queue   队列上限（缺省 1024）；满了按各方法的「过载」应答回，不无限堆积
     */
    public record Worker(Integer threads, Integer queue) {

        public Worker {
            threads = positiveOr(threads, 16, "worker.threads");
            queue = positiveOr(queue, 1024, "worker.queue");
        }
    }

    /**
     * 凑单循环（{@code game.match.matcher.*}）。
     *
     * @param interval 两轮之间的间隔（缺省 500 ms；上一轮结束后再等这么久）
     */
    public record Matcher(Duration interval) {

        public Matcher {
            interval = positiveOr(interval, Duration.ofMillis(500), "matcher.interval");
            requireWholeMillis(interval, "matcher.interval");
        }
    }

    /**
     * 评分（{@code game.match.rating.*}；match-spec §5、§2.8）。
     *
     * @param enabled                 是否消费对局结果更新评分（缺省 true）。关掉后评分停在已有值（新号 1500），凑单退化为纯等待序；评分镜像照常维护
     * @param tolerance               凑单的评分容差曲线（{@link Tolerance}）
     * @param consumerGroup           结果 topic 的消费组（多个 match 实例同组分摊分区）。没配（null 或空白）记为 null，由装配处取注入的
     *                                {@code KafkaNames#matchRatingGroup()}（{@code <ns>-match-rating}，缺省命名空间下即 {@code game-match-rating}）；
     *                                配了只去首尾空白，不强制带 {@code <ns>-} 前缀（装配处打 WARN）
     */
    public record Rating(Boolean enabled, Tolerance tolerance, String consumerGroup) {

        public Rating {
            enabled = enabled == null || enabled;
            tolerance = tolerance == null ? new Tolerance(null, null, null, null, null) : tolerance;
            consumerGroup = consumerGroup == null || consumerGroup.isBlank() ? null : consumerGroup.trim();
        }
    }

    /**
     * 评分容差曲线（{@code game.match.rating.tolerance.*}；基线 {@code rating.go:154-233}）：{@code tol = min(max, base + ⌊已等秒数 / stepSeconds⌋ × stepDelta)}，
     * 已等 ≥ {@code maxWaitSeconds} 时容差无穷大（纯等待序）。单位是评分点（不是 centi）。<b>0 或漏配按缺省值</b>（同基线）；终态兜底不能关闭。
     *
     * @param base           起始容差（缺省 100）
     * @param stepSeconds    每多等这么多秒放宽一档（缺省 5）
     * @param stepDelta      每档放宽多少（缺省 100）
     * @param max            曲线上限（缺省 1000）
     * @param maxWaitSeconds 终态兜底的秒数（缺省 90）
     */
    public record Tolerance(Integer base, Integer stepSeconds, Integer stepDelta, Integer max, Integer maxWaitSeconds) {

        public Tolerance {
            base = zeroAsDefault(base, 100, "rating.tolerance.base");
            stepSeconds = zeroAsDefault(stepSeconds, 5, "rating.tolerance.step-seconds");
            stepDelta = zeroAsDefault(stepDelta, 100, "rating.tolerance.step-delta");
            max = zeroAsDefault(max, 1000, "rating.tolerance.max");
            maxWaitSeconds = zeroAsDefault(maxWaitSeconds, 90, "rating.tolerance.max-wait-seconds");
        }
    }

    /**
     * 对局结果 topic 的连接（{@code game.match.kafka.*}；规格没给这几个键，按 {@code game.audit.*} 的口径补，lead 裁决问题 8）。
     * game-battle 是生产方（{@code game.battle.result.*} 同样四个键），两边的代次必须一致。
     *
     * @param bootstrapServers  Kafka 地址（环境变量 {@code GAME_KAFKA_BOOTSTRAP_SERVERS}，缺省 {@code 127.0.0.1:9092}）
     * @param topicGeneration   topic 代次（{@code GAME_BATTLE_RESULT_TOPIC_GENERATION}，≥ 1，缺省 1）；分区数改了就升代次
     * @param replicationFactor 新建 topic 的副本数（只在创建时用，缺省 1）
     * @param initTimeout       核对 / 创建 topic 一次的上限（缺省 10 s）
     */
    public record Kafka(String bootstrapServers, Integer topicGeneration, Short replicationFactor, Duration initTimeout) {

        public Kafka {
            bootstrapServers = bootstrapServers == null || bootstrapServers.isBlank() ? "127.0.0.1:9092" : bootstrapServers.trim();
            topicGeneration = positiveOr(topicGeneration, 1, "kafka.topic-generation");
            if (replicationFactor == null) {
                replicationFactor = 1;
            } else if (replicationFactor < 1) {
                throw new IllegalArgumentException("game.match.kafka.replication-factor 必须 ≥ 1: " + replicationFactor);
            }
            initTimeout = positiveOr(initTimeout, Duration.ofSeconds(10), "kafka.init-timeout");
        }
    }

    /**
     * 观战（{@code game.match.spectate.*}；spectate-spec §5.2）。163 的预算沿用 {@code game.match.request-budget}；Add / Remove 的超时、标记与索引的时限、
     * 列表条数、随机选场的轮数都是代码常量（{@link MatchBudgets}，理由同类注释：出现在跨进程不等式里，或客户端可见）。
     *
     * @param sweepInterval 清扫可观战索引的间隔（缺省 10 s；必须 &gt; 0 且不小于 1 ms）：每轮摘掉分数早于「Redis 时间 − 3780 s」的成员并采样索引大小。
     *                      读路径（随机选场、列表）自己按分数过滤，所以它只是兜底，不必更勤（W9）
     * @param maxInflight   同时在途的 163 上限（缺省 128；必须 ≥ 1）：163 每个请求一条虚拟线程、要同步等 battle 的 RPC，超限的请求当场回
     *                      in-band 16004「服务器繁忙,请稍后再试」（W10）
     * @param relayEnabled  观战中继开关（缺省 true；mmorpg battle-spectate-tiered-fanout.md §15.1）：打开后直连席满了转大厅档，关闭时满了回 16021。
     *                      打开时必须配 {@code ticketSecret}，门禁见 {@code SpectateRelayConfiguration}。Java 全栈共用一套 Redis，没有 C++ / Go 版跨 Kafka 集群的顾虑，
     *                      前提是 battle、gate、match 指向同一个 Redis 且版本不低于 7（分片 pub/sub）
     * @param ticketSecret  观战凭证的 HMAC 密钥（match 签、gate 验；只从环境变量 {@code GAME_SPECTATE_TOKEN_SECRET} 注入，不写进仓库）。{@link #toString()} 不打印它
     * @param ticketTtlSeconds 凭证有效期（缺省 60 s；只决定「能不能订阅」，订阅建立后的寿命由战斗终局 / 期限 / 会话决定）
     */
    public record Spectate(Duration sweepInterval, Integer maxInflight, Boolean relayEnabled, String ticketSecret, Integer ticketTtlSeconds) {

        /** 只配观战的基础两项（中继取缺省）。 */
        public Spectate(Duration sweepInterval, Integer maxInflight) {
            this(sweepInterval, maxInflight, null, null, null);
        }

        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public Spectate {
            sweepInterval = positiveOr(sweepInterval, Duration.ofSeconds(10), "spectate.sweep-interval");
            requireWholeMillis(sweepInterval, "spectate.sweep-interval");
            maxInflight = positiveOr(maxInflight, 128, "spectate.max-inflight");
            relayEnabled = relayEnabled == null || relayEnabled;
            ticketSecret = ticketSecret == null ? "" : ticketSecret;
            ticketTtlSeconds = positiveOr(ticketTtlSeconds, 60, "spectate.ticket-ttl-seconds");
        }

        /** 配置对象可能进日志与异常：密钥只报有没有配。 */
        @Override
        public String toString() {
            return "Spectate[sweepInterval=" + sweepInterval + ", maxInflight=" + maxInflight + ", relayEnabled=" + relayEnabled + ", ticketSecret="
                    + (ticketSecret.isEmpty() ? "<unset>" : "<set>") + ", ticketTtlSeconds=" + ticketTtlSeconds + "]";
        }
    }

    private static Duration positiveOr(Duration value, Duration fallback, String name) {
        if (value == null) {
            return fallback;
        }
        if (value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException("game.match." + name + " 必须为正: " + value);
        }
        return value;
    }

    private static int positiveOr(Integer value, int fallback, String name) {
        if (value == null) {
            return fallback;
        }
        if (value <= 0) {
            throw new IllegalArgumentException("game.match." + name + " 必须为正: " + value);
        }
        return value;
    }

    private static int zeroAsDefault(Integer value, int fallback, String name) {
        if (value == null || value == 0) {
            return fallback;
        }
        if (value < 0) {
            throw new IllegalArgumentException("game.match." + name + " 不能为负（0 = 取缺省值）: " + value);
        }
        return value;
    }

    /** TTL 与间隔都按毫秒下发给 Redis（PEXPIRE / PX）：不足 1 ms 的值会被截成 0。 */
    private static void requireWholeMillis(Duration value, String name) {
        if (value.toMillis() < 1) {
            throw new IllegalArgumentException("game.match." + name + " 不能小于 1 ms: " + value);
        }
    }
}
