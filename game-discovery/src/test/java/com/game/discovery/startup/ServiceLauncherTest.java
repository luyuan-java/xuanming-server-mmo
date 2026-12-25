package com.game.discovery.startup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNoException;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.common.startup.ProductionGate.Finding;
import com.game.discovery.startup.ServiceLauncher.GateInitializer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ApplicationAvailabilityBean;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.logging.logback.StructuredLogEncoder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/** 启动入口：生产拒启、开发只告警；环境变量写法与没有缺省值的占位符都认得。 */
class ServiceLauncherTest {

    private static GenericApplicationContext context(Map<String, Object> properties) {
        GenericApplicationContext context = new GenericApplicationContext();
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", properties));
        context.setEnvironment(environment);
        return context;
    }

    @Test
    void 生产缺秘密_在建bean之前拒启_并点名() {
        GenericApplicationContext context = context(Map.of("spring.application.name", "game-battle", "game.run-mode", "prod"));

        assertThatIllegalStateException().isThrownBy(() -> new GateInitializer().initialize(context))
                .withMessageContaining("refuses to start game-battle").withMessageContaining("GAME_BATTLE_TOKEN_SECRET: missing");
    }

    @Test
    void 没写运行模式按生产() {
        assertThatIllegalStateException().isThrownBy(() -> new GateInitializer().initialize(context(Map.of("spring.application.name", "game-battle"))));
    }

    @Test
    void 开发模式同样的配置只告警() {
        GenericApplicationContext context = context(Map.of("spring.application.name", "game-battle", "game.run-mode", "dev"));

        assertThatNoException().isThrownBy(() -> new GateInitializer().initialize(context));
    }

    @Test
    void 没有服务名不放行() {
        assertThatIllegalStateException().isThrownBy(() -> new GateInitializer().initialize(context(Map.of("game.run-mode", "dev"))))
                .withMessageContaining("spring.application.name");
    }

    @Test
    void 开关用环境变量写法给出也认得_占位符没有缺省值时当没配() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("yaml", Map.of(
                "spring.application.name", "game-chat",
                "spring.datasource.url", "jdbc:mysql://tidb:4000/game",
                "spring.datasource.username", "${UNIT_TEST_UNSET_USERNAME}",
                "game.chat.content-guard-enabled", "${GAME_CHAT_CONTENT_GUARD_ENABLED:false}",
                "logging.level.com.game", "TRACE")));
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("systemEnvironment-test",
                Map.of("GAME_CHAT_CONTENT_GUARD_ENABLED", "true")));

        assertThat(ServiceLauncher.inspect(environment)).filteredOn(Finding::blocking).extracting(Finding::key)
                .contains("spring.datasource.username", "logging.level.com.game", "GAME_DUBBO_SECRET")
                .doesNotContain("game.chat.content-guard-enabled");
    }

    /** 启动途中就判定只能换进程（节点号被占走、battle 没等到房间就丢了租约）：发生在 Boot 报「启动完成、存活正常」之前。 */
    @Configuration(proxyBeanMethods = false)
    static class Availability {
        @Bean
        ApplicationAvailabilityBean availability() {
            return new ApplicationAvailabilityBean();
        }

        @Bean
        InitializingBean worker(ApplicationEventPublisher events, @Value("${broken}") boolean broken) {
            return () -> {
                if (broken) {
                    AvailabilityChangeEvent.publish(events, this, LivenessState.BROKEN);
                }
            };
        }
    }

    private static LivenessState livenessAfterStart(boolean broken) {
        SpringApplication app = new SpringApplication(Availability.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        try (ConfigurableApplicationContext context = ServiceLauncher.runKeepingBroken(app, "--broken=" + broken)) {
            return context.getBean(ApplicationAvailability.class).getLivenessState();
        }
    }

    @Test
    void 启动途中判定只能重启的_起完存活状态仍是坏的_没判定的正常() {
        assertThat(livenessAfterStart(true)).isEqualTo(LivenessState.BROKEN);
        assertThat(livenessAfterStart(false)).isEqualTo(LivenessState.CORRECT);
    }

    private static StandardEnvironment logging(Map<String, Object> container) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("container", container));
        environment.getPropertySources().addLast(new MapPropertySource("defaultProperties", ServiceLauncher.LOGGING));
        return environment;
    }

    /** 用 Boot 自己的编码器写一行：属性名写错时对应的字段就不在了。 */
    @Test
    void 容器日志一行一条JSON_带服务名_Pod名与追踪字段_堆栈有上限() throws Exception {
        StandardEnvironment environment = logging(Map.of("spring.application.name", "game-chat", "GAME_LOG_FORMAT", "logstash",
                "GAME_POD_NAME", "game-chat-0"));
        LoggerContext context = new LoggerContext();
        context.putObject(Environment.class.getName(), environment);
        StructuredLogEncoder encoder = new StructuredLogEncoder();
        encoder.setContext(context);
        encoder.setFormat(environment.getProperty("logging.structured.format.console"));
        encoder.start();
        LoggingEvent event = new LoggingEvent("caller", context.getLogger("com.game.chat.Unit"), Level.ERROR, "said {}",
                new IllegalStateException("x".repeat(20_000)), new Object[] {"\"hi\"\nthere"});
        event.setMDCPropertyMap(Map.of("trace_id", "0af7651916cd43dd8448eb211c80319c", "player_id", "18446744073709551615"));

        String text = new String(encoder.encode(event), StandardCharsets.UTF_8);

        assertThat(text.strip()).as("一条日志只占一行").doesNotContain("\n");
        JsonNode line = new ObjectMapper().readTree(text);
        assertThat(line.path("service").asText()).isEqualTo("game-chat");
        assertThat(line.path("pod").asText()).isEqualTo("game-chat-0");
        assertThat(line.path("level").asText()).isEqualTo("ERROR");
        assertThat(line.path("logger_name").asText()).isEqualTo("com.game.chat.Unit");
        assertThat(line.path("message").asText()).isEqualTo("said \"hi\"\nthere");
        assertThat(line.path("trace_id").asText()).isEqualTo("0af7651916cd43dd8448eb211c80319c");
        assertThat(line.path("player_id").isTextual()).as("写成数字会丢精度").isTrue();
        assertThat(line.path("stack_trace").asText()).hasSizeBetween(1, 8192);
    }

    @Test
    void 本机不设格式就是文本() {
        assertThat(logging(Map.of("spring.application.name", "game-chat")).getProperty("logging.structured.format.console")).isEmpty();
    }
}
