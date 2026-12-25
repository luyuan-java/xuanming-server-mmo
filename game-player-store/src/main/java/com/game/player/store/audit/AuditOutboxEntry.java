package com.game.player.store.audit;

import com.game.common.inbox.InboxShards;
import java.util.Objects;

/**
 * 审计发件箱的一条待写记录：资产流水或玩家快照。随存档在同一事务写进 {@code player_audit_outbox}（{@code PlayerStore} 的三个存盘入口），
 * 提交后由 {@link AuditOutboxForwarder} 转发到 Kafka。超限的在构造时就抛错，要在进存档事务之前筛掉：带进去的话那笔存档永远写不成。
 *
 * @param recordId 流水的 {@code tx_id} 或快照的 {@code snapshot_id}，消费端按它去重
 * @param payload  发往 Kafka 的消息体；构造后不得再改
 */
public record AuditOutboxEntry(int kind, long playerId, long recordId, byte[] payload) {

    public static final int KIND_TRANSACTION = 1;
    public static final int KIND_SNAPSHOT = 2;

    /** 一条流水的上限。 */
    public static final int MAX_TRANSACTION_BYTES = 64 * 1024;
    /** 一份快照的上限（低于 TiDB 单行 6 MiB 的缺省上限）。 */
    public static final int MAX_SNAPSHOT_BYTES = 4 * 1024 * 1024;

    public AuditOutboxEntry {
        if (playerId == 0L || recordId == 0L) {
            throw new IllegalArgumentException("audit outbox entry requires non-zero player_id and record_id");
        }
        Objects.requireNonNull(payload, "payload");
        if (payload.length == 0 || payload.length > maxBytes(kind)) {
            throw new IllegalArgumentException("audit outbox payload size out of bounds: kind=" + kind + " bytes=" + payload.length);
        }
    }

    public static int maxBytes(int kind) {
        return switch (kind) {
            case KIND_TRANSACTION -> MAX_TRANSACTION_BYTES;
            case KIND_SNAPSHOT -> MAX_SNAPSHOT_BYTES;
            default -> throw new IllegalArgumentException("invalid audit outbox kind: " + kind);
        };
    }

    public int shard() {
        return shardOf(playerId);
    }

    /** 片号与收件箱同一个公式：先打散再取模，连号的玩家也均匀落到 64 片。改公式要先排空整张表。 */
    public static int shardOf(long playerId) {
        return InboxShards.rowShard(playerId);
    }
}
