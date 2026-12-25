package com.game.match;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.match.gather.FingerprintMode;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * {@code game.match.*} 的缺省值、校验与绑定（match-spec §10.1）：缺省值与基线 yaml 相同；不合法的值在启动时拒绝；仓库里的 application.yaml 绑得进来
 * 且与代码缺省值一致（两处各写一份，这里钉住不漂移）。
 */
class MatchPropertiesTest {

    private static MatchProperties defaults() {
        return new MatchProperties(null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private static MatchProperties bind(Map<String, String> properties) {
        return new Binder(new MapConfigurationPropertySource(properties)).bind("game.match", MatchProperties.class).get();
    }

    @Test
    void 全部缺省值与规格表一致() {
        MatchProperties p = defaults();

        assertThat(p.worker().threads()).isEqualTo(16);
        assertThat(p.worker().queue()).isEqualTo(1024);
        assertThat(p.requestBudget()).isEqualTo(Duration.ofMillis(4500));
        assertThat(p.matcher().interval()).isEqualTo(Duration.ofMillis(500));
        assertThat(p.matcher().lockTtl()).isEqualTo(Duration.ofSeconds(10));
        assertThat(p.ticketTtl()).isEqualTo(Duration.ofHours(6));
        assertThat(p.readyTicketTtl()).isEqualTo(Duration.ofSeconds(60));
        assertThat(p.challengeTtl()).isEqualTo(Duration.ofSeconds(60));
        assertThat(p.rating().enabled()).isTrue();
        assertThat(p.rating().tolerance()).isEqualTo(new MatchProperties.Tolerance(100, 5, 100, 1000, 90));
        assertThat(p.rating().consumerGroup()).as("没配：由装配处取注入的 KafkaNames 给的 <ns>-match-rating（金样见 rating.MatchKafkaNamesGoldenTest）").isNull();
        assertThat(p.tableFingerprintMode()).isEqualTo(FingerprintMode.WARN);
        assertThat(p.gatherMaxInflight()).isEqualTo(256);
        assertThat(p.requeueBackoff()).isEqualTo(Duration.ofSeconds(2));
        assertThat(p.kafka()).isEqualTo(new MatchProperties.Kafka("127.0.0.1:9092", 1, (short) 1, Duration.ofSeconds(10)));
        assertThat(p.spectate()).as("观战：清扫 10 s 一轮、163 在途上限 128（spectate-spec §5.2）")
                .isEqualTo(new MatchProperties.Spectate(Duration.ofSeconds(10), 128));
    }

    @Test
    void 仓库里的application_yaml绑得进来_且与代码缺省值逐项相同() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        for (PropertySource<?> source : new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yaml"))) {
            environment.getPropertySources().addLast(source);
        }

        MatchProperties fromYaml = Binder.get(environment).bind("game.match", MatchProperties.class).get();

        // 环境变量可能改了 Kafka 的两个占位符，其余必须与代码缺省值相同
        MatchProperties d = defaults();
        assertThat(fromYaml.worker()).isEqualTo(d.worker());
        assertThat(fromYaml.requestBudget()).isEqualTo(d.requestBudget());
        assertThat(fromYaml.matcher()).isEqualTo(d.matcher());
        assertThat(fromYaml.ticketTtl()).isEqualTo(d.ticketTtl());
        assertThat(fromYaml.readyTicketTtl()).isEqualTo(d.readyTicketTtl());
        assertThat(fromYaml.challengeTtl()).isEqualTo(d.challengeTtl());
        assertThat(fromYaml.rating()).isEqualTo(d.rating());
        assertThat(fromYaml.tableFingerprintMode()).isEqualTo(d.tableFingerprintMode());
        assertThat(fromYaml.gatherMaxInflight()).isEqualTo(d.gatherMaxInflight());
        assertThat(fromYaml.requeueBackoff()).isEqualTo(d.requeueBackoff());
        assertThat(fromYaml.kafka().replicationFactor()).isEqualTo(d.kafka().replicationFactor());
        assertThat(fromYaml.kafka().initTimeout()).isEqualTo(d.kafka().initTimeout());
        assertThat(fromYaml.spectate()).isEqualTo(d.spectate());
        assertThat(environment.getProperty("game.match.spectate.sweep-interval")).as("yaml 里显式写着这两个键，不是靠代码缺省").isEqualTo("10s");
        assertThat(environment.getProperty("game.match.spectate.max-inflight")).isEqualTo("128");
        assertThat(environment.getProperty("dubbo.protocol.port")).isEqualTo(System.getenv().getOrDefault("GAME_MATCH_RPC_PORT", "20888"));
        assertThat(environment.getProperty("server.port")).isEqualTo(System.getenv().getOrDefault("SERVER_PORT", "18113"));
    }

    @Test
    void 短横线键名与枚举都按Spring的宽松规则绑定() {
        Map<String, String> properties = new HashMap<>();
        properties.put("game.match.worker.threads", "4");
        properties.put("game.match.worker.queue", "32");
        properties.put("game.match.request-budget", "3s");
        properties.put("game.match.matcher.interval", "200ms");
        properties.put("game.match.matcher.lock-ttl", "5s");
        properties.put("game.match.ticket-ttl", "1h");
        properties.put("game.match.ready-ticket-ttl", "30s");
        properties.put("game.match.challenge-ttl", "45s");
        properties.put("game.match.rating.enabled", "false");
        properties.put("game.match.rating.tolerance.base", "50");
        properties.put("game.match.rating.tolerance.step-seconds", "10");
        properties.put("game.match.rating.tolerance.max-wait-seconds", "120");
        properties.put("game.match.rating.consumer-group", "g2");
        properties.put("game.match.table-fingerprint-mode", "enforce");
        properties.put("game.match.gather-max-inflight", "8");
        properties.put("game.match.requeue-backoff", "0s");
        properties.put("game.match.kafka.bootstrap-servers", "kafka:19092");
        properties.put("game.match.kafka.topic-generation", "3");
        properties.put("game.match.kafka.replication-factor", "2");
        properties.put("game.match.kafka.init-timeout", "4s");
        properties.put("game.match.spectate.sweep-interval", "2500ms");
        properties.put("game.match.spectate.max-inflight", "16");

        MatchProperties p = bind(properties);

        assertThat(p.worker()).isEqualTo(new MatchProperties.Worker(4, 32));
        assertThat(p.requestBudget()).isEqualTo(Duration.ofSeconds(3));
        assertThat(p.matcher()).isEqualTo(new MatchProperties.Matcher(Duration.ofMillis(200), Duration.ofSeconds(5)));
        assertThat(p.ticketTtl()).isEqualTo(Duration.ofHours(1));
        assertThat(p.readyTicketTtl()).isEqualTo(Duration.ofSeconds(30));
        assertThat(p.challengeTtl()).isEqualTo(Duration.ofSeconds(45));
        assertThat(p.rating().enabled()).isFalse();
        assertThat(p.rating().tolerance()).as("没给的两项取缺省").isEqualTo(new MatchProperties.Tolerance(50, 10, 100, 1000, 120));
        assertThat(p.rating().consumerGroup()).isEqualTo("g2");
        assertThat(p.tableFingerprintMode()).isEqualTo(FingerprintMode.ENFORCE);
        assertThat(p.gatherMaxInflight()).isEqualTo(8);
        assertThat(p.requeueBackoff()).as("0 = 关闭退避").isEqualTo(Duration.ZERO);
        assertThat(p.kafka()).isEqualTo(new MatchProperties.Kafka("kafka:19092", 3, (short) 2, Duration.ofSeconds(4)));
        assertThat(p.spectate()).isEqualTo(new MatchProperties.Spectate(Duration.ofMillis(2500), 16));
    }

    @Test
    void 指纹模式写错_绑定失败即拒启() {
        assertThatThrownBy(() -> bind(Map.of("game.match.table-fingerprint-mode", "reject"))).isInstanceOf(BindException.class);
        assertThat(bind(Map.of("game.match.table-fingerprint-mode", "OFF")).tableFingerprintMode()).isEqualTo(FingerprintMode.OFF);
    }

    @Test
    void 构造器里的校验经绑定同样生效() {
        assertThatThrownBy(() -> bind(Map.of("game.match.request-budget", "6s"))).isInstanceOf(BindException.class)
                .rootCause().hasMessageContaining("request-budget");
    }

    @Test
    void 请求预算必须在500ms到4500ms之间() {
        assertThat(budget(Duration.ofMillis(500)).requestBudget()).isEqualTo(Duration.ofMillis(500));
        assertThat(budget(Duration.ofMillis(4500)).requestBudget()).isEqualTo(Duration.ofMillis(4500));
        assertThatThrownBy(() -> budget(Duration.ofMillis(499))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("request-budget");
        assertThatThrownBy(() -> budget(Duration.ofMillis(4501))).as("gate 调 match 的超时是 5 s").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> budget(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
    }

    private static MatchProperties budget(Duration budget) {
        return new MatchProperties(null, budget, null, null, null, null, null, null, null, null, null, null);
    }

    @Test
    void 工作池与在途上限必须为正() {
        assertThatThrownBy(() -> new MatchProperties.Worker(0, null)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("worker.threads");
        assertThatThrownBy(() -> new MatchProperties.Worker(null, -1)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("worker.queue");
        assertThatThrownBy(() -> new MatchProperties(null, null, null, null, null, null, null, null, 0, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("gather-max-inflight");
    }

    @Test
    void 凑单间隔为正_锁TTL不短于间隔且不短于1秒() {
        assertThatThrownBy(() -> new MatchProperties.Matcher(Duration.ZERO, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MatchProperties.Matcher(null, Duration.ofMillis(900))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("lock-ttl");
        assertThatThrownBy(() -> new MatchProperties.Matcher(Duration.ofSeconds(3), Duration.ofSeconds(2))).isInstanceOf(IllegalArgumentException.class);
        assertThat(new MatchProperties.Matcher(Duration.ofSeconds(1), Duration.ofSeconds(1)).lockTtl()).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void 排队票据的TTL必须比最长的matched_TTL长() {
        assertThatThrownBy(() -> new MatchProperties(null, null, null, Duration.ofSeconds(96), null, null, null, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ticket-ttl");
        assertThat(new MatchProperties(null, null, null, Duration.ofSeconds(97), null, null, null, null, null, null, null, null).ticketTtl())
                .isEqualTo(Duration.ofSeconds(97));
        assertThatThrownBy(() -> new MatchProperties(null, null, null, null, Duration.ZERO, null, null, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ready-ticket-ttl");
        assertThatThrownBy(() -> new MatchProperties(null, null, null, null, null, Duration.ofNanos(1), null, null, null, null, null, null))
                .as("不足 1 ms 的 TTL 下发给 Redis 会变成 0").isInstanceOf(IllegalArgumentException.class).hasMessageContaining("challenge-ttl");
    }

    @Test
    void 退避可以为0_不能为负_不能超过60秒() {
        assertThat(backoff(Duration.ZERO).requeueBackoff()).isEqualTo(Duration.ZERO);
        assertThat(backoff(Duration.ofSeconds(60)).requeueBackoff()).isEqualTo(Duration.ofSeconds(60));
        assertThatThrownBy(() -> backoff(Duration.ofMillis(-1))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("requeue-backoff");
        assertThatThrownBy(() -> backoff(Duration.ofSeconds(61))).isInstanceOf(IllegalArgumentException.class);
    }

    private static MatchProperties backoff(Duration backoff) {
        return new MatchProperties(null, null, null, null, null, null, null, null, null, backoff, null, null);
    }

    @Test
    void 容差曲线_0或漏配按缺省_负数拒绝() {
        assertThat(new MatchProperties.Tolerance(0, 0, 0, 0, 0)).isEqualTo(new MatchProperties.Tolerance(100, 5, 100, 1000, 90));
        assertThat(new MatchProperties.Tolerance(50, null, 25, 400, 30)).isEqualTo(new MatchProperties.Tolerance(50, 5, 25, 400, 30));
        assertThatThrownBy(() -> new MatchProperties.Tolerance(-1, null, null, null, null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rating.tolerance.base");
        assertThatThrownBy(() -> new MatchProperties.Tolerance(null, null, null, null, -90)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-wait-seconds");
    }

    @Test
    void Kafka连接_空白按缺省_代次与副本数至少为1() {
        assertThat(new MatchProperties.Kafka("  ", null, null, null).bootstrapServers()).isEqualTo("127.0.0.1:9092");
        assertThat(new MatchProperties.Kafka(" kafka:9092 ", 2, (short) 3, Duration.ofSeconds(1)))
                .isEqualTo(new MatchProperties.Kafka("kafka:9092", 2, (short) 3, Duration.ofSeconds(1)));
        assertThatThrownBy(() -> new MatchProperties.Kafka(null, 0, null, null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("topic-generation");
        assertThatThrownBy(() -> new MatchProperties.Kafka(null, null, (short) 0, null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("replication-factor");
        assertThatThrownBy(() -> new MatchProperties.Kafka(null, null, null, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("init-timeout");
    }

    @Test
    void 观战_清扫间隔必须为正且不小于1毫秒_在途上限至少为1_不合法即拒启() {
        assertThat(new MatchProperties.Spectate(null, null)).isEqualTo(new MatchProperties.Spectate(Duration.ofSeconds(10), 128));
        assertThat(new MatchProperties.Spectate(Duration.ofMillis(1), 1)).as("下界都合法")
                .satisfies(s -> assertThat(s.sweepInterval()).isEqualTo(Duration.ofMillis(1)))
                .satisfies(s -> assertThat(s.maxInflight()).isEqualTo(1));

        assertThatThrownBy(() -> new MatchProperties.Spectate(Duration.ZERO, null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("game.match.spectate.sweep-interval");
        assertThatThrownBy(() -> new MatchProperties.Spectate(Duration.ofSeconds(-10), null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("spectate.sweep-interval");
        assertThatThrownBy(() -> new MatchProperties.Spectate(Duration.ofNanos(999_999), null)).as("不足 1 ms：定时器的间隔会变成 0")
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("spectate.sweep-interval");
        assertThatThrownBy(() -> new MatchProperties.Spectate(null, 0)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("game.match.spectate.max-inflight");
        assertThatThrownBy(() -> new MatchProperties.Spectate(null, -1)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("spectate.max-inflight");
    }

    @Test
    void 观战的校验经绑定同样生效_只配一项时另一项取缺省() {
        assertThatThrownBy(() -> bind(Map.of("game.match.spectate.sweep-interval", "0s"))).isInstanceOf(BindException.class)
                .rootCause().hasMessageContaining("spectate.sweep-interval");
        assertThatThrownBy(() -> bind(Map.of("game.match.spectate.max-inflight", "0"))).isInstanceOf(BindException.class)
                .rootCause().hasMessageContaining("spectate.max-inflight");
        assertThat(bind(Map.of("game.match.spectate.max-inflight", "4")).spectate())
                .isEqualTo(new MatchProperties.Spectate(Duration.ofSeconds(10), 4));
        assertThat(bind(Map.of("game.match.spectate.sweep-interval", "30s")).spectate())
                .isEqualTo(new MatchProperties.Spectate(Duration.ofSeconds(30), 128));
        assertThat(bind(Map.of("game.match.gather-max-inflight", "8")).spectate()).as("整段都没配：缺省")
                .isEqualTo(new MatchProperties.Spectate(Duration.ofSeconds(10), 128));
    }

    @Test
    void 消费组空白视为没配_配了去首尾空白() {
        assertThat(new MatchProperties.Rating(null, null, "  ").consumerGroup()).isNull();
        assertThat(new MatchProperties.Rating(null, null, " g ").consumerGroup()).isEqualTo("g");
    }
}
