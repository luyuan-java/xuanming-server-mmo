package com.game.scene.audit;

import com.game.audit.proto.PlayerSnapshotRecord;
import com.game.audit.proto.TransactionLogRecord;
import com.game.scene.metrics.SceneMetrics.AuditDrop;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 审计兜底日志 {@value #LOGGER}：没能排进发件箱队列的记录在这里留下完整一行（键值对，game-data 的 {@code FallbackLines} 按这个格式解析、回灌）。
 * 资产照改——流水号已发出的会带上，日后按号回灌不会重复。
 */
final class AuditFallbackLog {

    static final String LOGGER = "game.audit.fallback";

    private static final Logger log = LoggerFactory.getLogger(LOGGER);

    /** 快照只记请求（玩法数据可能很大，不进日志，也不能回灌）。 */
    void snapshot(PlayerSnapshotRecord request, AuditDrop reason) {
        log.warn("snapshot result={} snapshot_id={} player={} cause={} zone={}", reason.name().toLowerCase(Locale.ROOT),
                Long.toUnsignedString(request.getSnapshotId()), Long.toUnsignedString(request.getPlayerId()),
                request.getCause(), Integer.toUnsignedString(request.getZoneId()));
    }

    void transaction(TransactionLogRecord r, AuditDrop reason) {
        log.warn("transaction result={} tx_id={} time_ms={} reason={} kind={} from={} to={} currency_type={} delta={} "
                        + "before={} after={} item_uuid={} item_config_id={} item_quantity={} correlation_id={} zone={} extra={}",
                reason.name().toLowerCase(Locale.ROOT), Long.toUnsignedString(r.getTxId()), r.getTimeMs(),
                r.getReasonValue(), r.getKindValue(), Long.toUnsignedString(r.getFromPlayer()),
                Long.toUnsignedString(r.getToPlayer()), r.getCurrencyType(), r.getCurrencyDelta(),
                Long.toUnsignedString(r.getBalanceBefore()), Long.toUnsignedString(r.getBalanceAfter()),
                Long.toUnsignedString(r.getItemUuid()), Integer.toUnsignedString(r.getItemConfigId()),
                Integer.toUnsignedString(r.getItemQuantity()), Long.toUnsignedString(r.getCorrelationId()),
                Integer.toUnsignedString(r.getZoneId()), r.getExtra());
    }
}
