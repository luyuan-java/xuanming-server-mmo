package com.game.scene.world;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.ActorListDestroyS2C;
import com.game.proto.MessageContent;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.testing.FakeSceneTables;
import com.game.scene.testing.ManualClock;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 覆盖 L625：AOI 战斗交手关注、10 s 脱战与死亡撤销、满表挤占与名额空出补回附近人、NPC 仇恨名单（≤ 40）、压力裁表与指标。 */
class AoiCombatAndLoadTest extends MovementFixture {

    @Test
    void 战斗交手挤占满表_脱战10秒或死亡立即撤销并补回附近候选() {
        ViewIndex view = new ViewIndex(1);
        CombatEngagementTracker tracker = new CombatEngagementTracker();
        ScenePlayer observer = ViewIndexTest.player(1, 0, 0, 0);
        ScenePlayer nearbyNpc = ViewIndexTest.player(2, 5, 0, 0);
        ScenePlayer farEnemy = ViewIndexTest.player(3, 500, 0, 0);
        view.enter(observer);
        view.enter(nearbyNpc);
        view.enter(farEnemy);
        assertThat(view.watching(observer)).containsExactly(nearbyNpc);

        // 远距离交手：战斗权重 100 > 普通空间权重 10，挤掉 nearbyNpc，不看距离
        ViewChanges changes = new ViewChanges();
        tracker.onDamage(farEnemy, observer, false, 1_000L, view, changes);
        assertThat(tracker.isEngaged(observer)).isTrue();
        assertThat(tracker.isEngaged(farEnemy)).isTrue();
        assertThat(tracker.isEngaged(nearbyNpc)).isFalse();
        assertThat(view.watching(observer)).containsExactly(farEnemy);
        assertThat(view.watching(farEnemy)).containsExactly(observer);
        assertThat(changes.of(observer).removed()).containsExactly(nearbyNpc);
        assertThat(changes.of(observer).added()).containsExactly(farEnemy);

        // 未满 10 s 仍保持战斗关注
        ViewChanges mid = new ViewChanges();
        tracker.tickDecay(10_999L, view, mid);
        assertThat(view.watching(observer)).containsExactly(farEnemy);

        // 满 10 s 脱战撤销：名额空出后无需移动即补回 nearbyNpc
        ViewChanges decayed = new ViewChanges();
        tracker.tickDecay(11_000L, view, decayed);
        assertThat(view.watching(observer)).containsExactly(nearbyNpc);
        assertThat(decayed.of(observer).removed()).containsExactly(farEnemy);
        assertThat(decayed.of(observer).added()).containsExactly(nearbyNpc);
        assertThat(tracker.isEngaged(observer)).isFalse();

        // 再次交手后目标死亡：立即撤销并补回 nearbyNpc
        tracker.onDamage(farEnemy, observer, false, 20_000L, view, new ViewChanges());
        assertThat(view.watching(observer)).containsExactly(farEnemy);
        ViewChanges deathChanges = new ViewChanges();
        tracker.onDamage(observer, farEnemy, true, 20_500L, view, deathChanges);
        assertThat(view.watching(observer)).containsExactly(nearbyNpc);
        assertThat(tracker.activeEngagementCount()).isZero();
    }

    @Test
    void NPC仇恨名单最多40人两两互关_治疗打怪者并入名单_玩家混战不传播() {
        ViewIndex view = new ViewIndex(100);
        CombatEngagementTracker tracker = new CombatEngagementTracker();
        ScenePlayer[] raiders = new ScenePlayer[42];
        for (int i = 0; i < raiders.length; i++) {
            raiders[i] = ViewIndexTest.player(100 + i, 500 + i * 200, 0, 0);
            view.enter(raiders[i]);
        }
        long npcId = 9001L;
        // 前 40 人进入同一 NPC 仇恨名单，两两互相建立跨网格关注；第 41 人被上限 40 拒入
        for (int i = 0; i < 41; i++) {
            tracker.onNpcHostileEngagement(npcId, raiders[i], 1_000L, view, new ViewChanges());
        }
        assertThat(tracker.npcHateRosterSize(npcId)).isEqualTo(CombatEngagementTracker.MAX_NPC_HATE_ROSTER);
        assertThat(view.watching(raiders[0])).contains(raiders[39]).doesNotContain(raiders[40]);

        // 另一个 NPC（只有 2 人）：治疗者给正在打该 NPC 的人回血（actualHeal > 0），治疗者并入名单与另一打怪者互关
        long npc2 = 9002L;
        ScenePlayer tank = ViewIndexTest.player(201, 10_000, 0, 0);
        ScenePlayer dps = ViewIndexTest.player(202, 10_300, 0, 0);
        ScenePlayer healer = ViewIndexTest.player(203, 10_600, 0, 0);
        view.enter(tank);
        view.enter(dps);
        view.enter(healer);
        tracker.onNpcHostileEngagement(npc2, tank, 2_000L, view, new ViewChanges());
        assertThat(tracker.isEngaged(tank)).as("只有自己在打这个 NPC 也算在交手").isTrue();
        tracker.onNpcHostileEngagement(npc2, dps, 2_000L, view, new ViewChanges());
        // 0 治疗量不触发
        tracker.onHeal(healer, tank, 0L, 2_100L, view, new ViewChanges());
        assertThat(view.watching(healer)).isEmpty();
        // 有效治疗：healer 并入 npc2 名单，与 tank 和 dps 两两互关
        tracker.onHeal(healer, tank, 150L, 2_200L, view, new ViewChanges());
        assertThat(view.watching(healer)).containsExactlyInAnyOrder(tank, dps);
        assertThat(view.watching(dps)).contains(healer);
    }

