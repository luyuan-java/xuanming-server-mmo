package com.game.ops;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.startup.ProductionGate;
import com.game.common.startup.ServiceSecret;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 秘密清单 {@link ServiceSecret} 与代码对得上。清单漏一个，那个秘密就不会被生成、注入，也没人检查，而缺它的服务多半照常启动，
 * 只是一个功能不声不响地关着。
 *
 * <p>按变量名的取值找，不按 Java 常量叫什么：{@code GATE_TOKEN_SECRET_ENV = "GAME_GATE_TOKEN_SECRET"} 找得到，
 * 服务里写的 {@code DubboCallAuth.SECRET_ENV}（常量在库里）也找得到。
 *
 * <p>同样核对各服务「生产模式才拒启」的配置都登记进了 {@link ProductionGate}：漏一个，部署前检查就是通过，进程起来才失败。
 */
class ServiceSecretUsageTest {

    /** Java 字面量，或 application.yaml 的占位符。{@code _} 结尾的是拼接用的前缀。 */
    private static final Pattern NAME = Pattern.compile("\"([A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+_?)\"|\\$\\{([A-Z][A-Z0-9_]*)");
    private static final Pattern CONSTANT = Pattern.compile("\\b([A-Z][A-Z0-9_]*)\\s*=\\s*\"([A-Z][A-Z0-9_]+)\"\\s*;");
    private static final Pattern REFERENCE = Pattern.compile("\\b[A-Z][A-Za-z0-9]*\\.[A-Z][A-Z0-9_]*\\b");
    private static final Pattern SECRET = Pattern.compile("SECRET|TOKEN|PASSWORD|_KEYS?$|_KEY_|_PEM|CERTIFICATE|SALT");

    /** 名字像秘密但不归清单管的，按原因分组。 */
    private static final Map<String, Set<String>> EXCEPTIONS = Map.of(
            // 离线命令行从操作人的终端读，不进集群
            "game-common", Set.of("MMORPG_SQL_REPAIR_PASSWORD"),
            "game-data", Set.of("GAME_BUNDLE_EXPORT_REDIS_PASSWORD", "GAME_BUNDLE_IMPORT_REDIS_PASSWORD", "MMORPG_SQL_OPERATOR_PASSWORD"),
            // 旧变量名，还认但部署只写新名；一起登记的话，自检会把它们当成两个信任域共用一个值
            "game-gm-admin", Set.of("MMORPG_MAIL_ADMIN_SECRET", "MMORPG_SQL_PASSWORD"),
            "game-payment", Set.of("COMMERCE_PAYMENT_SECRET"),
            // 不是秘密
            "game-login", Set.of("GAME_PASSWORD_ADMIN_JDBC_URL"),
            "game-team", Set.of("TEAM_VOICE_TOKEN_TTL_SECONDS"),
            "game-contract-check", Set.of("MAP_KEY"));

    /** 只在生产模式才拒启的判断：条件之后几行内就抛。 */
    private static final Pattern PRODUCTION_REFUSAL = Pattern.compile(
            "assertProductionPolicy\\(|(?:RunMode\\.(?:PROD|DEV|TEST)\\b|\\brelaxed\\b|acceptsProfiles)(?:[^\\n]*\\n){0,3}?[^\\n]*throw new");

