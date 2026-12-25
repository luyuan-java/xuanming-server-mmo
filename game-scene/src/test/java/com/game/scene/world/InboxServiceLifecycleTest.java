package com.game.scene.world;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.player.store.PlayerStore;
import com.game.player.store.state.CurrencyState;
import com.game.player.store.state.InboxDomainCursorState;
import com.game.player.store.state.InboxLedgerState;
import com.game.player.store.state.PlayerState;
import com.game.proto.player_inbox.*;
import com.game.scene.audit.AssetAudit;
import com.game.scene.audit.GainAnomalyDetector;
import com.game.scene.currency.CurrencyService;
import com.game.scene.inbox.InboxConsumers;
import com.game.scene.inbox.InboxService;
import com.game.scene.inbox.InboxTransport;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.player.Bag;
import com.game.scene.team.TeamFollow;
import com.game.scene.testing.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;

/** 真实消费状态机与 World/存盘回调组合；Fake 存储不冒实际 SQL，真实 SQL 另由 AssetArrivalTiDbTest 覆盖。 */
class InboxServiceLifecycleTest {
    private static final int DOMAIN = PlayerInboxDomain.PLAYER_INBOX_DOMAIN_SCENE_GM_SANCTION_VALUE;
    private static final PlayerInboxMessageType BLOCK = PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_BLOCK_CURRENCY_GAIN;
    private final ManualClock clock = new ManualClock();
    private final FakePlayerRepository repository = new FakePlayerRepository();
    private final Transport transport = new Transport();
    private final AtomicInteger executions = new AtomicInteger();
    /** 非空 = 执行器什么都不改，直接回它。 */
    private InboxConsumers.ExecResult forcedResult;
    private final InboxConsumers production = InboxConsumers.gmSanction(new CurrencyService(AssetAudit.log(),
            GainAnomalyDetector.off(), SceneMetrics.noop(), clock));
    private final InboxConsumers counted = InboxConsumers.of(Map.of(BLOCK, (player, payload) -> {
        executions.incrementAndGet();
        return forcedResult != null ? forcedResult : production.executor(BLOCK.getNumber(), DOMAIN).execute(player, payload);
    }));
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final InboxService inbox = new InboxService(counted, transport, clock, new SceneMetrics(meters),
            new InboxService.Settings(true, 30), () -> 9, () -> 500);
    private final SceneWorld world = new SceneWorld(new FakeSceneTables(), Contracts.IDS, new RecordingSink(), repository,
            new AtomicLong(9000)::incrementAndGet, clock, SceneMetrics.noop(), InboxService::checkLedgerOnLoad,
            PlayerSnapshots.NONE, PlayerLocations.NONE, TeamFollow.NONE, CrossNodeSwitch.DISABLED, SceneInstances.DISABLED,
            BattleHooks.NONE, ZoneTravel.DISABLED, inbox, new SceneAdmissionSource("9", "inbox-unit", 1));
    private final Scene scene = world.createScene(1);

    InboxServiceLifecycleTest() { inbox.attach(world); }

    private ScenePlayer enter(long epoch, int session, PlayerState state) {
        repository.put(new PlayerData(7, epoch, 1, 1, "", 1, 1, new Vec3(180, 200, 0), state));
        world.onPlayerEnter(1, SceneWorldTest.enterFrame(session, 7, scene.sceneId(), epoch).toBuilder()
                .setAccount(" 原账号 ").setOwnerRevision(3).setLoginGeneration(epoch).build());
        repository.completeAll();
        return world.playerById(7);
    }

    private ScenePlayer enter() {
        return enter(1, 11, PlayerState.newBuilder().setCurrency(CurrencyState.newBuilder().addBalances(0)).build());
    }

    private Fetch fetch() { inbox.tick(); return transport.fetches.getLast(); }

    private double events(String event) {
        return meters.get("game.scene.inbox.events").tag("event", event).counter().count();
    }

    private double haltedDomains(String reason) {
        return meters.get("game.scene.inbox.halted.player.domains").tag("reason", reason).gauge().value();
    }

    private static double gauge(SimpleMeterRegistry registry, String name) {
        return registry.get(name).gauge().value();
    }

