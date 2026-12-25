package com.game.data.recall;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.audit.proto.AssetKind;
import com.game.audit.proto.TransactionReason;
import com.game.data.ops.OpsIds;
import com.game.data.ops.OpsJobStore;
import com.game.data.ops.pb.OpsJobPlayerRow;
import com.game.data.ops.pb.RecallSourceRow;
import com.game.data.recall.RecallDeduction.ItemChange;
import com.game.data.recall.RecallPlanner.PlayerDue;
import com.game.data.recall.RecallPlanner.Source;
import com.game.data.snapshot.PlayerSnapshotRow;
import com.game.data.snapshot.SnapshotCauses;
import com.game.data.store.PersistedPlayer;
import com.game.data.store.PersistedPlayerMapper;
import com.game.data.store.PlayerSnapshotMapper;
import com.game.data.store.TransactionLogMapper;
import com.game.data.txlog.TransactionLogRow;
import com.game.player.store.OwnerState;
import com.game.player.store.PlayerMapper;
import com.game.player.store.PlayerRow;
import com.game.player.store.PlayerStore;
import com.game.player.store.state.PlayerState;
import com.google.protobuf.InvalidProtocolBufferException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 一名玩家的回收写事务：安全快照（PRE_GM_EDIT）、带围栏的存档、TX_BATCH_RECALL 流水、{@code recall_source} 与作业明细一起提交，
 * 要么都有要么都没有。源流水只要这名玩家处理过就算用掉，哪怕一点没收到（同 C++/Go：执行过的操作不放回源流水）；没处理的原样留着，下次还能收。
 */
public final class RecallWriter {

    /** 应收的全收到了（含挂成欠款的部分）。 */
    static final String RECALLED = "RECALLED";
    /** 处理过了，但玩家手里不够，差额见明细。 */
    static final String SHORTFALL = "SHORTFALL";
    static final String FENCE_LOST = "fence_lost";
    static final String STATE_INVALID = "state_invalid";
    static final String ID_UNAVAILABLE = "id_unavailable";
    /** 计划定下之后，其中有源流水被别的回收用掉、或被回档撤销了。 */
    static final String PLAN_CHANGED = "plan_changed";

    /** 一次回收里各玩家相同的部分。 */
    record Order(long jobId, String operator, RecallPlanner.Filter filter, boolean stackable, boolean attachDebt) {

        String jobIdText() {
            return Long.toUnsignedString(jobId);
        }
    }

    private static final class FenceLostException extends RuntimeException {
    }

    private final PlayerStore store;
    private final PlayerMapper owners;
    private final PersistedPlayerMapper players;
    private final PlayerSnapshotMapper snapshots;
    private final TransactionLogMapper txlog;
    private final OpsJobStore jobs;
    private final OpsIds ids;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;

    public RecallWriter(PlayerStore store, PlayerMapper owners, PersistedPlayerMapper players, PlayerSnapshotMapper snapshots,
                        TransactionLogMapper txlog, OpsJobStore jobs, OpsIds ids, TransactionTemplate tx, ObjectMapper json,
                        Clock clock) {
        this.store = store;
        this.owners = owners;
        this.players = players;
        this.snapshots = snapshots;
        this.txlog = txlog;
        this.jobs = jobs;
        this.ids = ids;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
    }

    /**
     * 处理一名玩家。返回 {@link #RECALLED} / {@link #SHORTFALL} 时事务已提交、明细已写成终态；返回别的结局时什么都没写。
     * 抛异常时不能当成没写：异常可能发生在提交确认阶段。
     */
    String write(Order order, PlayerDue due, long epoch) {
        try {
            return tx.execute(status -> writeInTransaction(status, order, due, epoch));
        } catch (FenceLostException e) {
            return FENCE_LOST;
        }
    }

    private String writeInTransaction(TransactionStatus status, Order order, PlayerDue due, long epoch) {
        long playerId = due.playerId();
        store.lockRoutes(List.of(playerId));
        OwnerState owner = owners.selectOwnerForUpdate(playerId);
        if (owner == null || owner.ownerEpoch() != epoch || owner.released()) {
            return refused(status, FENCE_LOST);
        }
        List<OpsJobPlayerRow> restores = RecallPlanner.assetRestores(jobs, List.of(playerId)).getOrDefault(playerId, List.of());
        if (!jobs.recalledAmong(due.sources().stream().map(Source::txId).toList()).isEmpty()
                || due.sources().stream().anyMatch(source -> RecallPlanner.undone(restores, source.timeMs()))) {
            return refused(status, PLAN_CHANGED);
        }
        PersistedPlayer current = players.find(playerId);
        PlayerState state = current == null ? null : stateOf(current);
        if (state == null) {
            return refused(status, STATE_INVALID);
        }

        long now = clock.millis();
        RecallDeduction.DebtNote debtNote = order.attachDebt()
                ? new RecallDeduction.DebtNote(order.operator(), "gm_recall op=" + order.jobIdText()) : null;
        RecallDeduction.Result r = RecallDeduction.of(order.filter(), order.stackable(), due, state, debtNote, now / 1000);
        if (r.refusal() != null) {
            return refused(status, r.refusal());
        }
        long preSnapshotId = 0;
        List<TransactionLogRow> flows = new ArrayList<>();
        if (r.changed()) {
            OptionalLong preId = ids.tryNext();
            if (preId.isEmpty() || !addFlows(flows, order, due, r, current.getZoneId(), now)) {
                return refused(status, ID_UNAVAILABLE);
            }
            preSnapshotId = preId.getAsLong();
            save(order, current, r.state(), epoch, preSnapshotId, flows, now);
        }
        jobs.insertRecallSources(sources(order, due, r, now));

        long shortfall = due.amount() - r.taken() - r.debt();
        String outcome = shortfall == 0 ? RECALLED : SHORTFALL;
        Map<String, Object> detail = RecallJob.detail(due);
        detail.put("taken", r.taken());
        detail.put("debt", r.debt());
        detail.put("shortfall", shortfall);
        detail.put("txlogRows", flows.size());
        if (!jobs.finishPlayer(order.jobId(), playerId, outcome, epoch, preSnapshotId, toJson(detail), now)) {
            throw new IllegalStateException("recall player row is no longer PLANNED");
        }
        return outcome;
    }