    /** 有这种判断的文件 → 它看的配置键，个个都要在 {@link ProductionGate} 里；空 = 部署前看不出来，或者不归它管。 */
    private static final Map<String, List<String>> PRODUCTION_REFUSALS = Map.ofEntries(
            Map.entry("game-audit/AuditProperties.java", List.of("game.audit.replication-factor", "game.audit.min-in-sync-replicas")),
            Map.entry("game-battle/BattleConfiguration.java", List.of("game.battle.global-match.enabled")),
            Map.entry("game-battle/BattleProperties.java", List.of("game.battle.max-connections")),
            Map.entry("game-chat/ChatSqlConfiguration.java", List.of("game.chat.require-tidb")),
            Map.entry("game-discovery/AuthorityDataSourcePolicy.java", List.of("game.sql-authority.require-tidb")),
            Map.entry("game-friend/FriendConfiguration.java", List.of("game.friend.require-tidb")),
            Map.entry("game-gm-admin/GmAdminConfiguration.java", List.of("game.gm.oidc.issuer", "game.gm.oidc.audience", "game.gm.oidc.jwks-url",
                    "game.gm.oidc.role-mapping", "game.gm.allow-unapproved")),
            Map.entry("game-guild/ActivityConfiguration.java", List.of("game.guild.activity.require-tidb", "GLOBAL_MATCH_ENABLED")),
            Map.entry("game-inbox/InboxConfiguration.java", List.of("game.inbox.require-tidb")),
            Map.entry("game-login/LoginAdminRpcService.java", List.of("game.login.admin-allow-unapproved")),
            Map.entry("game-mail/MailConfiguration.java", List.of("game.mail.require-tidb")),
            Map.entry("game-mail/MailProvider.java", List.of("game.mail.admin-allow-unapproved")),
            Map.entry("game-mall/MallDatabaseConfiguration.java", List.of("game.mall.require-tidb", "game.mall.admin-allow-unapproved",
                    "game.mall.mock-payment-enabled", "game.mall.allowed-payment-channels")),
            Map.entry("game-match/GlobalMatchConfiguration.java", List.of("game.match.global.enabled", "game.match.global.require-ti-db")),
            Map.entry("game-match/StrandedFormationOps.java", List.of("game.match.manual-resolution.allow-unapproved")),
            Map.entry("game-payment/PaymentProperties.java", List.of("game.payment.devpay.enabled", "game.payment.wechat-pay.endpoint",
                    "game.payment.alipay.gateway", "game.payment.wechat-minigame.env", "game.payment.minor-spending-gate")),
            Map.entry("game-player-store/PlayerSqlAuthorityAutoConfiguration.java", List.of("game.player-store.require-tidb")),
            Map.entry("game-rank/RankConfiguration.java", List.of("game.rank.require-tidb")),
            Map.entry("game-rank/RankProvider.java", List.of("game.rank.admin-allow-unapproved")),
            Map.entry("game-scene/SceneNodeConfiguration.java", List.of("game.scene.global-match.enabled")),
            Map.entry("game-team/TeamConfiguration.java", List.of("game.team.require-tidb")),
            Map.entry("game-trade/ManualContractAdminController.java", List.of("game.trade.manual-resolution.allow-unapproved")),
            // 通告地址在 Pod 启动时由入口脚本算出来，渲染出来的清单里没有
            Map.entry("game-common/AdvertiseHost.java", List.of()),
            // 公用的判断，由上面各个调用方登记
            Map.entry("game-common/DualControlValidator.java", List.of()),
            // 自检自己
            Map.entry("game-discovery/ServiceLauncher.java", List.of()),
            // 收到请求才判断，不影响启动
            Map.entry("game-mall/MallProperties.java", List.of()));

    /** 一个主代码文件，注释行已去掉。 */
    private record Source(String module, String file, String text) {
    }

    /** 一处读取。 */
    private record Use(String module, String file, String name) {
    }

    private static final List<Source> SOURCES = new ArrayList<>();
    private static final Set<Use> USES = new HashSet<>();
    private static Set<String> services;

