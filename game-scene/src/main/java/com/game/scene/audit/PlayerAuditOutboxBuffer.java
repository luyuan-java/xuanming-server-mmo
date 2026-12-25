package com.game.scene.audit;

import com.game.audit.proto.PlayerSnapshotRecord;
import com.game.audit.proto.TransactionLogRecord;
import com.game.common.id.LeaseGatedSnowflake;
import com.game.player.store.audit.AuditOutboxEntry;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.metrics.SceneMetrics.AuditDrop;
import com.game.scene.world.PlayerSave;
import com.game.scene.world.SceneClock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 审计发件箱的场景一侧：资产流水与快照请求先按玩家排队，随这名玩家的下一笔存档交给存储层，在同一个事务里写进
 * {@code player_audit_outbox}（game-data 再转发到 Kafka）。发件箱里有这条，就等于它描述的改动已经提交。
 * <ul>
 *   <li>{@link #capture} 拷走此刻排着的全部记录，队列不动；那笔存档确认提交后由 {@link #committed} 删掉，失败或结局不明就随下一笔再交，
 *       重复的由消费端按流水号 / 快照号去重；</li>
 *   <li>最终存档用 {@link #take}：拷走并清空，此后由最终接管任务持有；</li>
 *   <li>{@link #discard} 丢掉改动没有落库就作废的记录（失去归属、以库为准接管）。</li>
 * </ul>
 * 审计不挡玩法：收不下的记录计数并写兜底日志，资产照改。只在场景逻辑线程上用。
 */
public final class PlayerAuditOutboxBuffer {

    private static final Logger log = LoggerFactory.getLogger(PlayerAuditOutboxBuffer.class);

    /**
     * 一名玩家最多排这么多，也是一笔存档最多带走的流水量。一笔带完、不分笔：分开提交的话，前一笔已落库的改动会有一段时间没有流水。
     * 平时只有一两秒的量，排到上限说明这名玩家的存档很久没有提交，丢最旧的。
     */
    static final int MAX_PLAYER_BYTES = 8 * 1024 * 1024;
    static final int MAX_PLAYER_RECORDS = 65_536;

    /** 快照里玩法数据之外的字段远小于 1 KiB。 */
    private static final int MAX_SNAPSHOT_STATE_BYTES = AuditOutboxEntry.MAX_SNAPSHOT_BYTES - 1024;

    /** 排着的一条：流水或快照请求，另一个为 null。 */
    private record Pending(long seq, TransactionLogRecord transaction, PlayerSnapshotRecord snapshotRequest) {
        int bytes() {
            return transaction != null ? transaction.getSerializedSize() : snapshotRequest.getSerializedSize();
        }
    }

    private static final class PlayerQueue {
        final ArrayDeque<Pending> entries = new ArrayDeque<>();
        int bytes;

        Pending removeFirst() {
            Pending first = entries.removeFirst();
            bytes -= first.bytes();
            return first;
        }
    }

    private final LeaseGatedSnowflake ids;
    private final SceneClock clock;
    private final SceneMetrics metrics;
    private final AuditFallbackLog fallback = new AuditFallbackLog();
    /** 只留非空的队列。 */
    private final Map<Long, PlayerQueue> queues = new HashMap<>();
    /** 全节点一条数轴：实例换代之后也不回头，旧存档迟到的确认删不到新记录。 */
    private long lastSeq;

    public PlayerAuditOutboxBuffer(LeaseGatedSnowflake ids, SceneClock clock, SceneMetrics metrics) {
        this.ids = ids;
        this.clock = clock;
        this.metrics = metrics;
    }

    /** 收一条流水：发号，排进它唯一指名的那名玩家的队列。 */
    public void stage(TransactionLogRecord.Builder draft) {
        long from = draft.getFromPlayer();
        long to = draft.getToPlayer();
        // 一条流水只能随一名玩家的存档提交；两名玩家之间的转移要记成转出、转入两条
        if ((from == 0L) == (to == 0L)) {
            drop(new Pending(0L, draft.build(), null), AuditDrop.NO_SINGLE_PLAYER);
            return;
        }
        OptionalLong txId = ids.tryNext();
        if (txId.isEmpty()) {
            drop(new Pending(0L, draft.build(), null), AuditDrop.NO_ID);
            return;
        }
        Pending pending = new Pending(++lastSeq, draft.setTxId(txId.getAsLong()).build(), null);
        if (pending.bytes() > AuditOutboxEntry.MAX_TRANSACTION_BYTES) {
            drop(pending, AuditDrop.ENTRY_TOO_LARGE);
            return;
        }
        push(from != 0L ? from : to, pending);
    }

    /** 请求一份快照（只带玩家、原因、zone）：内容取自带走它的那份存档。 */
    public void requestSnapshot(PlayerSnapshotRecord.Builder request) {
        OptionalLong snapshotId = ids.tryNext();
        if (snapshotId.isEmpty()) {
            drop(new Pending(0L, null, request.build()), AuditDrop.NO_ID);
            return;
        }
        push(request.getPlayerId(), new Pending(++lastSeq, null, request.setSnapshotId(snapshotId.getAsLong()).build()));
    }

    private void push(long playerId, Pending pending) {
        PlayerQueue queue = queues.computeIfAbsent(playerId, ignored -> new PlayerQueue());
        while (!queue.entries.isEmpty() && (queue.entries.size() >= MAX_PLAYER_RECORDS
                || queue.bytes + pending.bytes() > MAX_PLAYER_BYTES)) {
            drop(queue.removeFirst(), AuditDrop.PLAYER_BUFFER_CAP);
        }
        queue.entries.addLast(pending);
        queue.bytes += pending.bytes();
    }

    private void drop(Pending pending, AuditDrop reason) {
        metrics.auditDropped(reason);
        if (pending.transaction() != null) {
            fallback.transaction(pending.transaction(), reason);
        } else {
            fallback.snapshot(pending.snapshotRequest(), reason);
        }
    }

    /** 还有没有没落库的记录。有的话，玩法数据没变也要写一笔。 */
    public boolean hasPending(long playerId) {
        return queues.containsKey(playerId);
    }

    /** 拷出这名玩家排着的全部记录，随 {@code save} 这笔存档交给存储层。 */
    public SaveAudit capture(PlayerSave save) {
        PlayerQueue queue = queues.get(save.playerId());
        if (queue == null) {
            return SaveAudit.NONE;
        }
        List<TransactionLogRecord> transactions = new ArrayList<>(queue.entries.size());
        List<PlayerSnapshotRecord> snapshotRequests = new ArrayList<>();
        for (Pending pending : queue.entries) {
            if (pending.transaction() != null) {
                transactions.add(pending.transaction());
            } else if (save.state().getSerializedSize() <= MAX_SNAPSHOT_STATE_BYTES) {
                snapshotRequests.add(pending.snapshotRequest());
            } else {
                // 发件箱一行放不下这份整档：带进去的话这笔存档永远写不成
                drop(pending, AuditDrop.ENTRY_TOO_LARGE);
            }
        }
        return new SaveAudit(queue.entries.getLast().seq(), clock.epochMillis(), transactions, snapshotRequests);
    }

    /** 最终存档：拷出并清空。 */
    public SaveAudit take(PlayerSave save) {
        SaveAudit audit = capture(save);
        queues.remove(save.playerId());
        return audit;
    }

    /** 带到第 {@code upToSeq} 条的那笔存档已提交：删掉这些记录。 */
    public void committed(long playerId, long upToSeq) {
        PlayerQueue queue = queues.get(playerId);
        if (queue == null) {
            return;
        }
        while (!queue.entries.isEmpty() && queue.entries.getFirst().seq() <= upToSeq) {
            queue.removeFirst();
        }
        if (queue.entries.isEmpty()) {
            queues.remove(playerId);
        }
    }

    /** 这名玩家还没落库的改动作废了：对应的记录一起丢掉。 */
    public void discard(long playerId) {
        PlayerQueue queue = queues.remove(playerId);
        if (queue != null) {
            log.warn("Discarding audit records whose changes were never committed: player={} records={}",
                    Long.toUnsignedString(playerId), queue.entries.size());
        }
    }
}
