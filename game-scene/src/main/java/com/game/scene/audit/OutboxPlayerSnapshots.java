package com.game.scene.audit;

import com.game.audit.proto.PlayerSnapshotRecord;
import com.game.audit.proto.SnapshotCause;
import com.game.scene.world.PlayerSave;
import com.game.scene.world.PlayerSnapshots;

/** 进退场快照的生产实现：按 {@link AuditSnapshotPolicy} 决定拍不拍，请求排进审计队列，随下一笔存档提交。 */
public final class OutboxPlayerSnapshots implements PlayerSnapshots {

    private final PlayerAuditOutboxBuffer buffer;
    private final int zoneId;
    private final AuditSnapshotPolicy policy;

    public OutboxPlayerSnapshots(PlayerAuditOutboxBuffer buffer, int zoneId, AuditSnapshotPolicy policy) {
        this.buffer = buffer;
        this.zoneId = zoneId;
        this.policy = policy;
    }

    @Override
    public void capture(PlayerSave save, Cause cause) {
        if (policy.shouldCapture(cause, save.playerId())) {
            buffer.requestSnapshot(PlayerSnapshotRecord.newBuilder()
                    .setPlayerId(save.playerId())
                    .setCause(causeOf(cause))
                    .setZoneId(zoneId));
        }
    }

    private static SnapshotCause causeOf(Cause cause) {
        return switch (cause) {
            case LOGIN -> SnapshotCause.SNAPSHOT_LOGIN;
            case LOGOUT -> SnapshotCause.SNAPSHOT_LOGOUT;
        };
    }
}
