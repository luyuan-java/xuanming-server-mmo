package com.game.scene.world;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.audit.proto.PlayerSnapshotRecord;
import com.game.audit.proto.SnapshotCause;
import com.game.audit.proto.TransactionLogRecord;
import com.game.common.id.LeaseGatedSnowflake;
import com.game.common.id.Snowflake;
import com.game.scene.audit.AuditSnapshotPolicy;
import com.game.scene.audit.OutboxPlayerSnapshots;
import com.game.scene.audit.PlayerAuditOutboxBuffer;
import com.game.scene.audit.SaveAudit;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.testing.Contracts;
import com.game.scene.testing.FakePlayerRepository;
import com.game.scene.testing.FakeSceneTables;
import com.game.scene.testing.ManualClock;
import com.game.scene.testing.RecordingSink;
import com.game.scene.world.PlayerRepository.HandOffOutcome;
import com.game.scene.world.PlayerRepository.ProgressResult;
import com.game.scene.world.SceneWorld.SaveRequest;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 审计流水与快照请求由哪一笔存档带走、什么时候从队列里删。 */
class AuditWithSaveTest {

    private static final long LINK = 1;
    private static final long PLAYER = 1001;

    private final FakePlayerRepository repo = new FakePlayerRepository();
    private final ManualClock clock = new ManualClock();
    private final PlayerAuditOutboxBuffer outbox = new PlayerAuditOutboxBuffer(
            new LeaseGatedSnowflake(new Snowflake(7), () -> true), clock, SceneMetrics.noop());
    private final SceneWorld world = new SceneWorld(new FakeSceneTables(), Contracts.IDS, new RecordingSink(), repo,
            new AtomicLong(1000)::incrementAndGet, clock, SceneMetrics.noop(), PlayerInitializer.NONE,
            new OutboxPlayerSnapshots(outbox, 1, AuditSnapshotPolicy.DEFAULT)).withAuditOutboxBuffer(outbox);
    private final Scene scene = world.createScene(1);

    private ScenePlayer enter(int sessionId, long epoch) {
        world.onPlayerEnter(LINK, SceneWorldTest.enterFrame(sessionId, PLAYER, scene.sceneId(), epoch));
        repo.completeAll();
        return world.playerById(PLAYER);
    }

    /** 进场并把进场那笔存盘确认掉。 */
    private ScenePlayer enterAndSettle() {
        repo.putNewPlayer(PLAYER, 1);
        ScenePlayer player = enter(11, 1);
        repo.takeProgress().complete(ProgressResult.SAVED);
        assertThat(outbox.hasPending(PLAYER)).isFalse();
        return player;
    }

    private static void stage(PlayerAuditOutboxBuffer outbox, long balanceAfter) {
        outbox.stage(TransactionLogRecord.newBuilder().setToPlayer(PLAYER).setBalanceAfter(balanceAfter));
    }

    private SaveAudit lastAudit() {
        return repo.audits().getLast();
    }

    private static List<Long> balances(SaveAudit audit) {
        return audit.transactions().stream().map(TransactionLogRecord::getBalanceAfter).toList();
    }

    private static List<SnapshotCause> causes(SaveAudit audit) {
        return audit.snapshotRequests().stream().map(PlayerSnapshotRecord::getCause).toList();
    }

    @Test
    void 进场快照立刻随一笔存盘提交() {
        repo.putNewPlayer(PLAYER, 1);
        ScenePlayer player = enter(11, 1);

        assertThat(repo.pendingProgress()).isEqualTo(1);
        assertThat(causes(lastAudit())).containsExactly(SnapshotCause.SNAPSHOT_LOGIN);
        repo.takeProgress().complete(ProgressResult.SAVED);
        assertThat(outbox.hasPending(PLAYER)).isFalse();
        assertThat(world.requestSave(player)).isEqualTo(SaveRequest.UNCHANGED);
    }