    /** 已落盘的存档；没有存档行或解析不了时为 null。 */
    static PlayerState stateOf(PersistedPlayer player) {
        try {
            return player.hasState() ? PlayerState.parseFrom(player.stateBytes()) : null;
        } catch (InvalidProtocolBufferException e) {
            return null;
        }
    }

    /** 安全快照（被覆盖之前的内容）、带围栏的存档、流水。 */
    private void save(Order order, PersistedPlayer current, PlayerState next, long epoch, long preSnapshotId,
                      List<TransactionLogRow> flows, long now) {
        PlayerSnapshotRow pre = new PlayerSnapshotRow(preSnapshotId, current.getPlayerId(), current.persistedAtMs(),
                SnapshotCauses.PRE_GM_EDIT, current.getZoneId(), current.savedEpoch(), current.getLevel(),
                current.getSceneConfigId(), current.getPosX(), current.getPosY(), current.getPosZ(), current.stateBytes());
        if (snapshots.insertDirect(pre, now, order.operator(), "job:" + order.jobIdText()) != 1) {
            throw new IllegalStateException("recall safety snapshot was not inserted");
        }
        PlayerRow row = new PlayerRow();
        row.setPlayerId(current.getPlayerId());
        row.setOwnerEpoch(epoch);
        row.setLevel(current.getLevel());
        row.setSceneConfigId(current.getSceneConfigId());
        row.setPosX(current.getPosX());
        row.setPosY(current.getPosY());
        row.setPosZ(current.getPosZ());
        if (!store.saveStateHeld(row, next)) {
            throw new FenceLostException();
        }
        if (!flows.isEmpty() && txlog.insertDirectAll(flows, now) != flows.size()) {
            throw new IllegalStateException("recall flows were not all inserted");
        }
    }

    /** 每个动到的余额 / 实例一行 TX_BATCH_RECALL，关联号是作业号。只挂欠款、没扣到东西时没有流水。号发不出返回 false。 */
    private boolean addFlows(List<TransactionLogRow> out, Order order, PlayerDue due, RecallDeduction.Result r, int zoneId,
                             long now) {
        String extra = "{\"job\":\"" + order.jobIdText() + "\",\"sources\":" + due.sources().size() + "}";
        if (r.balance() != null) {
            OptionalLong id = ids.tryNext();
            if (id.isEmpty()) {
                return false;
            }
            out.add(new TransactionLogRow(id.getAsLong(), now, TransactionReason.TX_BATCH_RECALL_VALUE,
                    AssetKind.ASSET_CURRENCY_VALUE, due.playerId(), 0, r.balance().type(), -r.taken(), r.balance().before(),
                    r.balance().after(), 0, 0, 0, order.jobId(), extra, zoneId));
        }
        for (ItemChange item : r.items()) {
            OptionalLong id = ids.tryNext();
            if (id.isEmpty()) {
                return false;
            }
            out.add(new TransactionLogRow(id.getAsLong(), now, TransactionReason.TX_BATCH_RECALL_VALUE,
                    AssetKind.ASSET_ITEM_VALUE, due.playerId(), 0, 0, 0, 0, 0, item.itemUuid(), order.filter().assetId(),
                    (int) item.taken(), order.jobId(), extra, zoneId));
        }
        return true;
    }

    /** 收到的数量记到源流水上：不可叠加的记给点名的那一行，其余按流水先后依次记满。 */
    private static List<RecallSourceRow> sources(Order order, PlayerDue due, RecallDeduction.Result r, long now) {
        boolean named = !order.filter().currency() && !order.stackable();
        Map<Long, Long> takenByUuid = new HashMap<>();
        r.items().forEach(item -> takenByUuid.put(item.itemUuid(), item.taken()));
        long left = r.taken();
        List<RecallSourceRow> rows = new ArrayList<>(due.sources().size());
        for (Source source : due.sources()) {
            long recovered;
            if (named) {
                Long hit = takenByUuid.remove(source.itemUuid());
                recovered = hit == null ? 0 : hit;
            } else {
                recovered = Math.min(left, source.quantity());
                left -= recovered;
            }
            rows.add(RecallSourceRow.newBuilder().setTxId(source.txId()).setJobId(order.jobId()).setPlayerId(due.playerId())
                    .setKind(order.filter().kind()).setAssetId(Integer.toUnsignedLong(order.filter().assetId()))
                    .setMatchedQty(source.quantity()).setRecoveredQty(recovered).setAtMs(now).build());
        }
        return rows;
    }

    private static String refused(TransactionStatus status, String outcome) {
        status.setRollbackOnly();
        return outcome;
    }

    private String toJson(Map<String, Object> value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialize recall detail", e);
        }
    }
}
