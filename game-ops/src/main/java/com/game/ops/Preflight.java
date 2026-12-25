package com.game.ops;

import com.game.common.RunMode;
import com.game.common.startup.ProductionGate.Finding;
import com.game.common.startup.ServiceSecret;
import com.game.common.token.GateSessionIdentityAuth;
import com.game.discovery.startup.ServiceLauncher;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BinaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * 部署前检查：只看随环境变化的东西（values、秘密、镜像），不写集群。每个服务的生产自检与进程启动时是同一份代码：
 * 渲染出来的容器环境变量叠到该服务自己的 application.yaml 上，再走 {@link ServiceLauncher#inspect}。
 * chart 结构（更新策略、宽限期、PDB、探针、网络策略）由仓库里的静态守卫在 CI 查，这里不重复。
 */
final class Preflight {

    enum Profile {
        /** 本机 / CI 集群：生产自检只提醒。 */
        DEV,
        STAGING,
        PROD
    }

    /** 不可变 tag：发布 {@code vX.Y.Z[-pre]-<sha12>}，快照 {@code <sha12>}。 */
    private static final Pattern IMMUTABLE_TAG = Pattern.compile("(v[0-9]+\\.[0-9]+\\.[0-9]+(-[0-9A-Za-z.-]+)?-)?[0-9a-f]{12}");
    private static final Pattern DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");
    /** 自己建 topic 的服务 → 它的 Kafka 配置前缀。副本数在 topic 建好之后就改不动了。 */
    private static final Map<String, String> TOPIC_OWNERS = Map.of("data", "game.audit", "battle", "game.battle.result", "match", "game.match.kafka");
    /** 全部服务必须同值，不同就是各连各的。 */
    private static final List<String> SHARED_VARIABLES = List.of("GAME_NAMESPACE", "GAME_RUN_MODE", "GAME_REDIS_ADDRESS", "GAME_MYSQL_HOST",
            "GAME_MYSQL_PORT", "GAME_KAFKA_BOOTSTRAP_SERVERS", "GAME_AUDIT_TOPIC_GENERATION", "GAME_BATTLE_RESULT_TOPIC_GENERATION");
    private static final int MIN_BROKERS = 3;
    /** 保留期写 0 = 永久保留。运维快照缺省就是永久（撤销依据），不在此列。 */
    private static final List<String> UNBOUNDED_IF_ZERO = List.of("game.data.retention.transaction-log", "game.data.retention.player-snapshot");

    /** 一个服务进程启动时的样子。 */
    private record Service(String name, Manifests.Container container, Map<String, String> environment, ConfigurableEnvironment configuration) {

        String setting(String key) {
            String value = ServiceLauncher.setting(configuration, key);
            return value == null ? "" : value.strip();
        }

        boolean wired(ServiceSecret secret) {
            return Manifests.secretRefs(container).stream().anyMatch(ref -> ref.variable().equals(secret.name()));
        }
    }

    private final Profile profile;
    private final Manifests manifests;
    private final Map<String, String> pinnedImages;
    private final BinaryOperator<String> secrets;
    private final List<Service> services = new ArrayList<>();
    private final List<Finding> findings = new ArrayList<>();

    private Preflight(Profile profile, Manifests manifests, Map<String, String> pinnedImages, BinaryOperator<String> secrets) {
        this.profile = profile;
        this.manifests = manifests;
        this.pinnedImages = pinnedImages;
        this.secrets = secrets;
    }

    /**
     * @param repo         仓库检出，取各服务的 application.yaml；必须与镜像是同一个提交
     * @param pinnedImages 模块 → 发布时记下的 {@code 仓库@sha256:…}；空表 = 没有发布制品，只查 tag 是否不可变
     * @param secrets      （Secret 名，键）→ 取值，没有返回 null；离线时用 {@link #sampleSecrets}
     */
    static List<Finding> inspect(Path repo, Profile profile, Manifests manifests, Map<String, String> pinnedImages, BinaryOperator<String> secrets) {
        Preflight preflight = new Preflight(profile, manifests, pinnedImages, secrets);
        for (Manifests.Container container : manifests.containers()) {
            preflight.references(container, Set.of());
            preflight.image(container);
            if (container.service()) {
                preflight.service(repo, container);
            }
        }
        if (preflight.services.isEmpty()) {
            throw OpsFailure.unusable("the rendered manifests contain no game service");
        }
        preflight.versions();
        preflight.writerSlots();
        preflight.secretCounterparts();
        preflight.sharedVariables();
        preflight.kafka();
        preflight.ingress();
        preflight.nodePorts();
        return List.copyOf(preflight.findings);
    }

    /**
     * 退回旧版本之前：它要的秘密键还在不在，槽位口令数还对不对得上。撤过键、加过槽位，旧版本的 Pod 就起不来。
     * 别的规矩不查：那个版本上过线，拿现在的规矩去量只会误拦。
     */
    static List<Finding> inspectRollback(Path repo, Manifests target, BinaryOperator<String> secrets) {
        Preflight preflight = new Preflight(Profile.PROD, target, Map.of(), secrets);
        Set<String> required = requiredSecrets(repo, target);
        target.containers().forEach(container -> preflight.references(container, required));
        preflight.writerSlots();
        return List.copyOf(preflight.findings);
    }

    /** 离线检查用的取值：每个键一个，强度足够，互不相同；槽位口令按名册给够。 */
    static BinaryOperator<String> sampleSecrets(Manifests manifests) {
        KeyPair identity = GateSessionIdentityAuth.generateKeyPair();
        Map<String, Integer> slots = manifests.writerSlots();
        return (secret, key) -> {
            if (key.equals(Workloads.SLOT_PASSWORDS)) {
                Integer count = slots.get(secret.replace(Workloads.SLOT_SECRET_SUFFIX, ""));
                return Kube.JSON.valueToTree(Collections.nCopies(count == null ? 0 : count, "sample")).toString();
            }
            if (key.equals(ServiceSecret.GAME_GATE_IDENTITY_PRIVATE_KEY.name())) {
                return GateSessionIdentityAuth.encodePrivateKeyBase64(identity.getPrivate());
            }
            if (key.equals(ServiceSecret.GAME_GATE_IDENTITY_PUBLIC_KEYS.name())) {
                return GateSessionIdentityAuth.encodePublicKeyBase64(identity.getPublic());
            }
            try {
                return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest((secret + '/' + key).getBytes(StandardCharsets.UTF_8)));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        };
    }

    /** 按这份渲染结果里各服务的配置，必须有的秘密。 */
    static Set<String> requiredSecrets(Path repo, Manifests manifests) {
        // 本工具自己要用：开关区与逐台替换都经 game-data 的运维接口
        Set<String> required = new TreeSet<>(Set.of(ServiceSecret.GAME_ADMIN_TOKEN.name()));
        for (Manifests.Container container : manifests.containers()) {
            if (container.service()) {
                ConfigurableEnvironment configuration = configuration(repo, container.module(), manifests.environment(container, (secret, key) -> null));
                String service = container.module().substring(Workloads.PREFIX.length());
                Arrays.stream(ServiceSecret.values()).filter(secret -> secret.requiredBy(service, key -> ServiceLauncher.setting(configuration, key)))
                        .forEach(secret -> required.add(secret.name()));
            }
        }
        return required;
    }

    /**
     * 引用的 Secret 键不存在时 Pod 起不来（CreateContainerConfigError），而且只有 describe 才看得见。
     *
     * @param required 清单里写成可选、但按配置必须有的键：没有的话进程自己拒启
     */
    private void references(Manifests.Container container, Set<String> required) {
        if (container.spec().path("envFrom").findValue("secretRef") != null) {
            fail(container.workload(), "takes a whole Secret through envFrom; list only the keys this service needs");
        }
        for (Manifests.SecretRef ref : Manifests.secretRefs(container)) {
            if ((!ref.optional() || required.contains(ref.key())) && secrets.apply(ref.secret(), ref.key()) == null) {
                fail(container.workload(), "secret " + ref.secret() + " has no key " + ref.key() + ", the pod would not start");
            }
        }
    }

    private void image(Manifests.Container container) {
        String image = container.image();
        String module = container.module();
        if (!module.startsWith(Workloads.PREFIX)) {
            return;
        }
        String pinned = pinnedImages.get(module);
        if (!pinnedImages.isEmpty()) {
            if (!image.equals(pinned)) {
                fail(container.workload(), pinned == null ? "image " + module + " is not part of the release"
                        : "image is " + image + ", the release has " + pinned);
            }
            return;
        }
        int at = image.indexOf('@');
        String tag = tag(image);
        if (at >= 0 ? !DIGEST.matcher(image.substring(at + 1)).matches() : !IMMUTABLE_TAG.matcher(tag).matches()) {
            fail(container.workload(), "image " + image + " is not pinned; use a digest or an immutable tag (vX.Y.Z-<sha12> or <sha12>)");
        }
    }

    /** 没有发布制品时，全部镜像至少得是同一个 tag。 */
    private void versions() {
        Set<String> tags = manifests.containers().stream().filter(c -> c.module().startsWith(Workloads.PREFIX) && c.image().indexOf('@') < 0)
                .map(c -> tag(c.image())).collect(Collectors.toCollection(TreeSet::new));
        if (tags.size() > 1) {
            fail("images", "more than one version is being deployed: " + String.join(", ", tags));
        }
    }

    /** 槽位口令缺了或不够数：登记容器和发布前的授权任务都会失败，而且只在 Pod 日志里看得见。 */
    private void writerSlots() {
        manifests.writerSlots().forEach((workload, slots) -> {
            String secret = workload + Workloads.SLOT_SECRET_SUFFIX;
            int passwords = Secrets.slotPasswords(secrets.apply(secret, Workloads.SLOT_PASSWORDS)).size();
            if (passwords != slots) {
                fail(workload, "secret " + secret + " holds " + passwords + " passwords for " + slots + " writer slots; "
                        + (passwords < slots ? "run deploy secrets first" : "writerSlots may only grow"));
            }
        });
    }

    private static String tag(String image) {
        return image.substring(image.lastIndexOf(':') + 1);
    }

    private void service(Path repo, Manifests.Container container) {
        Map<String, String> environment = manifests.environment(container, secrets);
        if ("true".equals(container.podLabels().path(Workloads.SQL_WRITER_LABEL).asText())) {
            environment.putIfAbsent("SPRING_DATASOURCE_USERNAME", "assigned-to-the-pod-at-boot");
            environment.putIfAbsent("SPRING_DATASOURCE_PASSWORD", "assigned-to-the-pod-at-boot");
        }
        ConfigurableEnvironment configuration = configuration(repo, container.module(), environment);
        Service service = new Service(container.module().substring(Workloads.PREFIX.length()), container, environment, configuration);
        services.add(service);
        // 渲染出来的是 prod 模式时照样拦：那个进程自己也会拒启，与命令行说这是什么环境无关
        boolean prodMode = RunMode.parse(service.setting("game.run-mode")) == RunMode.PROD;
        for (Finding finding : ServiceLauncher.inspect(configuration)) {
            findings.add(new Finding(finding.blocking() && (prodMode || profile != Profile.DEV), container.workload() + " " + finding.key(),
                    finding.message()));
        }
        if (profile != Profile.DEV && !prodMode) {
            fail(container.workload(), "GAME_RUN_MODE must be prod; anything else lets GM commands through");
        }
        if (profile == Profile.PROD && environment.containsKey(ServiceSecret.GAME_LOGIN_DEV_PASSWORD.name())) {
            warn(container.workload(), "GAME_LOGIN_DEV_PASSWORD is set but unused in prod; remove it");
        }
        for (String key : UNBOUNDED_IF_ZERO) {
            if (profile == Profile.PROD && service.setting(key).matches("0(ms|s|m|h|d)?")) {
                warn(container.workload(), key + " is 0, the table grows forever");
            }
        }
    }

    /** 按 Spring Boot 的规则得到进程看到的配置：容器环境变量盖在服务自己的 application.yaml 上，本机的环境变量不算。 */
    static ConfigurableEnvironment configuration(Path repo, String module, Map<String, String> environment) {
        Path resources = repo.resolve(module).resolve("src/main/resources").toAbsolutePath().normalize();
        if (!Files.isRegularFile(resources.resolve("application.yaml"))) {
            throw OpsFailure.unusable("no application.yaml for " + module + " under " + repo + "; pass the repository checkout with --repo");
        }
        StandardEnvironment configuration = new StandardEnvironment();
        configuration.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        configuration.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, new HashMap<>(environment)));
        configuration.getPropertySources().addFirst(new MapPropertySource("preflight", Map.of("spring.config.location", resources.toUri().toString())));
        ConfigDataEnvironmentPostProcessor.applyTo(configuration);
        // 进程里 SpringApplication 也会挂上它：有了它，去掉短横的变量名（GAME_AUDIT_REPLICATIONFACTOR）才对得上配置键
        ConfigurationPropertySources.attach(configuration);
        return configuration;
    }

    /** 一边必须有、另一边「不配就关着」的秘密：只配了一边，两边都能起来，但调用全被拒。 */
    private void secretCounterparts() {
        for (ServiceSecret secret : ServiceSecret.values()) {
            services.stream().filter(s -> secret.requiredBy(s.name(), s::setting)).findFirst().ifPresent(owner -> {
                for (Service other : services) {
                    if (secret.optionalFor(other.name()) && !other.wired(secret)) {
                        fail(other.container().workload(), secret.name() + " is not passed in, but " + owner.container().workload()
                                + " needs the same value here");
                    }
                }
            });
        }
    }

    private void sharedVariables() {
        for (String variable : SHARED_VARIABLES) {
            Set<String> values = services.stream().map(s -> s.environment().get(variable)).filter(v -> v != null && !v.isBlank())
                    .collect(Collectors.toCollection(TreeSet::new));
            if (values.size() > 1) {
                fail(variable, "differs between services: " + String.join(", ", values));
            }
        }
    }

    /** 引导地址少于三个也起得来，但写着的那台正好不在时，重启的服务就连不上集群；预发只提醒。副本数由生产自检管，少了进程自己拒启。 */
    private void kafka() {
        if (profile == Profile.DEV) {
            return;
        }
        for (Service service : services) {
            String prefix = TOPIC_OWNERS.get(service.name());
            if (prefix == null) {
                continue;
            }
            long brokers = List.of(service.setting(prefix + ".bootstrap-servers").split(",")).stream().filter(b -> !b.isBlank()).distinct().count();
            if (brokers < MIN_BROKERS) {
                findings.add(new Finding(profile == Profile.PROD, service.container().workload(),
                        prefix + ".bootstrap-servers lists " + brokers + " brokers, needs " + MIN_BROKERS));
            }
        }
    }

    /** 前面有反向代理时对端地址全是代理：不配可信代理，整个入口共用一个限流桶。 */
    private void ingress() {
        if (manifests.ofKind("Ingress").isEmpty()) {
            return;
        }
        services.stream().filter(s -> s.name().equals("gateway") && Binder.get(s.configuration())
                        .bind("game.gateway.rate-limit.trusted-proxies", Bindable.listOf(String.class)).orElse(List.of()).isEmpty())
                .forEach(s -> fail(s.container().workload(), "behind an Ingress but game.gateway.rate-limit.trusted-proxies is empty; "
                        + "every player would share one rate limit"));
    }

    private void nodePorts() {
        Set<Integer> seen = new HashSet<>();
        for (int port : manifests.nodePorts()) {
            if (port < 30000 || port > 32767) {
                fail("nodePort " + port, "outside 30000-32767");
            }
            if (!seen.add(port)) {
                fail("nodePort " + port, "used by more than one Service");
            }
        }
    }

    private void fail(String key, String message) {
        findings.add(new Finding(true, key, message));
    }

    private void warn(String key, String message) {
        findings.add(new Finding(false, key, message));
    }
}
