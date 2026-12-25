package com.game.scene.testing;

import com.game.player.store.PlayerStore.HandOffMode;
import com.game.proto.common.base.RoleAdmissionIdentity;
import com.game.common.player.SceneAdmissionAuthority;
import com.game.scene.audit.SaveAudit;
import com.game.scene.world.PlayerData;
import com.game.scene.world.PlayerRepository;
import com.game.scene.world.PlayerSave;
import com.game.scene.world.PlayerRepository.HandOffOutcome;
import com.game.scene.world.PlayerRepository.ProbeOutcome;
import com.game.scene.world.PlayerRepository.ProgressResult;
import com.game.scene.world.Vec3;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * 内存版玩家存储。加载不立即回调（与真实实现一样异步）：测试显式调用 {@link #completeAll()} 或逐个完成，
 * 以便构造「加载中离开」「乱序返回」等时序。
 */
public final class FakePlayerRepository implements PlayerRepository {

    /** 一次挂起的加载。 */
    public record PendingLoad(long playerId, Consumer<LoadResult> callback) {

        public void complete(LoadResult result) {
            callback.accept(result);
        }
    }

    /** 一次只释放归属（不写状态）。 */
    public record Release(long playerId, long ownerEpoch) {
    }

    private final Deque<PendingLoad> loads = new ArrayDeque<>();
    private final Map<Long, PlayerData> rows = new HashMap<>();
    private java.util.function.LongSupplier renameClockMs = () -> 1_700_000_000_000L;
    private com.game.player.store.PlayerStore.RenameOutcome nextRenameOutcome;
    private java.util.function.BiConsumer<PendingStage1QuotaSync, FakePlayerRepository> stage1QuotaSyncHandler;

    public record PendingStage1QuotaSync(long playerId, int desiredCharTotal,
                                         Consumer<com.game.player.store.PlayerStore.Stage1TradableQuotaOutcome> callback) {
        public void complete(com.game.player.store.PlayerStore.Stage1TradableQuotaOutcome outcome) {
            callback.accept(outcome);
        }
    }

    public void setStage1QuotaSyncHandler(java.util.function.BiConsumer<PendingStage1QuotaSync, FakePlayerRepository> handler) {
        this.stage1QuotaSyncHandler = handler;
    }

    @Override
    public boolean supportsAccountStage1TradableSync() {
        return stage1QuotaSyncHandler != null;
    }

    @Override
    public void syncAccountStage1Tradable(long playerId, int desiredCharTotal,
                                          Consumer<com.game.player.store.PlayerStore.Stage1TradableQuotaOutcome> onDone) {
        if (stage1QuotaSyncHandler == null) {
            onDone.accept(com.game.player.store.PlayerStore.Stage1TradableQuotaOutcome.NOT_FOUND);
            return;
        }
        stage1QuotaSyncHandler.accept(new PendingStage1QuotaSync(playerId, desiredCharTotal, onDone), this);
    }

    public void setRenameClock(java.util.function.LongSupplier clockMs) {
        this.renameClockMs = Objects.requireNonNull(clockMs);
    }

    public void setNextRenameOutcome(com.game.player.store.PlayerStore.RenameOutcome outcome) {
        this.nextRenameOutcome = outcome;
    }

    @Override
    public void renamePlayer(long playerId, long ownerEpoch, String newName, long cooldownMs, long oldNameHoldMs,
                             Consumer<com.game.player.store.PlayerStore.RenameOutcome> onDone) {
        if (nextRenameOutcome != null) {
            var forced = nextRenameOutcome;
            nextRenameOutcome = null;
            onDone.accept(forced);
            return;
        }
        PlayerData existing = rows.get(playerId);
        if (existing == null) {
            onDone.accept(new com.game.player.store.PlayerStore.RenameOutcome(
                    com.game.player.store.PlayerStore.RenameStatus.NOT_FOUND, "", 0L, 0L));
            return;
        }
        if (existing.ownerEpoch() != ownerEpoch) {
            onDone.accept(new com.game.player.store.PlayerStore.RenameOutcome(
                    com.game.player.store.PlayerStore.RenameStatus.FENCED, "", 0L, 0L));
            return;
        }
        String newKey = com.game.player.store.PlayerStore.nameKey(newName);
        if (!existing.name().isEmpty() && com.game.player.store.PlayerStore.nameKey(existing.name()).equals(newKey)) {
            onDone.accept(new com.game.player.store.PlayerStore.RenameOutcome(
                    com.game.player.store.PlayerStore.RenameStatus.SAME_NAME, existing.name(), existing.renamedMs(),
                    cooldownMs > 0 && existing.renamedMs() > 0 ? existing.renamedMs() + cooldownMs : 0L));
            return;
        }
        for (PlayerData other : rows.values()) {
            if (other.playerId() != playerId && !other.name().isEmpty()
                    && com.game.player.store.PlayerStore.nameKey(other.name()).equals(newKey)) {
                onDone.accept(new com.game.player.store.PlayerStore.RenameOutcome(
                        com.game.player.store.PlayerStore.RenameStatus.NAME_TAKEN, "", 0L, 0L));
                return;
            }
        }
        long now = renameClockMs.getAsLong();
        rows.put(playerId, new PlayerData(existing.playerId(), existing.ownerEpoch(), existing.classId(),
                existing.gender(), existing.appearanceId(), existing.level(), existing.sceneConfigId(),
                existing.position(), existing.state(), newName, now));
        onDone.accept(new com.game.player.store.PlayerStore.RenameOutcome(
                com.game.player.store.PlayerStore.RenameStatus.OK, newName, now,
                cooldownMs > 0 ? now + cooldownMs : 0L));
    }
    private final List<PlayerSave> saves = new ArrayList<>();
    private final List<SaveAudit> audits = new ArrayList<>();
    private final List<Release> releases = new ArrayList<>();
    private record FinalKey(long player,long epoch) { }
    public record OriginalLoad(RoleAdmissionIdentity admission, String account) { }
    private final List<OriginalLoad> originalLoads = new ArrayList<>();
    private final Map<FinalKey, OriginalLoad> admissions = new HashMap<>();
    public List<OriginalLoad> originalLoads() { return List.copyOf(originalLoads); }

    @Override
    public void load(RoleAdmissionIdentity original, String account, Consumer<LoadResult> onLoaded) {
        SceneAdmissionAuthority.original(original);
        var request = new OriginalLoad(original, account);
        originalLoads.add(request);
        var previous = admissions.putIfAbsent(new FinalKey(original.getPlayerId(), original.getOwnerEpoch()), request);
        if (previous != null && !previous.equals(request)) {
            loads.add(new PendingLoad(original.getPlayerId(), ignored -> onLoaded.accept(new LoadResult.NotFound())));
        } else load(original.getPlayerId(), original.getOwnerEpoch(), onLoaded);
    }

    @Override
    public void release(RoleAdmissionIdentity original, String account) {
        var previous = admissions.get(new FinalKey(original.getPlayerId(), original.getOwnerEpoch()));
        if (previous == null || previous.equals(new OriginalLoad(original, account)))
            release(original.getPlayerId(), original.getOwnerEpoch());
    }
    private final java.util.Set<FinalKey> closedEpochs=new java.util.HashSet<>();
    public record PendingFinal(PlayerSave save,FinalSaveReceipt receipt,Consumer<FinalSaveRegistration> callback) {
        public void complete(FinalSaveRegistration result){callback.accept(result);}
    }
    private boolean autoFinalRegistration=true;
    private final Deque<PendingFinal> finalRegistrations=new ArrayDeque<>();
    public void setAutoFinalRegistration(boolean enabled){autoFinalRegistration=enabled;}
    public PendingFinal takeFinalRegistration(){return Objects.requireNonNull(finalRegistrations.poll(),"没有挂起的最终登记");}
    @Override
    public void load(long playerId,long expectedEpoch,Consumer<LoadResult> onLoaded) {
        if(closedEpochs.contains(new FinalKey(playerId,expectedEpoch))) {
            loads.add(new PendingLoad(playerId,ignored->onLoaded.accept(new LoadResult.NotFound())));
        } else loads.add(new PendingLoad(playerId,onLoaded));
    }
    @Override
    public void saveFinal(PlayerSave save,SaveAudit audit,Consumer<FinalSaveRegistration> onRegistration) {
        audits.add(audit);
        saves.add(save);closedEpochs.add(new FinalKey(save.playerId(),save.ownerEpoch()));
        com.game.player.store.PlayerRow row=new com.game.player.store.PlayerRow();
        row.setPlayerId(save.playerId());row.setOwnerEpoch(save.ownerEpoch());row.setLevel(save.level());
        row.setSceneConfigId(save.sceneConfigId());row.setPosX(save.position().x());row.setPosY(save.position().y());row.setPosZ(save.position().z());
        String digest=java.util.HexFormat.of().formatHex(com.game.player.store.PlayerStore.finalSaveDigest(row,save.state().toByteArray()));
        var receipt=new FinalSaveReceipt(save.playerId(),save.ownerEpoch(),1,"fake-sql",digest);
        if(autoFinalRegistration)onRegistration.accept(new FinalSaveRegistration.Durable(receipt,true));
        else finalRegistrations.add(new PendingFinal(save,receipt,onRegistration));
    }

    @Override
    public void release(long playerId, long ownerEpoch) {
        releases.add(new Release(playerId, ownerEpoch));
    }

    /** 一次挂起的在线存盘：测试决定何时、以什么结局完成（模拟结果投递回逻辑线程）。 */
    public record PendingProgress(PlayerSave save, Consumer<ProgressResult> callback) {

        public void complete(ProgressResult result) {
            callback.accept(result);
        }
    }

    private final Deque<PendingProgress> progress = new ArrayDeque<>();
    private boolean acceptsProgress = true;
    private boolean evacuationCapacityAvailable = true;
    @Override public boolean evacuationCapacityAvailable() { return evacuationCapacityAvailable; }
    public void setEvacuationCapacityAvailable(boolean available) { evacuationCapacityAvailable = available; }

    @Override
    public boolean acceptsProgress() {
        return acceptsProgress;
    }

    /** 模拟存储积压（false = 不接在线存盘）。 */
    public void setAcceptsProgress(boolean accepts) {
        this.acceptsProgress = accepts;
    }

    @Override
    public void saveProgress(PlayerSave save, SaveAudit audit, Consumer<ProgressResult> onDone) {
        audits.add(audit);
        progress.add(new PendingProgress(save, onDone));
    }

    /** 取出最早一个挂起的在线存盘。 */
    public PendingProgress takeProgress() {
        PendingProgress p = progress.poll();
        if (p == null) {
            throw new IllegalStateException("没有挂起的在线存盘");
        }
        return p;
    }

    public int pendingProgress() {
        return progress.size();
    }

    /**
     * 一次挂起的交出：测试决定何时、以什么结局完成（模拟结局投递回逻辑线程）。{@code mode} 是调用方传的交出模式
     * （HOLD = 跨节点换图，RELEASE = 跨 zone 传送）。
     */
    public record PendingHandOff(PlayerSave frozen, HandOffMode mode, Consumer<HandOffOutcome> callback) {

        public void complete(HandOffOutcome outcome) {
            callback.accept(outcome);
        }
    }

    /** 一次挂起的探测：测试决定何时、以什么结局完成。 */
    public record PendingProbe(HandOffOutcome.Failed failed, Consumer<ProbeOutcome> callback) {

        public void complete(ProbeOutcome outcome) {
            callback.accept(outcome);
        }
    }

    private final Deque<PendingHandOff> handOffs = new ArrayDeque<>();
    private final Deque<PendingProbe> probes = new ArrayDeque<>();

    @Override
    public void handOff(PlayerSave frozen, SaveAudit audit, HandOffMode mode, Consumer<HandOffOutcome> onDone) {
        audits.add(audit);
        handOffs.add(new PendingHandOff(frozen, Objects.requireNonNull(mode, "mode"), onDone));
    }

    @Override
    public void probe(HandOffOutcome.Failed failed, Consumer<ProbeOutcome> onDone) {
        probes.add(new PendingProbe(failed, onDone));
    }

    /** 取出最早一个挂起的交出。 */
    public PendingHandOff takeHandOff() {
        PendingHandOff h = handOffs.poll();
        if (h == null) {
            throw new IllegalStateException("没有挂起的交出");
        }
        return h;
    }

    public int pendingHandOffs() {
        return handOffs.size();
    }

    /** 取出最早一个挂起的探测。 */
    public PendingProbe takeProbe() {
        PendingProbe p = probes.poll();
        if (p == null) {
            throw new IllegalStateException("没有挂起的探测");
        }
        return p;
    }

    public int pendingProbes() {
        return probes.size();
    }

    public List<Release> releases() {
        return releases;
    }

    /** 放一行存档；覆盖同 id 的旧行。 */
    public void put(PlayerData data) {
        rows.put(data.playerId(), data);
    }

    /** login 夺到新的一代：库里就是上一代最后写回的样子，只换代号。 */
    public void claim(long playerId, long newEpoch) {
        PlayerSave last = saves.stream().filter(save -> save.playerId() == playerId).reduce((earlier, later) -> later).orElseThrow();
        PlayerData row = rows.get(playerId);
        put(new PlayerData(playerId, newEpoch, row.classId(), row.gender(),
                last.appearanceId().isEmpty() ? row.appearanceId() : last.appearanceId(), last.level(), last.sceneConfigId(),
                last.position(), last.state(), row.name(), row.renamedMs(), last.afkPassExpiresAt(), last.afkPassLastReqId()));
    }

    /** 库里此刻的那一行（改名直接改它；存盘只进 {@link #saves()}，不回写）。 */
    public PlayerData row(long playerId) {
        return rows.get(playerId);
    }

    /** 新号：从未进过场景、坐标 (0,0,0)、等级 1，职业 3 / 性别 1 / 外观 look-{id}。 */
    public PlayerData putNewPlayer(long playerId, long ownerEpoch) {
        PlayerData data = new PlayerData(playerId, ownerEpoch, 3, 1, "look-" + playerId, 1, 0, Vec3.ORIGIN);
        put(data);
        return data;
    }

    /** 老号：存档在 {@code sceneConfigId} 的 {@code position}。 */
    public PlayerData putSavedPlayer(long playerId, long ownerEpoch, int sceneConfigId, Vec3 position) {
        PlayerData data = new PlayerData(playerId, ownerEpoch, 2, 0, "look-" + playerId, 5, sceneConfigId, position);
        put(data);
        return data;
    }

    /** 按当前存档完成全部挂起的加载（模拟存储线程返回后投递回逻辑线程）。 */
    public void completeAll() {
        while (!loads.isEmpty()) {
            PendingLoad load = loads.poll();
            PlayerData data = rows.get(load.playerId());
            load.complete(data == null ? new LoadResult.NotFound() : new LoadResult.Found(data));
        }
    }

    /** 取出最早一个挂起的加载，由测试决定何时、以什么结果完成。 */
    public PendingLoad takeLoad() {
        PendingLoad load = loads.poll();
        if (load == null) {
            throw new IllegalStateException("没有挂起的加载");
        }
        return load;
    }

    public int pendingLoads() {
        return loads.size();
    }

    /** 在线存盘、最终存档、交出各带走的审计记录，按提交先后。 */
    public List<SaveAudit> audits() {
        return audits;
    }

    public List<PlayerSave> saves() {
        return saves;
    }
}