    /** 数字照主仓 {@code aoi_priority.h}：平滑 0.05、每秒一次、0.5～0.9 之间 10 档、偏离超过 3/4 档才换；容量 = 200 − 18 × 档。 */
    @Test
    void 压力监测_每秒决定一次_逐档加压到底_降下来立即松开_档位边界上不来回换() {
        AoiLoadMonitor monitor = new AoiLoadMonitor();
        assertThat(monitor.serverCapacity()).isEqualTo(200);
        for (int step = 1; step < 20; step++) {
            assertThat(monitor.observe(SceneTicker.STEP_NANOS)).as("不满 1 秒不决定").isFalse();
        }
        assertThat(monitor.observe(SceneTicker.STEP_NANOS)).isTrue();
        assertThat(monitor.utilizationPercent()).as("1 − 0.95^20").isEqualTo(64);
        assertThat(monitor.pressurePercent()).isEqualTo(40);
        assertThat(monitor.serverCapacity()).isEqualTo(128);
        observe(monitor, 50, 20);
        assertThat(monitor.pressurePercent()).isEqualTo(90);
        assertThat(monitor.serverCapacity()).isEqualTo(38);
        observe(monitor, 50, 20);
        assertThat(monitor.pressurePercent()).isEqualTo(100);
        assertThat(monitor.serverCapacity()).isEqualTo(20);
        observe(monitor, 0, 20);
        assertThat(monitor.pressurePercent()).as("平滑利用率 0.34").isZero();
        assertThat(monitor.serverCapacity()).isEqualTo(200);

        observe(monitor, 26.4, 400);
        assertThat(monitor.pressurePercent()).as("0.528 只偏离 0.7 档").isZero();
        observe(monitor, 26.6, 400);
        assertThat(monitor.pressurePercent()).as("0.532 偏离 0.8 档").isEqualTo(10);
        observe(monitor, 26.4, 400);
        assertThat(monitor.pressurePercent()).as("回到边界附近不换").isEqualTo(10);
    }

    private static void observe(AoiLoadMonitor monitor, double stepMillis, int steps) {
        for (int i = 0; i < steps; i++) {
            monitor.observe((long) (stepMillis * 1_000_000));
        }
    }