    @Test
    void 实际执行后必须等SAVED_失败和纯时间流逝都不能确认() {
        ScenePlayer player = enter();
        fetch().reply(item());
        assertThat(player.wallet().isBlocked(0)).isTrue();
        assertThat(executions).hasValue(1);
        assertThat(transport.acks).isEmpty();
        repository.takeProgress().complete(PlayerRepository.ProgressResult.FAILED);
        clock.advanceMillis(5001);
        inbox.tick();
        assertThat(transport.acks).isEmpty();
        repository.takeProgress().complete(PlayerRepository.ProgressResult.SAVED);
        assertThat(transport.acks).hasSize(1);
        assertThat(transport.acks.getFirst().request().getOwnerEpoch()).isEqualTo(1);
        assertThat(transport.fetches.getFirst().request().getAdmission()).isSameAs(player.admission());
        assertThat(transport.acks.getFirst().request().getAdmission()).isSameAs(player.admission());
        assertThat(player.persistedState().getCurrency().getBlockedTypesList()).containsExactly(0);
    }

    @Test
    void 最终登记PENDING及迟到APPLIED不冒SQL资产回执_新主按实际已落库账本回放不重做() {
        repository.setAutoFinalRegistration(false);
        ScenePlayer player = enter();
        fetch().reply(item());
        var pendingProgress = repository.takeProgress();
        world.onPlayerLeave(1, SceneWorldTest.leave(11, 7));
        assertThat(meters.get("game.scene.inbox.leave.ack").tag("result", "not_durable").counter().count()).isEqualTo(1);
        var finalSave = repository.takeFinalRegistration();
        finalSave.complete(new PlayerRepository.FinalSaveRegistration.Durable(finalSave.receipt(), false));
        var receipt = finalSave.receipt();
        world.onFinalApplied(new PlayerStore.FinalSaveReceipt(PlayerStore.FinalSaveStatus.APPLIED, receipt.playerId(),
                receipt.ownerEpoch(), receipt.saveSeq(), receipt.sourceInstance(), receipt.payloadDigest()));
        pendingProgress.complete(PlayerRepository.ProgressResult.FENCED);
        inbox.tick();
        assertThat(transport.acks).isEmpty();
        assertThat(player.persistedState().getCurrency().getBlockedTypesList()).isEmpty();
        ScenePlayer next = enter(2, 22, finalSave.save().state()); // 模拟 TX2 已提交之后的加载；真实提交另测。
        fetch().reply(item());
        assertThat(executions).hasValue(1);
        assertThat(next.wallet().isBlocked(0)).isTrue();
        assertThat(transport.acks).hasSize(1);
        assertThat(transport.acks.getFirst().request().getOwnerEpoch()).isEqualTo(2);
    }

    @Test
    void 同epoch重连转交在途拉取_重复旧回复不再次执行() {
        ScenePlayer old = enter();
        Fetch pending = fetch();
        ScenePlayer current = enter(1, 11, old.persistedState());
        assertThat(current).isNotSameAs(old);
        pending.reply(item());
        pending.reply(item());
        assertThat(executions).hasValue(1);
        assertThat(current.wallet().isBlocked(0)).isTrue();
        repository.takeProgress().complete(PlayerRepository.ProgressResult.SAVED);
        assertThat(transport.acks).hasSize(1);
    }

    @Test
    void 新epoch拒绝旧拉取回复_只处理当前关联号() {
        enter();
        Fetch old = fetch();
        enter(2, 22, PlayerState.getDefaultInstance());
        old.reply(item());
        assertThat(executions).hasValue(0);
        assertThat(transport.acks).isEmpty();
        fetch().reply(item());
        assertThat(executions).hasValue(1);
        repository.takeProgress().complete(PlayerRepository.ProgressResult.SAVED);
        assertThat(transport.acks.getFirst().request().getOwnerEpoch()).isEqualTo(2);
    }

    @Test
    void SQL围栏拒写移除旧主_迟到拉取和存盘结果不确认() {
        enter();
        Fetch old = fetch();
        old.reply(item());
        repository.takeProgress().complete(PlayerRepository.ProgressResult.FENCED);
        old.reply(item());
        inbox.tick();
        assertThat(world.playerById(7)).isNull();
        assertThat(executions).hasValue(1);
        assertThat(transport.acks).isEmpty();
    }

    @Test
    void 拉取运输失败不生效也不确认_退避后可恢复() {
        ScenePlayer player = enter();
        Fetch first = fetch();
        first.callback().accept(null, new IllegalStateException("测试运输不可达"));
        assertThat(player.wallet().isBlocked(0)).isFalse();
        assertThat(transport.acks).isEmpty();
        clock.advanceMillis(2001);
        fetch().reply(item());
        assertThat(executions).hasValue(1);
        assertThat(transport.acks).isEmpty();
    }

    @Test
    void 停服保留未落库结局为PENDING_不因离场回调确认() {
        repository.setAutoFinalRegistration(false);
        enter();
        fetch().reply(item());
        assertThat(world.shutdown()).isEqualTo(1);
        assertThat(world.shutdown()).isZero();
        inbox.tick();
        assertThat(repository.takeFinalRegistration().save().state().getInboxLedger().getCursorsCount()).isEqualTo(1);
        assertThat(transport.acks).isEmpty();
    }