    @BeforeAll
    static void scan() throws IOException {
        Path repo = FakeCluster.repo();
        services = Set.copyOf(new Release(null, repo, System.out).services());
        List<Path> modules;
        try (Stream<Path> children = Files.list(repo)) {
            modules = children.filter(module -> Files.isDirectory(module.resolve("src/main"))).toList();
        }
        for (Path module : modules) {
            if (Workloads.TOOLS.contains(module.getFileName().toString())) {
                continue;
            }
            try (Stream<Path> files = Files.walk(module.resolve("src/main"))) {
                for (Path file : files.filter(path -> path.toString().endsWith(".java") || path.toString().endsWith(".yaml")).toList()) {
                    String text = Files.readAllLines(file).stream()
                            .filter(line -> Stream.of("*", "//", "/*", "#").noneMatch(line.strip()::startsWith)).collect(Collectors.joining("\n"));
                    SOURCES.add(new Source(module.getFileName().toString(), file.getFileName().toString(), text));
                }
            }
        }
        Map<String, String> constants = new HashMap<>();
        for (Source source : SOURCES) {
            Matcher constant = CONSTANT.matcher(source.text());
            while (constant.find()) {
                constants.put(source.file().replace(".java", ".") + constant.group(1), constant.group(2));
            }
        }
        for (Source source : SOURCES) {
            Stream.concat(NAME.matcher(source.text()).results().map(found -> found.group(1) != null ? found.group(1) : found.group(2)),
                            REFERENCE.matcher(source.text()).results().map(found -> constants.get(found.group())).filter(Objects::nonNull))
                    .filter(name -> SECRET.matcher(name).find()).forEach(name -> USES.add(new Use(source.module(), source.file(), name)));
        }
    }

    private static boolean names(String name, ServiceSecret secret) {
        return name.endsWith("_") ? secret.name().startsWith(name) : secret.name().equals(name);
    }

    private static boolean registered(Use use) {
        return Arrays.stream(ServiceSecret.values()).filter(secret -> names(use.name(), secret))
                .anyMatch(secret -> !services.contains(use.module()) || secret.usedBy(use.module().substring("game-".length())));
    }

    @Test
    void 代码里读的秘密_清单上都登记了读它的服务() {
        assertThat(USES).filteredOn(use -> !registered(use) && !EXCEPTIONS.getOrDefault(use.module(), Set.of()).contains(use.name()))
                .as("add the service to ServiceSecret, or list the name above with the reason").isEmpty();
        assertThat(USES).as("常量在本模块、在库里的都认得出")
                .contains(new Use("game-login", "LoginConfiguration.java", "GAME_GATE_TOKEN_SECRET"), new Use("game-friend", "FriendConfiguration.java", "GAME_DUBBO_SECRET"));
    }

    @Test
    void 清单上登记的_那个服务真的读它() {
        List<String> unread = new ArrayList<>();
        for (ServiceSecret secret : ServiceSecret.values()) {
            for (String service : secret.services()) {
                // 库里读的算每个服务都读；Redis 口令按配置键 game.redis.password 绑定，代码里没有变量名
                if (secret != ServiceSecret.GAME_REDIS_PASSWORD && USES.stream().noneMatch(use -> names(use.name(), secret)
                        && (use.module().equals("game-" + service) || !services.contains(use.module())))) {
                    unread.add(service + " " + secret);
                }
            }
        }
        assertThat(unread).isEmpty();
    }

    @Test
    void 例外都还用得着() {
        EXCEPTIONS.forEach((module, names) -> assertThat(names).allSatisfy(name ->
                assertThat(USES).anyMatch(use -> use.module().equals(module) && use.name().equals(name))));
    }

    @Test
    void 生产才拒启的配置_生产自检都登记过() {
        assertThat(SOURCES).filteredOn(source -> PRODUCTION_REFUSAL.matcher(source.text()).find()).extracting(source -> source.module() + "/" + source.file())
                .as("add the key to ProductionGate and list the file above, otherwise deploy preflight passes and the pod crashes")
                .containsExactlyInAnyOrderElementsOf(PRODUCTION_REFUSALS.keySet());
        String gate = SOURCES.stream().filter(source -> source.file().equals("ProductionGate.java")).findFirst().orElseThrow().text();
        PRODUCTION_REFUSALS.forEach((file, keys) -> assertThat(keys).as(file).allMatch(key -> gate.contains('"' + key + '"')));
    }

    @Test
    void 每个服务都经过生产自检启动() {
        List<Source> code = SOURCES.stream().filter(source -> services.contains(source.module())).toList();

        assertThat(code).filteredOn(source -> source.text().contains("ServiceLauncher.run(")).extracting(Source::module)
                .containsExactlyInAnyOrderElementsOf(services);
        assertThat(code).filteredOn(source -> source.text().contains("SpringApplication.run(")).extracting(Source::file).isEmpty();
    }
}
