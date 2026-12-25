package com.game.discovery.startup;

import com.game.common.RunMode;
import com.game.common.startup.ProductionGate;
import com.game.common.startup.ProductionGate.Finding;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;

/**
 * 20 个服务进程的启动入口：打一行启动横幅，过了生产配置自检（{@link ProductionGate}）才创建 bean、打开端口。
 *
 * <p>自检只挂在 main 里、不做成自动装配：起 Spring 上下文的单测多数不设运行模式（等于 prod），自动装配会把它们全挡掉。
 * 每个 {@code *Application} 都走这里由 game-ops 的 {@code ServiceSecretUsageTest} 钉住。
 */
public final class ServiceLauncher {

    private static final Logger log = LoggerFactory.getLogger(ServiceLauncher.class);

    /**
     * 控制台日志：镜像里设了 {@code GAME_LOG_FORMAT=logstash}，容器一行一条 JSON（采集与看板按它的字段取数）；本机不设就是 Boot 的文本。
     * 是优先级最低的来源，各服务的 yaml 与环境变量都盖得过。
     */
    static final Map<String, Object> LOGGING = Map.of(
            "logging.structured.format.console", "${GAME_LOG_FORMAT:}",
            "logging.structured.json.add.service", "${spring.application.name}",
            "logging.structured.json.add.pod", "${GAME_POD_NAME:${HOSTNAME:}}",
            "logging.structured.json.stacktrace.max-length", "8192");

    private ServiceLauncher() {
    }

    public static ConfigurableApplicationContext run(Class<?> application, String[] args) {
        // 有自己的表的服务在 main 第一行就处理完 --migrate 退出了；走到这里的没有表。不拦的话，发布步骤会把整个服务起起来、永不结束
        if (Arrays.asList(args).contains("--migrate")) {
            log.info("{} owns no tables, nothing to migrate", application.getSimpleName());
            System.exit(0);
        }
        SpringApplication app = new SpringApplication(application);
        app.setDefaultProperties(LOGGING);
        app.addInitializers(new GateInitializer());
        return runKeepingBroken(app, args);
    }

    /** Boot 在启动完成那一刻把存活状态置成正常，会盖掉启动途中已经判定的「只能换一个进程」（如节点号被占走）；起完再补发一次。 */
    static ConfigurableApplicationContext runKeepingBroken(SpringApplication app, String... args) {
        AtomicBoolean broken = new AtomicBoolean();
        app.addListeners(event -> {
            if (event instanceof AvailabilityChangeEvent<?> change && change.getState() == LivenessState.BROKEN) {
                broken.set(true);
            }
        });
        ConfigurableApplicationContext context = app.run(args);
        if (broken.get()) {
            AvailabilityChangeEvent.publish(context, LivenessState.BROKEN);
        }
        return context;
    }

    /** 对一份配置跑生产自检；game-ops 的部署前检查用渲染出来的容器环境变量走同一条路。 */
    public static List<Finding> inspect(ConfigurableEnvironment environment) {
        Map<String, String> logLevels = Binder.get(environment)
                .bind("logging.level", Bindable.mapOf(String.class, String.class)).orElse(Map.of());
        String application = applicationName(environment);
        return ProductionGate.inspect(application.substring(application.indexOf('-') + 1), key -> setting(environment, key), logLevels);
    }

    /** SpringApplication 按泛型实参核对上下文类型，这里不能写成 lambda。 */
    static final class GateInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {

        @Override
        public void initialize(ConfigurableApplicationContext context) {
            ConfigurableEnvironment environment = context.getEnvironment();
            RunMode mode = RunMode.parse(setting(environment, "game.run-mode"));
            Properties build = buildInfo(context.getClassLoader());
            log.info("service starting service={} release={} commit={} contract={} run_mode={}", applicationName(environment),
                    build.getProperty("build.release", "unknown"), build.getProperty("build.commit", "unknown"),
                    build.getProperty("build.contract", "unknown"), mode.name().toLowerCase(Locale.ROOT));
            List<Finding> findings = inspect(environment);
            String blocking = findings.stream().filter(Finding::blocking).map(Finding::toString).collect(Collectors.joining("; "));
            String warnings = findings.stream().filter(f -> !f.blocking()).map(Finding::toString).collect(Collectors.joining("; "));
            if (!warnings.isEmpty()) {
                log.warn("production gate warnings: {}", warnings);
            }
            if (blocking.isEmpty()) {
                return;
            }
            if (mode == RunMode.PROD) {
                throw new IllegalStateException("production gate refuses to start " + applicationName(environment) + ": " + blocking);
            }
            log.warn("production gate would refuse this configuration in prod: {}", blocking);
        }
    }

    private static String applicationName(Environment environment) {
        String name = setting(environment, "spring.application.name");
        if (name == null || name.isBlank()) {
            throw new IllegalStateException("spring.application.name is missing, the production gate cannot tell which service this is");
        }
        return name.strip();
    }

    /** yaml 里没有缺省值的占位符（如 {@code ${MMORPG_SQL_USERNAME}}）指向的变量没设时 getProperty 会抛，等同没配。 */
    public static String setting(Environment environment, String key) {
        try {
            return environment.getProperty(key);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Properties buildInfo(ClassLoader loader) {
        Properties properties = new Properties();
        try (InputStream in = loader.getResourceAsStream("META-INF/build-info.properties")) {
            if (in != null) {
                properties.load(in);
            }
        } catch (IOException e) {
            log.warn("cannot read build-info.properties", e);
        }
        return properties;
    }
}