    @Test
    void 显式关闭保留真实服务但不消费_注册表坏也不宣告消费能力() {
        var off = new SimpleMeterRegistry();
        var disabled = new InboxService(production, transport, clock, new SceneMetrics(off), new InboxService.Settings(false, 30),
                () -> 9, () -> 500);
        disabled.attach(world);
        disabled.onEntered(world, enter(), null);
        disabled.tick();
        assertThat(disabled.consumerEnabled()).isFalse();
        assertThat(transport.fetches).isEmpty();
        assertThat(gauge(off, "game.scene.inbox.consumer.enabled")).isZero();
        assertThat(gauge(off, "game.scene.inbox.registry.broken")).isZero();
        var bad = new SimpleMeterRegistry();
        var broken = new InboxService(InboxConsumers.of(Map.of(PlayerInboxMessageType.PLAYER_INBOX_MSG_UNSPECIFIED,
                (player, payload) -> new InboxConsumers.Applied())), transport, clock, new SceneMetrics(bad),
                new InboxService.Settings(true, 30), () -> 9, () -> 500);
        assertThat(broken.consumerEnabled()).isFalse();
        assertThat(gauge(bad, "game.scene.inbox.consumer.enabled")).as("开关是开的，停在自检上").isEqualTo(1);
        assertThat(gauge(bad, "game.scene.inbox.registry.broken")).isEqualTo(1);
    }

    @Test
    void 停用后每五分钟补打一行_现存数按原因归类_离开本节点后归零() {
        try (CapturedLogs logs = new CapturedLogs(InboxService.class)) {
            enter();
            fetch().reply(item().toBuilder().setMsgType(PlayerInboxMessageType.PLAYER_INBOX_MSG_GM_UNBLOCK_CURRENCY_GAIN).build());
            inbox.tick();
            assertThat(haltedDomains("unknown_type")).isEqualTo(1);
            assertThat(haltedDomains("ack_anomaly")).isZero();
            clock.advanceMillis(5 * 60_000 - 1);
            inbox.tick();
            assertThat(logs.count("relog=1")).isZero();
            clock.advanceMillis(1);
            inbox.tick();
            inbox.tick();
            assertThat(logs.count("metric=inbox_halted reason=unknown_type player_id=7 domain=1 relog=1")).isEqualTo(1);
            assertThat(events("unknown_type")).as("补打只为看得见，不重复计数").isEqualTo(1);
            world.onPlayerLeave(1, SceneWorldTest.leave(11, 7));
            inbox.tick();
            assertThat(haltedDomains("unknown_type")).isZero();
        }
    }

    @Test
    void 异常事件逐类计数() {
        ScenePlayer first = enter();
        fetch().reply(item());
        repository.takeProgress().complete(PlayerRepository.ProgressResult.SAVED);
        Ack ack = transport.acks.getLast();
        ack.callback().accept(AckPlayerInboxResponse.newBuilder().setPlayerId(7).setDomainValue(DOMAIN)
                .setCorrelationId(ack.request().getCorrelationId()).setFence(PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_MATCH)
                .addResults(PlayerInboxAckItem.newBuilder().setSeq(1).setResult(PlayerInboxAckResult.PLAYER_INBOX_ACK_CONFLICT)).build(), null);
        assertThat(events("ack_anomaly")).isEqualTo(1);

        enter(2, 22, first.persistedState());
        fetch().reply(item().toBuilder().setRequestId(102).build());
        assertThat(events("replay_mismatch")).as("同一 seq 换了 request_id").isEqualTo(1);

        enter(3, 33, first.persistedState());
        Fetch stale = fetch();
        stale.callback().accept(FetchPlayerInboxResponse.newBuilder().setPlayerId(7).setDomainValue(DOMAIN)
                .setCorrelationId(stale.request().getCorrelationId()).setFence(PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_STALE).build(), null);
        assertThat(events("stale_owner")).isEqualTo(1);
        assertThat(meters.get("game.scene.inbox.deferral.starts").tag("reason", "stale_owner").counter().count()).isEqualTo(1);
        assertThat(events("unknown_type")).isZero();
    }

