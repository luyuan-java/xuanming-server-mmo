package com.game.scene.audit;

import com.game.audit.proto.PlayerSnapshotRecord;
import com.game.audit.proto.TransactionLogRecord;
import com.game.player.store.audit.AuditOutboxEntry;
import com.game.scene.world.PlayerSave;
import java.util.ArrayList;
import java.util.List;

/**
 * 一笔存档带走的审计记录（不可变，由 {@link PlayerAuditOutboxBuffer} 拷出）。快照只是请求：内容就是同一笔写进库的那份存档，
 * 时刻是拷出（即拍下那份存档）的时刻，所以每份快照都对应一次真正提交过的状态。
 *
 * @param upToSeq    拷到第几条；存档提交后按它从队列里删
 * @param capturedMs 拷出时刻，Unix 毫秒
 */
public record SaveAudit(long upToSeq, long capturedMs, List<TransactionLogRecord> transactions,
                        List<PlayerSnapshotRecord> snapshotRequests) {

    public static final SaveAudit NONE = new SaveAudit(0L, 0L, List.of(), List.of());

    /** 展开成发件箱行。在存储线程上调：整档序列化不占逻辑线程。 */
    public List<AuditOutboxEntry> entries(PlayerSave save) {
        List<AuditOutboxEntry> entries = new ArrayList<>(transactions.size() + snapshotRequests.size());
        for (TransactionLogRecord record : transactions) {
            entries.add(new AuditOutboxEntry(AuditOutboxEntry.KIND_TRANSACTION, save.playerId(), record.getTxId(),
                    record.toByteArray()));
        }
        for (PlayerSnapshotRecord request : snapshotRequests) {
            byte[] snapshot = request.toBuilder()
                    .setTimeMs(capturedMs)
                    .setOwnerEpoch(save.ownerEpoch())
                    .setLevel(save.level())
                    .setSceneConfigId(save.sceneConfigId())
                    .setPosX(save.position().x())
                    .setPosY(save.position().y())
                    .setPosZ(save.position().z())
                    .setPlayerState(save.state().toByteString())
                    .build().toByteArray();
            entries.add(new AuditOutboxEntry(AuditOutboxEntry.KIND_SNAPSHOT, save.playerId(), request.getSnapshotId(), snapshot));
        }
        return entries;
    }
}
