package com.game.inbox;

import com.game.inbox.registry.InboxRegistry;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * game-inbox 的配置（前缀 {@code game.inbox}；{@code game.redis.*}、{@code game.namespace} 由 game-discovery 绑定）。构造时校验，不满足即拒启——
 * 每一条拒绝的都是「进程能起来、但行为静默出错」的配置（mmorpg {@code config.Validate}）。
 *
 * @param enqueueTypes          入箱白名单：PlayerInboxMessageType 的枚举名（空 = 全部停用）。<b>权威值在 git 跟踪的 application.yaml</b>
 *                              （设计 §3.3：开关只有一个来源）；列进挂欠款、或放了赠礼到账却没放退款与撤回即拒启（{@link InboxRegistry#parseEnqueueTypes}）
 * @param requestBudget         一次 Fetch / Ack / 运维请求的预算（≤ 3.5s：scene 的 Dubbo 调用超时是 4s）
 * @param workerThreads         Fetch / Ack 的工作池大小（阻塞 JDBC 只在这里跑）
 * @param workerQueueCapacity   工作池队列上限；满了回 StoreUnavailable（scene 退避）
 * @param notifyResendInterval  提醒补发循环的间隔（设计 §6.3：30 秒一轮）
 * @param gaugeInterval         扫描型 gauge 的刷新间隔。最长 10 分钟：读它的告警按「持续几分钟」判，进程起来后的第一次刷新也要赶在
 *                              GameGaugeReadingStale 的 15 分钟之内，否则每次发版都误报
 * @param terminalPayloadRetention 终态条目的载荷保留多久（缺省 14d；0 = 不置空；否则 1～3650 天）；行与摘要永久留作收据
 * @param leaderTtl             后台维护领导锁的 TTL（续期间隔 = TTL/3）
 */
@ConfigurationProperties("game.inbox")
public record InboxProperties(
        @DefaultValue List<String> enqueueTypes,
        @DefaultValue("3s") Duration requestBudget,
        @DefaultValue("8") int workerThreads,
        @DefaultValue("1024") int workerQueueCapacity,
        @DefaultValue("30s") Duration notifyResendInterval,
        @DefaultValue("60s") Duration gaugeInterval,
        @DefaultValue("14d") Duration terminalPayloadRetention,
        @DefaultValue("30s") Duration leaderTtl) {

    public InboxProperties {
        enqueueTypes = enqueueTypes == null ? List.of() : List.copyOf(enqueueTypes);
        // 解析一遍：未知名 / 重复 / v1 未开放的类型在这里就拒启（装配层还会再解析一次拿集合，同一个函数）
        InboxRegistry.parseEnqueueTypes(enqueueTypes);
        if (requestBudget.isNegative() || requestBudget.isZero() || requestBudget.compareTo(Duration.ofMillis(3500)) > 0) {
            throw new IllegalArgumentException("game.inbox.request-budget 必须在 (0, 3.5s] 内（scene 的 Dubbo 调用超时是 4s）: " + requestBudget);
        }
        if (workerThreads < 1 || workerQueueCapacity < 1) {
            throw new IllegalArgumentException("game.inbox.worker-threads / worker-queue-capacity 必须为正");
        }
        if (!loopInterval(notifyResendInterval) || !loopInterval(gaugeInterval)) {
            throw new IllegalArgumentException("game.inbox.notify-resend-interval and gauge-interval must be within 5s to 10m: " + notifyResendInterval
                    + ", " + gaugeInterval);
        }
        if (!terminalPayloadRetention.isZero() && (terminalPayloadRetention.compareTo(Duration.ofDays(1)) < 0
                || terminalPayloadRetention.compareTo(Duration.ofDays(3650)) > 0)) {
            throw new IllegalArgumentException("game.inbox.terminal-payload-retention must be 0 (disabled) or 1 to 3650 days: " + terminalPayloadRetention);
        }
        if (leaderTtl.compareTo(Duration.ofSeconds(3)) < 0 || leaderTtl.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("game.inbox.leader-ttl 必须在 3s～5min 之间: " + leaderTtl);
        }
    }

    /** 范围同 mmorpg {@code config.Validate}。 */
    private static boolean loopInterval(Duration d) {
        return d.compareTo(Duration.ofSeconds(5)) >= 0 && d.compareTo(Duration.ofMinutes(10)) <= 0;
    }
}