    @Test
    void 账本坏了的在线玩家数_消费开关关着也数() {
        var registry = new SimpleMeterRegistry();
        var disabled = new InboxService(production, transport, clock, new SceneMetrics(registry), new InboxService.Settings(false, 30),
                () -> 9, () -> 500);
        disabled.attach(world);
        var cursor = InboxDomainCursorState.newBuilder().setDomain(DOMAIN).build();
        enter(1, 11, PlayerState.newBuilder().setInboxLedger(InboxLedgerState.newBuilder().addCursors(cursor).addCursors(cursor)).build());
        disabled.tick();
        assertThat(gauge(registry, "game.scene.inbox.ledger.invalid.players")).isEqualTo(1);
        world.onPlayerLeave(1, SceneWorldTest.leave(11, 7));
        disabled.tick();
        assertThat(gauge(registry, "game.scene.inbox.ledger.invalid.players")).isZero();
    }

    @Test
    void 腾出格子只叫醒因背包放不下而延后的域_不在回调里续做_不清连续失败次数() {
        forcedResult = new InboxConsumers.Deferred(Bag.NO_SPACE, "deferred_bag_full");
        ScenePlayer player = enter();
        var state = player.inboxRuntime().domain(DOMAIN);
        fetch().reply(item());
        assertThat(state.nextCheckMs()).isEqualTo(nowMs() + 1_000);
        inbox.onBagSpaceFreed(player);
        assertThat(executions).hasValue(1);
        inbox.tick();
        assertThat(executions).hasValue(2);
        assertThat(state.nextCheckMs()).as("腾出的还不够：接着上一次的退避翻倍").isEqualTo(nowMs() + 2_000);

        forcedResult = new InboxConsumers.Deferred(0, "deferred_currency");
        clock.advanceMillis(2_000);
        inbox.tick();
        assertThat(executions).hasValue(3);
        long retryAt = state.nextCheckMs();
        inbox.onBagSpaceFreed(player);
        assertThat(state.nextCheckMs()).as("别的原因照原来的退避").isEqualTo(retryAt).isGreaterThan(nowMs());
    }

    private long nowMs() { return clock.nanoTime() / 1_000_000; }

    @Test
    void 只有旧加载结果没有完整准入时不发Fetch或Ack() {
        var legacyInbox = new InboxService(counted, transport, clock, SceneMetrics.noop(),
                new InboxService.Settings(true, 30), () -> 9, () -> 500);
        var legacy = new SceneWorld(new FakeSceneTables(), Contracts.IDS, new RecordingSink(), repository,
                new AtomicLong(9500)::incrementAndGet, clock, SceneMetrics.noop(), PlayerInitializer.NONE,
                PlayerSnapshots.NONE, PlayerLocations.NONE, TeamFollow.NONE, CrossNodeSwitch.DISABLED,
                SceneInstances.DISABLED, BattleHooks.NONE, ZoneTravel.DISABLED, legacyInbox);
        legacyInbox.attach(legacy);
        Scene target = legacy.createScene(1);
        repository.put(new PlayerData(8, 1, 1, 1, "", 1, 1, new Vec3(180, 200, 0)));
        legacy.onPlayerEnter(1, SceneWorldTest.enterFrame(12, 8, target.sceneId(), 1));
        repository.completeAll(); legacyInbox.tick();
        assertThat(transport.fetches).isEmpty();
        assertThat(transport.acks).isEmpty();
        assertThat(legacy.playerById(8).inboxRuntime().domain(DOMAIN).deferReason())
                .isEqualTo(com.game.scene.inbox.PlayerInboxRuntime.DeferReason.ADMISSION_MISSING);
    }

    private static PlayerInboxItem item() {
        return PlayerInboxItem.newBuilder().setSeq(1).setRequestId(101).setMsgType(BLOCK)
                .setPayload(GmCurrencyGainPayload.newBuilder().setCurrencyType(0).build().toByteString()).build();
    }

    private record Fetch(FetchPlayerInboxRequest request, BiConsumer<FetchPlayerInboxResponse, Throwable> callback) {
        void reply(PlayerInboxItem item) {
            callback.accept(FetchPlayerInboxResponse.newBuilder().setPlayerId(request.getPlayerId()).setDomain(request.getDomain())
                    .setCorrelationId(request.getCorrelationId()).setFence(PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_MATCH)
                    .addItems(item).build(), null);
        }
    }
    private record Ack(AckPlayerInboxRequest request, BiConsumer<AckPlayerInboxResponse, Throwable> callback) { }
    private static final class Transport implements InboxTransport {
        final List<Fetch> fetches = new ArrayList<>();
        final List<Ack> acks = new ArrayList<>();
        @Override public void fetch(FetchPlayerInboxRequest r, BiConsumer<FetchPlayerInboxResponse, Throwable> done) { fetches.add(new Fetch(r, done)); }
        @Override public void ack(AckPlayerInboxRequest r, BiConsumer<AckPlayerInboxResponse, Throwable> done) { acks.add(new Ack(r, done)); }
    }
}