    @Test
    void 玩法数据没变但有待落库的流水_照样存一笔_没提交的随下一笔再交() {
        ScenePlayer player = enterAndSettle();
        stage(outbox, 1);

        assertThat(world.requestSave(player)).isEqualTo(SaveRequest.WRITTEN);
        assertThat(balances(lastAudit())).containsExactly(1L);
        stage(outbox, 2);
        repo.takeProgress().complete(ProgressResult.FAILED);

        assertThat(world.requestSave(player)).isEqualTo(SaveRequest.WRITTEN);
        assertThat(balances(lastAudit())).containsExactly(1L, 2L);
        repo.takeProgress().complete(ProgressResult.SAVED);
        assertThat(world.requestSave(player)).isEqualTo(SaveRequest.UNCHANGED);
    }

    @Test
    void 离场快照与没落库的流水随最终存档带走() {
        enterAndSettle();
        stage(outbox, 1);

        world.onPlayerLeave(LINK, SceneWorldTest.leave(11, PLAYER));

        assertThat(repo.saves()).hasSize(1);
        assertThat(balances(lastAudit())).containsExactly(1L);
        assertThat(causes(lastAudit())).containsExactly(SnapshotCause.SNAPSHOT_LOGOUT);
        assertThat(outbox.hasPending(PLAYER)).isFalse();
    }

    @Test
    void 失去归属_没落库的改动作废_流水不能留给下一笔() {
        enterAndSettle();
        stage(outbox, 1);

        world.onOwnershipLost(List.of(new OwnedPlayer(PLAYER, 1)));

        assertThat(repo.saves()).isEmpty();
        assertThat(outbox.hasPending(PLAYER)).isFalse();
    }

    @Test
    void 接管旧实例_沿用旧内存就接着交它的流水_以库为准就作废() {
        ScenePlayer first = enterAndSettle();
        assertThat(world.requestSave(first)).isEqualTo(SaveRequest.UNCHANGED);
        stage(outbox, 1);

        enter(12, 1);
        assertThat(balances(lastAudit())).as("同一 epoch 重复进场，沿用旧内存").containsExactly(1L);
        repo.takeProgress().complete(ProgressResult.FAILED);

        repo.put(new PlayerData(PLAYER, 2, 3, 1, "look-" + PLAYER, 9, 1, new Vec3(180, 200, 0)));
        enter(13, 2);
        assertThat(balances(lastAudit())).as("别的节点写过库，旧内存作废").isEmpty();
        assertThat(causes(lastAudit())).containsExactly(SnapshotCause.SNAPSHOT_LOGIN);
    }

    @Test
    void 交出带走排着的流水_没提交就留着_提交后清掉() {
        TransferFixture f = new TransferFixture();
        PlayerAuditOutboxBuffer queue = new PlayerAuditOutboxBuffer(
                new LeaseGatedSnowflake(new Snowflake(7), () -> true), f.clock, SceneMetrics.noop());
        f.world.withAuditOutboxBuffer(queue);
        ScenePlayer player = f.enter(11, PLAYER, f.scene1, 5);
        stage(queue, 1);
        assertThat(f.world.requestSave(player)).isEqualTo(SaveRequest.WRITTEN);
        var progress = f.repo.takeProgress();

        var refused = f.freeze(player);
        assertThat(balances(f.repo.audits().getLast())).containsExactly(1L);
        progress.complete(ProgressResult.FENCED);
        assertThat(queue.hasPending(PLAYER)).as("冻结中被拒的在线存盘不裁决去留").isTrue();
        refused.complete(new HandOffOutcome.LeaseTooShort());
        assertThat(queue.hasPending(PLAYER)).isTrue();

        ScenePlayer other = f.enter(12, 1002, f.scene1, 5);
        queue.stage(TransactionLogRecord.newBuilder().setToPlayer(1002).setBalanceAfter(2));
        var handOff = f.freeze(other);
        assertThat(balances(f.repo.audits().getLast())).containsExactly(2L);
        handOff.complete(new HandOffOutcome.HandedOff(6));
        assertThat(queue.hasPending(1002)).isFalse();
    }
}
