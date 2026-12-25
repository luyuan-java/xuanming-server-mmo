package com.game.data.recall;

import com.game.audit.lag.GroupOffsetReader;
import com.game.audit.lag.GroupOffsetSnapshot;
import com.game.audit.lag.ProbeBudget;
import com.game.audit.lag.ProbeFailure;
import com.game.common.inbox.InboxShards;
import com.game.player.store.PlayerMapper;
import com.game.player.store.audit.AuditOutboxEntry;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 落库完整性闸（data-ops-spec §5.3）：窗口里的流水都进了 {@code transaction_log} 才能照着回收，否则还在路上的发放会漏掉。
 * 流水随存档写进发件箱、转发到 Kafka、再由消费组入库，三段依次核对：
 * <ol>
 *   <li>窗口结束后又过了 {@code ingest-slack}：窗口里产生的流水都已随存档提交到发件箱（要长于 scene 的存盘周期）；</li>
 *   <li>发件箱里没有那一刻之前的流水：都已得到 Kafka 确认（确认之后才删行）；</li>
 *   <li>先记下各分区此刻的末端，再等消费组的已提交位点都到那里：已确认的都已入库。</li>
 * </ol>
 * 读不到按不完整算。存盘拖得比 {@code ingest-slack} 还久的流水会晚到，之后再收一次同一窗口就能补上：收过的按 tx_id 去重。
 *
 * <p>回档查「付给别人的钱」也用它（{@link #notIngested}）：玩家已被夺权，不会再有新流水，按玩家看第 2 段就行，不用等第 1 段、也不用比时钟。
 */
public final class IngestCompleteness {

    static final String WINDOW_OPEN = "window_open";
    static final String OUTBOX_PENDING = "outbox_pending";
    static final String CONSUMER_LAGGING = "consumer_lagging";
    static final String CONSUMER_UNREADABLE = "consumer_unreadable";

    private static final Duration POLL = Duration.ofMillis(500);
    /** 按玩家问时，一片发件箱最多看这么多行；没看全说明转发积压得厉害，这一片的人都按没转发完算。 */
    static final int OUTBOX_LOOK = 10_000;

    /**
     * @param reason 不完整的原因；null = 完整
     * @param detail 说明原因的数字，进应答体
     */
    public record Verdict(String reason, Map<String, Object> detail) {

        public boolean complete() {
            return reason == null;
        }
    }

    private final PlayerMapper outbox;
    private final Supplier<GroupOffsetReader> readers;
    private final GroupOffsetSnapshot.Target target;
    private final Duration timeout;
    private final Duration slack;
    private final Clock clock;

    /**
     * @param timeout 查一次位点的预算，也是等消费组追上的上限（占着运维请求的线程）
     * @param slack   窗口结束后至少再过多久才算流水都已提交
     */
    public IngestCompleteness(PlayerMapper outbox, Supplier<GroupOffsetReader> readers, GroupOffsetSnapshot.Target target,
                              Duration timeout, Duration slack, Clock clock) {
        this.outbox = outbox;
        this.readers = readers;
        this.target = target;
        this.timeout = timeout;
        this.slack = slack;
        this.clock = clock;
    }

    /** {@code untilMs} 之前产生的流水是否都已入库。在调用线程上等消费组追上。 */
    public Verdict check(long untilMs) {
        long now = clock.millis();
        if (untilMs > now - slack.toMillis()) {
            return new Verdict(WINDOW_OPEN, Map.of("nowMs", now, "slackMs", slack.toMillis()));
        }
        long savedBefore = untilMs + slack.toMillis();
        for (int shard = 0; shard < InboxShards.SHARD_COUNT; shard++) {
            Long oldest = outbox.selectOldestAuditOutboxMs(shard, AuditOutboxEntry.KIND_TRANSACTION);
            if (oldest != null && oldest <= savedBefore) {
                return new Verdict(OUTBOX_PENDING, Map.of("shard", shard, "oldestMs", oldest));
            }
        }
        return consumerCaughtUp();
    }

    /**
     * 这些玩家已随存档提交的流水里，还有谁的没入库。要在夺到归属之后问，否则答完又会有新的。在调用线程上等消费组追上。
     *
     * @return 玩家 → 原因；空 = 都已入库
     */
    public Map<Long, String> notIngested(Set<Long> players) {
        Map<Long, String> out = new HashMap<>();
        players.stream().collect(Collectors.groupingBy(AuditOutboxEntry::shardOf)).forEach((shard, asked) -> {
            List<Long> rows = outbox.selectAuditOutboxPlayers(shard, AuditOutboxEntry.KIND_TRANSACTION, OUTBOX_LOOK);
            Set<Long> pending = new HashSet<>(rows);
            asked.stream().filter(player -> rows.size() == OUTBOX_LOOK || pending.contains(player))
                    .forEach(player -> out.put(player, OUTBOX_PENDING));
        });
        Verdict consumer = consumerCaughtUp();
        if (!consumer.complete()) {
            players.forEach(player -> out.putIfAbsent(player, consumer.reason()));
        }
        return out;
    }

    private Verdict consumerCaughtUp() {
        try (GroupOffsetReader reader = readers.get()) {
            return awaitConsumer(reader);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Verdict(CONSUMER_UNREADABLE, Map.of("cause", "INTERRUPTED"));
        } catch (RuntimeException e) {
            return new Verdict(CONSUMER_UNREADABLE, Map.of("cause",
                    e instanceof ProbeFailure f ? f.reason().name() : e.getClass().getSimpleName()));
        }
    }

    private Verdict awaitConsumer(GroupOffsetReader reader) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        Map<Integer, Long> ends = new HashMap<>();
        while (true) {
            GroupOffsetSnapshot now = reader.read(target, new ProbeBudget(timeout, System::nanoTime));
            Map<String, Object> behind = new LinkedHashMap<>();
            for (GroupOffsetSnapshot.Partition p : now.partitions()) {
                long end = ends.computeIfAbsent(p.partition(), partition -> p.end());
                long position = p.committed() == null ? p.beginning() : p.committed();
                if (position < end) {
                    behind.put(Integer.toString(p.partition()), end - position);
                }
            }
            if (behind.isEmpty()) {
                return new Verdict(null, Map.of());
            }
            if (System.nanoTime() - deadline >= 0) {
                return new Verdict(CONSUMER_LAGGING, Map.of("behindByPartition", behind));
            }
            Thread.sleep(POLL.toMillis());
        }
    }
}
