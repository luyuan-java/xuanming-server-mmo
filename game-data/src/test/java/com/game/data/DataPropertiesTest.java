package com.game.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.GameNamespace;
import com.game.common.KafkaNames;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** 走 Spring Boot 真实的构造器绑定（缺省值、各 topic 各自的消费者缺省、校验、保留期启动约束 T-P3）。 */
class DataPropertiesTest {

    private static final KafkaNames KAFKA_NAMES = new KafkaNames(GameNamespace.of("game"));

    private static DataProperties bind(Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values)).bindOrCreate("game.data", DataProperties.class);
    }

    @Test
    void 什么都不配_各消费者取各自的缺省() {
        DataProperties p = bind(Map.of());

        assertThat(p.transactionLog().group()).as("没配：缺省组由注入的 KafkaNames 给出").isNull();
        assertThat(DataKafkaNamesGoldenTest.node(KAFKA_NAMES, Map.of()).transactionLogGroup()).isEqualTo("game-data-transaction-log");
        assertThat(p.transactionLog().maxPollRecords()).isEqualTo(500);
        assertThat(p.playerSnapshot().group()).isNull();
        assertThat(DataKafkaNamesGoldenTest.node(KAFKA_NAMES, Map.of()).playerSnapshotGroup()).isEqualTo("game-data-player-snapshot");
        assertThat(p.playerSnapshot().maxPollRecords()).isEqualTo(50);
        assertThat(p.playerSnapshot().insertChunk()).isEqualTo(10);
        assertThat(p.retention().transactionLog()).as("同主仓 defaultAuditTransactionLogDays").isEqualTo(Duration.ofDays(180));
        assertThat(p.retention().playerSnapshot()).as("同主仓 defaultAuditSnapshotDays").isEqualTo(Duration.ofDays(14));
        assertThat(p.retention().gmSnapshot()).as("Q11：代码缺省永久").isZero();
        assertThat(p.ops().maxWindow()).isEqualTo(Duration.ofDays(7));
        assertThat(p.recall().maxRows()).isEqualTo(10_000);
        assertThat(p.recall().ingestSlack()).as("长于 scene 缺省存盘周期 300 s").isEqualTo(Duration.ofMinutes(6));
    }

    @Test
    void 可以单独覆盖_非法值拒绝() {
        DataProperties p = bind(Map.of("game.data.player-snapshot.insert-chunk", "3",
                "game.data.retention.player-snapshot", "30d"));
        assertThat(p.playerSnapshot().insertChunk()).isEqualTo(3);
        assertThat(p.playerSnapshot().group()).as("只配别的字段时组仍是没配").isNull();
        assertThat(p.retention().playerSnapshot()).isEqualTo(Duration.ofDays(30));
        assertThat(bind(Map.of("game.data.transaction-log.group", "g2")).transactionLog().group()).isEqualTo("g2");

        assertThatThrownBy(() -> bind(Map.of("game.data.player-snapshot.max-poll-records", "0")))
                .isInstanceOf(BindException.class);
        assertThatThrownBy(() -> bind(Map.of("game.data.transaction-log.group", " ")))
                .isInstanceOf(BindException.class);
        assertThatThrownBy(() -> bind(Map.of("game.data.player-snapshot.group", "")))
                .as("显式空串也算空白：不当成没配").isInstanceOf(BindException.class);
        assertThatThrownBy(() -> bind(Map.of("game.data.ops.max-window", "0s"))).isInstanceOf(BindException.class);
        assertThatThrownBy(() -> bind(Map.of("game.data.recall.max-rows", "0"))).isInstanceOf(BindException.class);
        assertThatThrownBy(() -> bind(Map.of("game.data.recall.ingest-slack", "-1s"))).isInstanceOf(BindException.class);
    }

    @Test
    void 保留期约束_流水为0或不短于快照且快照非0_GM快照不受约束() {
        DataProperties p = bind(Map.of("game.data.retention.transaction-log", "180d",
                "game.data.retention.player-snapshot", "90d"));
        assertThat(p.retention().gmSnapshot()).isZero();
        assertThat(bind(Map.of("game.data.retention.transaction-log", "90d", "game.data.retention.player-snapshot", "90d",
                "game.data.retention.gm-snapshot", "30d")).retention().gmSnapshot()).isEqualTo(Duration.ofDays(30));
        assertThat(bind(Map.of("game.data.retention.transaction-log", "0s", "game.data.retention.player-snapshot", "0s"))
                .retention().playerSnapshot()).as("流水永久保留时快照随便设").isZero();

        assertThatThrownBy(() -> bind(Map.of("game.data.retention.transaction-log", "30d",
                "game.data.retention.player-snapshot", "90d"))).as("流水比快照短：回档窗口内解释不了差异")
                .isInstanceOf(BindException.class);
        assertThatThrownBy(() -> bind(Map.of("game.data.retention.player-snapshot", "0s")))
                .as("流水有限而快照永久").isInstanceOf(BindException.class);
        assertThatThrownBy(() -> bind(Map.of("game.data.retention.gm-snapshot", "-1s"))).isInstanceOf(BindException.class);
    }
}
