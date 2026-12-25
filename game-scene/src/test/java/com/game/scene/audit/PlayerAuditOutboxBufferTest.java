package com.game.scene.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.audit.proto.AssetKind;
import com.game.audit.proto.PlayerSnapshotRecord;
import com.game.audit.proto.SnapshotCause;
import com.game.audit.proto.TransactionLogRecord;
import com.game.audit.proto.TransactionReason;
import com.game.common.id.LeaseGatedSnowflake;
import com.game.common.id.Snowflake;
import com.game.player.store.audit.AuditOutboxEntry;
import com.game.player.store.state.PlayerState;
import com.game.scene.audit.AssetAudit.Reason;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.testing.ManualClock;
import com.game.scene.world.PlayerSave;
import com.game.scene.world.PlayerSnapshots;
import com.game.scene.world.Vec3;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class PlayerAuditOutboxBufferTest {

    private static final int WORKER = 7;

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ManualClock clock = new ManualClock();
    private final AtomicBoolean leaseValid = new AtomicBoolean(true);
    private final PlayerAuditOutboxBuffer buffer = new PlayerAuditOutboxBuffer(
            new LeaseGatedSnowflake(new Snowflake(WORKER), leaseValid::get), clock, new SceneMetrics(meters));
    private final OutboxAssetAudit audit = new OutboxAssetAudit(buffer, clock, 3);

    /** 玩法数据里塞 {@code padding} 字节未知字段，只为凑大小。 */
    private static PlayerSave save(long playerId, int padding) {
        PlayerState state = PlayerState.newBuilder().setUnknownFields(UnknownFieldSet.newBuilder()
                .addField(999, UnknownFieldSet.Field.newBuilder().addLengthDelimited(ByteString.copyFrom(new byte[padding])).build())
                .build()).build();
        return new PlayerSave(playerId, 42, 17, 3, new Vec3(1.5, 0.75, -2.25), state);
    }

    private double dropped(String reason) {
        return meters.get("game.scene.audit.outbox.dropped").tag("reason", reason).counter().count();
    }

    @Test
    void 货币流水_加币记获得方_扣币记扣减方_原因穷举映射() {
        audit.currencyChanged(1001, 1, 500, 0, 500, Reason.GM_GRANT);
        audit.currencyChanged(1001, 0, -500, 600, 100, Reason.ATTRIBUTE_RESET);
        audit.currencyChanged(1001, 0, -30, -2L, 7, Reason.DEFERRED_CLAWBACK, Long.MIN_VALUE, "{\"debt_remaining\":0}");

        List<TransactionLogRecord> records = buffer.capture(save(1001, 0)).transactions();
        assertThat(records).hasSize(3);
        assertThat(records).allSatisfy(r -> assertThat(Snowflake.workerOf(r.getTxId())).isEqualTo(WORKER));
        assertThat(records.get(0).getToPlayer()).isEqualTo(1001);
        assertThat(records.get(0).getFromPlayer()).isZero();
        assertThat(records.get(0).getReason()).isEqualTo(TransactionReason.TX_GM_GRANT);
        assertThat(records.get(0).getTimeMs()).isEqualTo(ManualClock.EPOCH_MILLIS_START);
        assertThat(records.get(0).getZoneId()).isEqualTo(3);
        assertThat(records.get(0).getCorrelationId()).isZero();
        assertThat(records.get(1).getFromPlayer()).isEqualTo(1001);
        assertThat(records.get(1).getToPlayer()).isZero();
        assertThat(records.get(1).getReason()).isEqualTo(TransactionReason.TX_ATTRIBUTE_RESET);
        assertThat(records.get(1).getCurrencyDelta()).isEqualTo(-500);
        assertThat(records.get(2).getCorrelationId()).as("关联号按 uint64 原样带上").isEqualTo(Long.MIN_VALUE);
        assertThat(records.get(2).getExtra()).isEqualTo("{\"debt_remaining\":0}");
        assertThat(records.get(2).getBalanceBefore()).isEqualTo(-2L);
        assertThat(records.get(2).getReason()).isEqualTo(TransactionReason.TX_DEFERRED_CLAWBACK);
        for (Reason reason : Reason.values()) {
            assertThat(OutboxAssetAudit.reasonOf(reason)).isNotEqualTo(TransactionReason.TX_REASON_UNSPECIFIED);
        }
    }

    /** 数值写死：按原因查流水、对账与批量回收都认这个数，两版必须一样（mmorpg transaction_log.proto）。 */
    @Test
    void 各玩法的原因编号与C加加一致_不混进商店购买和系统发放() {
        Map<Reason, Integer> expected = Map.ofEntries(Map.entry(Reason.AFK_PASS_BUY, 32),
                Map.entry(Reason.APPEARANCE_SWITCH, 34), Map.entry(Reason.SEASON_SEAL_CATCHUP, 35),
                Map.entry(Reason.APPEARANCE_SERIES_BUNDLE, 52), Map.entry(Reason.AFK_PASS_BONUS_GRANT, 53),
                Map.entry(Reason.SOCIAL_CELEBRATION_CAST, 54), Map.entry(Reason.BAG_EXPAND, 59),
                Map.entry(Reason.PET_SQUAD_SLOT_UNLOCK, 60), Map.entry(Reason.BUILD_BOOKMARK_EXPAND, 61),
                Map.entry(Reason.GUILD_EMBLEM_UNLOCK, 62));
        expected.forEach((reason, number) ->
                assertThat(OutboxAssetAudit.reasonOf(reason).getNumber()).as(reason.name()).isEqualTo(number));
    }

    @Test
    void 物品流水_入包记获得方_销毁记扣减方_带关联号与附加信息_过长的附加信息换成截断标记() {
        audit.itemGained(1001, 77, 10, 1500, Reason.SYSTEM_GRANT, 42, "{\"a\":1}");
        audit.itemDestroyed(1001, 78, 1, 1, Reason.ITEM_DESTROY, 0, "x".repeat(AssetAudit.MAX_EXTRA + 1));

        List<TransactionLogRecord> records = buffer.capture(save(1001, 0)).transactions();
        TransactionLogRecord gained = records.get(0);
        TransactionLogRecord destroyed = records.get(1);
        assertThat(gained.getKind()).isEqualTo(AssetKind.ASSET_ITEM);
        assertThat(gained.getReason()).isEqualTo(TransactionReason.TX_SYSTEM_GRANT);
        assertThat(gained.getToPlayer()).isEqualTo(1001);
        assertThat(gained.getFromPlayer()).isZero();
        assertThat(gained.getItemUuid()).isEqualTo(77);
        assertThat(gained.getItemConfigId()).isEqualTo(10);
        assertThat(gained.getItemQuantity()).isEqualTo(1500);
        assertThat(gained.getCorrelationId()).isEqualTo(42);
        assertThat(gained.getExtra()).isEqualTo("{\"a\":1}");
        assertThat(gained.getZoneId()).isEqualTo(3);
        assertThat(destroyed.getReason()).isEqualTo(TransactionReason.TX_ITEM_DESTROY);
        assertThat(destroyed.getFromPlayer()).isEqualTo(1001);
        assertThat(destroyed.getToPlayer()).isZero();
        assertThat(destroyed.getExtra()).isEqualTo(AssetAudit.EXTRA_TRUNCATED);
    }

    @Test
    void 拷出不动队列_提交后只删那一笔带走的_各玩家互不影响() {
        audit.currencyChanged(1001, 0, 1, 0, 1, Reason.QUEST_REWARD);
        audit.currencyChanged(1002, 0, 1, 0, 1, Reason.QUEST_REWARD);
        SaveAudit first = buffer.capture(save(1001, 0));
        audit.currencyChanged(1001, 0, 1, 1, 2, Reason.QUEST_REWARD);

        SaveAudit retried = buffer.capture(save(1001, 0));
        assertThat(retried.transactions()).as("没确认提交就随下一笔再交，流水号不变").hasSize(2).startsWith(first.transactions().get(0));

        buffer.committed(1001, first.upToSeq());
        assertThat(buffer.capture(save(1001, 0)).transactions()).containsExactly(retried.transactions().get(1));
        buffer.committed(1001, retried.upToSeq());
        assertThat(buffer.hasPending(1001)).isFalse();
        assertThat(buffer.capture(save(1001, 0))).isSameAs(SaveAudit.NONE);
        assertThat(buffer.hasPending(1002)).isTrue();
    }

    @Test
    void 最终存档拷出并清空_之后迟到的确认不碰新排进的_作废时连记录一起丢() {
        audit.currencyChanged(1001, 0, 1, 0, 1, Reason.QUEST_REWARD);
        SaveAudit last = buffer.take(save(1001, 0));
        assertThat(last.transactions()).hasSize(1);
        assertThat(buffer.hasPending(1001)).isFalse();

        audit.currencyChanged(1001, 0, 1, 1, 2, Reason.QUEST_REWARD);
        buffer.committed(1001, last.upToSeq());
        assertThat(buffer.hasPending(1001)).as("新实例排进的，旧存档的确认删不到").isTrue();

        buffer.discard(1001);
        assertThat(buffer.hasPending(1001)).isFalse();
    }

    @Test
    void 收不下的只计数并写兜底日志_不抛() {
        buffer.stage(TransactionLogRecord.newBuilder().setCurrencyDelta(10));
        buffer.stage(TransactionLogRecord.newBuilder().setFromPlayer(1).setToPlayer(2));
        assertThat(dropped("no_single_player")).isEqualTo(2);

        buffer.stage(TransactionLogRecord.newBuilder().setToPlayer(1001).setExtra("x".repeat(AuditOutboxEntry.MAX_TRANSACTION_BYTES)));
        assertThat(dropped("entry_too_large")).isEqualTo(1);

        leaseValid.set(false);
        audit.currencyChanged(1001, 0, 1, 0, 1, Reason.QUEST_REWARD);
        buffer.requestSnapshot(PlayerSnapshotRecord.newBuilder().setPlayerId(1001));
        assertThat(dropped("no_id")).isEqualTo(2);
        assertThat(buffer.hasPending(1001)).isFalse();
    }

    @Test
    void 一名玩家排到上限_丢最旧的留最新的() {
        int staged = 150;
        for (int i = 1; i <= staged; i++) {
            buffer.stage(TransactionLogRecord.newBuilder().setToPlayer(1001).setBalanceAfter(i).setExtra("x".repeat(60_000)));
        }

        List<TransactionLogRecord> kept = buffer.capture(save(1001, 0)).transactions();
        assertThat(kept.stream().mapToInt(TransactionLogRecord::getSerializedSize).sum())
                .isLessThanOrEqualTo(PlayerAuditOutboxBuffer.MAX_PLAYER_BYTES);
        assertThat(kept.getLast().getBalanceAfter()).isEqualTo(staged);
        assertThat(kept.getFirst().getBalanceAfter()).isEqualTo(staged - kept.size() + 1);
        assertThat(dropped("player_buffer_cap")).isEqualTo(staged - kept.size()).isPositive();
    }

    @Test
    void 快照内容就是带走它的那份存档_时刻是拷出的时刻() throws Exception {
        new OutboxPlayerSnapshots(buffer, 5, AuditSnapshotPolicy.DEFAULT).capture(save(1001, 0), PlayerSnapshots.Cause.LOGOUT);
        audit.currencyChanged(1001, 0, 1, 0, 1, Reason.QUEST_REWARD);
        clock.advanceSeconds(9);
        PlayerSave carrier = save(1001, 100);

        SaveAudit captured = buffer.capture(carrier);
        List<AuditOutboxEntry> entries = captured.entries(carrier);

        assertThat(entries).extracting(AuditOutboxEntry::kind)
                .containsExactly(AuditOutboxEntry.KIND_TRANSACTION, AuditOutboxEntry.KIND_SNAPSHOT);
        assertThat(entries).allSatisfy(e -> assertThat(e.playerId()).isEqualTo(1001));
        TransactionLogRecord transaction = TransactionLogRecord.parseFrom(entries.get(0).payload());
        assertThat(entries.get(0).recordId()).isEqualTo(transaction.getTxId());
        PlayerSnapshotRecord snapshot = PlayerSnapshotRecord.parseFrom(entries.get(1).payload());
        assertThat(entries.get(1).recordId()).isEqualTo(snapshot.getSnapshotId());
        assertThat(Snowflake.workerOf(snapshot.getSnapshotId())).isEqualTo(WORKER);
        assertThat(snapshot.getPlayerId()).isEqualTo(1001);
        assertThat(snapshot.getCause()).isEqualTo(SnapshotCause.SNAPSHOT_LOGOUT);
        assertThat(snapshot.getZoneId()).isEqualTo(5);
        assertThat(snapshot.getTimeMs()).isEqualTo(ManualClock.EPOCH_MILLIS_START + 9_000);
        assertThat(snapshot.getOwnerEpoch()).isEqualTo(42);
        assertThat(snapshot.getLevel()).isEqualTo(17);
        assertThat(snapshot.getSceneConfigId()).isEqualTo(3);
        assertThat(snapshot.getPosX()).isEqualTo(1.5);
        assertThat(snapshot.getPosY()).isEqualTo(0.75);
        assertThat(snapshot.getPosZ()).isEqualTo(-2.25);
        assertThat(snapshot.getPlayerState()).isEqualTo(carrier.state().toByteString());
    }

    @Test
    void 整档超过发件箱一行的上限_快照不带进存档_流水照带() {
        buffer.requestSnapshot(PlayerSnapshotRecord.newBuilder().setPlayerId(1001));
        audit.currencyChanged(1001, 0, 1, 0, 1, Reason.QUEST_REWARD);
        PlayerSave huge = save(1001, AuditOutboxEntry.MAX_SNAPSHOT_BYTES);

        SaveAudit captured = buffer.capture(huge);

        assertThat(captured.entries(huge)).extracting(AuditOutboxEntry::kind).containsExactly(AuditOutboxEntry.KIND_TRANSACTION);
        assertThat(dropped("entry_too_large")).isEqualTo(1);
        buffer.committed(1001, captured.upToSeq());
        assertThat(buffer.hasPending(1001)).isFalse();
    }
}