    @Test
    void 容量收缩_先裁权重低的_同权重先裁远的_显式关注转暂隐_回升当场补回() {
        ViewIndex view = new ViewIndex(10);
        ScenePlayer obs = ViewIndexTest.player(1, 0, 0, 0);
        ScenePlayer nearNormal = ViewIndexTest.player(2, 5, 0, 0);
        ScenePlayer farNormal = ViewIndexTest.player(3, 40, 0, 0);
        ScenePlayer combatTarget = ViewIndexTest.player(4, 45, 0, 0);
        ScenePlayer quest = ViewIndexTest.player(5, 500, 0, 0);
        for (ScenePlayer player : List.of(obs, nearNormal, farNormal, combatTarget, quest)) {
            view.enter(player);
        }
        view.addExplicitInterest(obs, combatTarget,
                new ViewIndex.ExplicitSource(ViewIndex.KIND_COMBAT, 1L, ViewIndex.WEIGHT_COMBAT, false), new ViewChanges());
        view.addExplicitInterest(obs, quest, new ViewIndex.ExplicitSource(1, 1L, 60, false), new ViewChanges());
        assertThat(view.watching(obs)).containsExactlyInAnyOrder(nearNormal, farNormal, combatTarget, quest);

        ViewChanges trim = new ViewChanges();
        assertThat(view.setEffectiveCapacity(3, trim)).as("只有 obs 超过 3 个").isEqualTo(1);
        assertThat(trim.of(obs).removed()).as("同是普通的人，先裁远的").containsExactly(farNormal);
        assertThat(view.watchers(farNormal)).doesNotContain(obs);
        view.setEffectiveCapacity(1, new ViewChanges());
        assertThat(view.watching(obs)).as("权重最高的留到最后").containsExactly(combatTarget);

        ViewChanges recover = new ViewChanges();
        assertThat(view.setEffectiveCapacity(10, recover)).isZero();
        assertThat(recover.of(obs).added()).as("先补暂隐的显式关注，再由近到远补附近的人").containsExactly(quest, nearNormal, farNormal);
        assertThat(view.watching(obs)).containsExactlyInAnyOrder(nearNormal, farNormal, combatTarget, quest);
    }

    /** 被拒的附近的人不留登记：否则满着的观察者会一直引用着早就走开、离场的人，显式关注撤掉以后还把远处的人留在画面上。 */
    @Test
    void 满表时被拒的人走远以后_显式关注一撤就不再显示() {
        ViewIndex view = new ViewIndex(1);
        ScenePlayer obs = ViewIndexTest.player(1, 0, 0, 0);
        ScenePlayer shown = ViewIndexTest.player(2, 5, 0, 0);
        ScenePlayer refused = ViewIndexTest.player(3, 10, 0, 0);
        view.enter(obs);
        view.enter(shown);
        view.enter(refused);
        assertThat(view.watching(obs)).containsExactly(shown);
        refused.setPosition(new Vec3(500, 0, 0));
        view.moved(refused);
        view.refresh(new ViewChanges());

        view.addExplicitInterest(obs, refused, new ViewIndex.ExplicitSource(1, 1L, 60, false), new ViewChanges());
        assertThat(view.watching(obs)).containsExactly(refused);
        view.removeExplicitInterest(obs, refused, 1, 1L, new ViewChanges());

        assertThat(view.watching(obs)).containsExactly(shown);
    }

    @Test
    void 模拟步太慢_名额收缩到20并合成一条64下发_快起来以后补回() throws Exception {
        AtomicLong nanos = new AtomicLong();
        AtomicLong nanosPerRead = new AtomicLong();
        SceneClock clockThatRunsWhileStepping = new SceneClock() {
            @Override
            public long nanoTime() {
                return nanos.getAndAdd(nanosPerRead.get());
            }

            @Override
            public long epochMillis() {
                return ManualClock.EPOCH_MILLIS_START;
            }
        };
        world = new SceneWorld(new FakeSceneTables(), IDS, sink, repo, new AtomicLong(7000)::incrementAndGet,
                clockThatRunsWhileStepping, new SceneMetrics(meters));
        scene = world.createScene(1);
        ScenePlayer first = enterNew(1, 1);
        for (int i = 2; i <= 101; i++) {
            enterNew(i, i);
        }
        assertThat(scene.watching(first)).hasSize(100);
        sink.clear();

        nanosPerRead.set(TimeUnit.MILLISECONDS.toNanos(50)); // 一步里要读好几次时钟，算出来每步都远超 50 ms
        steps(20);

        assertThat(scene.watching(first)).hasSize(AoiLoadMonitor.CAPACITY_MIN);
        List<MessageContent> destroyed = sink.to(LINK, 1).stream()
                .filter(message -> message.getMessageId() == IDS.notifyActorListDestroy()).toList();
        assertThat(destroyed).hasSize(1);
        assertThat(ActorListDestroyS2C.parseFrom(destroyed.getFirst().getSerializedMessage()).getEntityCount()).isEqualTo(80);
        assertThat(meters.get("game.scene.aoi.load.pressure.percent").gauge().value()).isEqualTo(100);
        assertThat(meters.get("game.scene.aoi.load.trimmed.entries").counter().count()).isEqualTo(101 * 80);

        nanosPerRead.set(0);
        steps(60);

        assertThat(scene.watching(first)).hasSize(100);
        assertThat(meters.get("game.scene.aoi.load.pressure.percent").gauge().value()).isZero();
    }
}
