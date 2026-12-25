package com.game.match.rating;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.audit.lag.ConsumerGroupProbe;
import com.game.common.id.Snowflake;
import com.game.discovery.namespace.GameNamespaceAutoConfiguration;
import com.game.match.MatchInstance;
import com.game.match.MatchProperties;
import com.game.match.id.MatchIds;
import com.game.match.lifecycle.ResultConsumerControl;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MetricLabels;
import com.game.match.ranked.PlayModeCatalog;
import com.game.match.ranked.RankedTables;
import com.game.match.support.MatchModes;
import com.game.proto.eBattleOutcome;
import com.game.table.ConfigTables;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * 评分包的装配（{@code ApplicationContextRunner}：不起 Dubbo、不开端口、不连 MySQL）：{@link RatingConfiguration} 起得来，对外的
 * {@link RatingReader} 接到了真的存储上；核对表结构是启动的一步（失败拒启）；结果消费是进程的启停口（上下文不自己启动它）、它的开关与「Kafka 不可达照常启动」。
 */
class RatingConfigurationTest {

    /** 没有人监听的端口：Kafka 不可达。 */
    private static final String DEAD_KAFKA = "127.0.0.1:1";
    private static final RankedTables TABLES = RankedTables.from(ConfigTables.load(Path.of("../config-data/tables")));
    private static final int A_WIN = eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN_VALUE;
    private static final int B_WIN = eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN_VALUE;

    private static MatchProperties props(boolean ratingEnabled) {
        return new MatchProperties(null, null, null, null, null, null,
                new MatchProperties.Rating(ratingEnabled, null, null), null, null, null,
                new MatchProperties.Kafka(DEAD_KAFKA, 9644, null, Duration.ofSeconds(1)), null);
    }

    private ApplicationContextRunner runner(boolean ratingEnabled) {
        String database = "rating-config-" + UUID.randomUUID();
        return new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(GameNamespaceAutoConfiguration.class))
                .withUserConfiguration(RatingConfiguration.class)
                .withBean(DataSource.class, () -> RatingTestDatabase.h2DataSource(database))
                .withBean(MatchProperties.class, () -> props(ratingEnabled))
                .withBean(RankedTables.class, () -> TABLES)
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(MatchMetrics.class, () -> new MatchMetrics(new SimpleMeterRegistry(), new MetricLabels(id -> false)))
                .withBean(MatchIds.class, () -> new MatchIds(new Snowflake(1), () -> true, () -> false))
                .withBean(MatchInstance.class, () -> new MatchInstance(UUID.randomUUID().toString()));
    }

    /** 生产装配只给还在的角色入账：没有角色行就是已经注销了。 */
    private static void roles(DataSource source, long... players) throws java.sql.SQLException {
        try (var c = RatingTestDatabase.h2SchemaDataSource(source).getConnection(); var ps = c.prepareStatement("INSERT INTO player(player_id) VALUES(?)")) {
            for (long player : players) {
                ps.setLong(1, player);
                ps.executeUpdate();
            }
        }
    }

    @Test
    void 装配起得来_建表先于一切_读口接到真的存储上() {
        AtomicInteger synced = new AtomicInteger();
        MatchRatingTables.SchemaSync h2 = dataSource -> {
            synced.incrementAndGet();
            RatingTestDatabase.H2_SCHEMA.sync(dataSource);
        };

        runner(false).withBean(MatchRatingTables.SchemaSync.class, () -> h2).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(synced.get()).as("启动时建表一次").isEqualTo(1);
            assertThat(context).hasSingleBean(RatingConfiguration.SchemaReady.class).hasSingleBean(RatingStore.class)
                    .hasSingleBean(RatingCleanup.class).hasSingleBean(BattleResultIngest.class)
                    .hasSingleBean(ResultConsumerControl.class);
            assertThat(context.getBean(ResultConsumerControl.class)).as("进程的评分消费启停口就是这个消费对象")
                    .isSameAs(context.getBean(BattleResultIngest.class));
            assertThat(context.getBean(BattleResultIngest.class)).as("消费对象自己不带 Spring 生命周期，启停只经 MatchLifecycle")
                    .isNotInstanceOf(org.springframework.context.Lifecycle.class);
            assertThat(context.getBean(BattleResultIngest.class).isRunning()).as("上下文刷新完：没有人启动它").isFalse();
            assertThat(context.getBeansOfType(RatingReader.class)).as("别的包注入的就是这一个").hasSize(1);
            RatingReader reader = context.getBean(RatingReader.class);
            assertThat(reader).isInstanceOf(JdbcRatingReader.class);

            RatingStore store = context.getBean(RatingStore.class);
            assertThat(reader.loadCentiOrDefault(1001)).as("表是空的：新号 1500").isEqualTo(150_000);
            roles(context.getBean(DataSource.class), 1001, 1002);
            store.apply(EloRulesTest.event(MatchModes.ONE_V_ONE, A_WIN, List.of(1001L), List.of(1002L)).setBattleId(9001).build());
            assertThat(reader.loadAllCentiOrDefault(List.of(1001L, 1002L, 1003L)))
                    .containsExactly(Map.entry(1001L, 151_600L), Map.entry(1002L, 148_400L), Map.entry(1003L, 150_000L));
        });
    }

    @Test
    void 回合打满的上限取自副本表() {
        int limit = TABLES.playModes().roundLimit(5);
        assertThat(limit).as("5 号副本填了自己的回合上限").isBetween(1, PlayModeCatalog.DEFAULT_ROUND_LIMIT - 1);
        runner(false).withBean(MatchRatingTables.SchemaSync.class, () -> RatingTestDatabase.H2_SCHEMA).run(context -> {
            RatingStore store = context.getBean(RatingStore.class);
            roles(context.getBean(DataSource.class), 1, 2, 3, 4);

            RatingStore.Result capped = store.apply(EloRulesTest.event(MatchModes.ONE_V_ONE, B_WIN, List.of(1L), List.of(2L)).setBattleId(1)
                    .setTotalRounds(limit).setBattleConfigId(5).build());
            RatingStore.Result noDungeon = store.apply(
                    EloRulesTest.event(MatchModes.ONE_V_ONE, B_WIN, List.of(3L), List.of(4L)).setBattleId(2).setTotalRounds(limit).build());

            assertThat(capped.roundCapDraw()).as("打满 5 号副本的上限").isTrue();
            assertThat(noDungeon.roundCapDraw()).as("没有副本的局按引擎缺省的 300 回合，还没打满").isFalse();
        });
    }

    @Test
    void 没有另给建表方式_走启动核对_表还没迁移就拒绝启动() {
        // 空的 H2 库：核对必然不过——证明缺省走的是只读核对，且失败不会被吞掉
        runner(false).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("matchRatingSchema").hasStackTraceContaining("game-match refuses to start");
        });
    }

    @Test
    void 评分开关关闭_结果消费不启动() {
        runner(false).withBean(MatchRatingTables.SchemaSync.class, () -> RatingTestDatabase.H2_SCHEMA).run(context -> {
            BattleResultIngest ingest = context.getBean(BattleResultIngest.class);

            assertThat(ingest.isRunning()).isFalse();
            assertThat(ingest.consuming()).isFalse();
            assertThat(ingest.topic()).isEqualTo("game-battle-result-g9644");
            assertThat(context.getBean(ConsumerGroupProbe.class).views()).as("不消费就没有积压可报").isEmpty();
        });
    }

    @Test
    void 非缺省命名空间_结果topic随注入的KafkaNames() {
        runner(false).withPropertyValues("game.namespace=nstest").withBean(MatchRatingTables.SchemaSync.class, () -> RatingTestDatabase.H2_SCHEMA)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(BattleResultIngest.class).topic()).isEqualTo("nstest-battle-result-g9644");
                });
    }

    @Test
    void Kafka不可达_启动第9步不抛_至多等一个init_timeout_结果消费在后台等重试_停的时候不等满重试间隔() {
        runner(true).withBean(MatchRatingTables.SchemaSync.class, () -> RatingTestDatabase.H2_SCHEMA).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(ConsumerGroupProbe.class).views()).singleElement().satisfies(view -> {
                assertThat(view.target().consumer()).isEqualTo("match_rating");
                assertThat(view.target().group()).isEqualTo("game-match-rating");
                assertThat(view.target().topic()).isEqualTo("game-battle-result-g9644");
            });
            ResultConsumerControl control = context.getBean(ResultConsumerControl.class);
            BattleResultIngest ingest = context.getBean(BattleResultIngest.class);
            assertThat(ingest.isRunning()).as("上下文刷新不启动它").isFalse();

            long started = System.nanoTime();
            control.start(); // 生产里由 MatchLifecycle 在应用已启动事件上调
            long startMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
            try {
                assertThat(ingest.isRunning()).as("在后台每 30 s 重试核对 topic").isTrue();
                assertThat(ingest.consuming()).as("没核对通过之前不消费").isFalse();
                assertThat(startMs).as("第一次核对至多等 init-timeout（这里 1 s），不拖住启动").isLessThan(20_000);
                assertThat(context.getBean(RatingReader.class).loadCentiOrDefault(1)).as("评分读口不受 Kafka 影响").isEqualTo(150_000);
            } finally {
                long stopStarted = System.nanoTime();
                control.stop();
                assertThat(Duration.ofNanos(System.nanoTime() - stopStarted).toMillis()).as("不等满 30 s 的重试间隔").isLessThan(15_000);
            }
            assertThat(ingest.isRunning()).isFalse();
        });
    }
}
