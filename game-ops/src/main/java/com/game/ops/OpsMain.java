package com.game.ops;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 发布与部署的命令行。退出码：0 成功；1 判定不通过，或执行到某一步失败（说明里写停在哪、怎么继续）；2 用法不对，或本机工具、文件、集群用不了。
 */
public final class OpsMain {

    static final String USAGE = """
            usage: java -jar game-ops-<version>.jar <command> --key value ...

            release check      --version vX.Y.Z
            release build      --version vX.Y.Z --registry ghcr.io/<owner>
            release pack       --version vX.Y.Z --registry ghcr.io/<owner> --dir <empty directory>
            release verify     --version vX.Y.Z --dir <release directory>
            release push       --version vX.Y.Z --dir <release directory> --out digests-vX.Y.Z.json
            release services   print the modules that are released, one per line

            deploy secrets     [--env-file <file outside the repository, or ->] [--zones 1,2]
            deploy secrets     --rotate-gate-identity add|switch|finish
            deploy preflight   [--zones 1,2]
            deploy preflight   --rendered <file or -> [--profile dev|staging|prod]   (no cluster needed)
            deploy platform-up
            deploy canary-up   run the services listed under canary in a second version, next to the stable one
            deploy canary-down
            deploy zone-open   --zone N [--name <name>] [--capacity N] [--open-at 2027-01-01T04:00:00Z]
            deploy zone-apply  --zone N
            deploy zone-close  --zone N [--message <text>] [--closed]
            deploy scene-roll  --zone N [--ordinal N] [--force-last]
            deploy gate-roll   --zone N [--ordinal N] [--force-last]
            deploy clear-mark  --zone N --role gate|scene --node N
            deploy rollback    --revision N [--zone N]
            deploy status
            deploy audit-replay --file <exported log, or ->

            every command     --repo <checkout, default .>
            deploy commands   --context <kubeconfig context> --namespace <namespace> [--dry-run]
            chart commands    --values a.yaml,b.yaml --images digests-vX.Y.Z.json --profile dev|staging|prod (default prod)
                              --timeout-minutes N (default 30)
            admin commands    --operator <your name, written to the audit log>
            """;

    private static final String CLUSTER = "context! namespace! repo ";
    private static final String CHART = "values images profile timeout-minutes ";
    private static final long MAX_ZONE = 4_294_967_295L;
    private static final Pattern ZONE_FILE = Pattern.compile("zone-([1-9][0-9]{0,9})\\.yaml");

    private final CommandRunner runner;
    private final Waiter waiter;
    private final InputStream in;
    private final PrintStream out;
    private Args args;

    private OpsMain(CommandRunner runner, Waiter waiter, InputStream in, PrintStream out) {
        this.runner = runner;
        this.waiter = waiter;
        this.in = in;
        this.out = out;
    }

    public static void main(String[] args) {
        System.exit(run(List.of(args), new ProcessRunner(), Waiter.REAL, System.in, System.out, System.err));
    }

    static int run(List<String> args, CommandRunner runner, Waiter waiter, InputStream in, PrintStream out, PrintStream err) {
        try {
            new OpsMain(runner, waiter, in, out).dispatch(args);
            return 0;
        } catch (OpsFailure e) {
            err.println("ERROR " + e.getMessage());
            return e.exitCode();
        } catch (RuntimeException e) {
            e.printStackTrace(err); // 工具自己的缺陷，不能当成「判定不通过」
            return OpsFailure.UNUSABLE;
        }
    }

    private void dispatch(List<String> line) {
        String command = line.size() < 2 ? "" : line.get(0) + " " + line.get(1);
        List<String> rest = line.size() < 2 ? List.of() : line.subList(2, line.size());
        switch (command) {
            case "release check" -> {
                args = Args.parse(rest, "repo version!", "");
                release().check(args.get("version"));
            }
            case "release build" -> {
                args = Args.parse(rest, "repo version! registry!", "");
                release().build(args.get("version"), args.get("registry"));
            }
            case "release pack" -> {
                args = Args.parse(rest, "repo version! registry! dir!", "");
                release().pack(args.get("version"), args.get("registry"), Path.of(args.get("dir")));
            }
            case "release verify" -> {
                args = Args.parse(rest, "repo version! dir!", "");
                release().verify(args.get("version"), Path.of(args.get("dir")));
            }
            case "release push" -> {
                args = Args.parse(rest, "repo version! dir! out!", "");
                release().push(args.get("version"), Path.of(args.get("dir")), Path.of(args.get("out")));
            }
            case "release services" -> {
                args = Args.parse(rest, "repo", "");
                release().services().forEach(out::println);
            }
            case "deploy secrets" -> secrets(rest);
            case "deploy preflight" -> preflight(rest);
            case "deploy platform-up" -> {
                args = Args.parse(rest, CLUSTER + CHART, "dry-run");
                deploy().platformUp();
            }
            case "deploy canary-up" -> {
                args = Args.parse(rest, CLUSTER + CHART, "dry-run");
                deploy().canaryUp();
            }
            case "deploy canary-down" -> {
                args = Args.parse(rest, CLUSTER + "timeout-minutes", "dry-run");
                deploy().canaryDown();
            }
            case "deploy zone-open" -> {
                args = Args.parse(rest, CLUSTER + CHART + "operator! zone! name capacity open-at", "dry-run");
                Long capacity = args.get("capacity") == null ? null : args.number("capacity", 0, 1, Integer.MAX_VALUE);
                deploy().zoneOpen(zone(), args.get("name"), capacity, instant(args.get("open-at")));
            }
            case "deploy zone-apply" -> {
                args = Args.parse(rest, CLUSTER + CHART + "operator! zone!", "dry-run");
                deploy().zoneApply(zone());
            }
            case "deploy zone-close" -> {
                args = Args.parse(rest, CLUSTER + "timeout-minutes operator! zone! message", "dry-run closed");
                deploy().zoneClose(zone(), args.get("message"), args.has("closed"));
            }
            case "deploy rollback" -> {
                args = Args.parse(rest, CLUSTER + "timeout-minutes operator! zone revision!", "dry-run");
                deploy().rollback(args.get("zone") == null ? null : zone(), args.number("revision", 0, 1, Integer.MAX_VALUE));
            }
            case "deploy scene-roll" -> roll(Rollout.Role.SCENE, rest);
            case "deploy gate-roll" -> roll(Rollout.Role.GATE, rest);
            case "deploy clear-mark" -> {
                args = Args.parse(rest, CLUSTER + "operator! zone! role! node!", "dry-run");
                Rollout.Role role = choice("role", args.get("role"), Rollout.Role.class);
                try (AdminApi admin = AdminApi.open(kube(), operator(), out)) {
                    deploy().rollout(admin, role, zone()).clearMark(args.number("node", 0, 1, Integer.MAX_VALUE));
                }
            }
            case "deploy status" -> {
                args = Args.parse(rest, CLUSTER + "operator!", "");
                deploy().status();
            }
            case "deploy audit-replay" -> auditReplay(rest);
            default -> throw OpsFailure.unusable((command.isEmpty() ? "no command" : "unknown command " + command) + "\n" + USAGE);
        }
    }

    private void roll(Rollout.Role role, List<String> rest) {
        args = Args.parse(rest, CLUSTER + "operator! zone! ordinal", "dry-run force-last");
        Integer ordinal = args.get("ordinal") == null ? null : (int) args.number("ordinal", 0, 0, 1023);
        try (AdminApi admin = AdminApi.open(kube(), operator(), out)) {
            deploy().rollout(admin, role, zone()).roll(ordinal, args.has("force-last"));
        }
    }

    private void secrets(List<String> rest) {
        args = Args.parse(rest, CLUSTER + CHART + "env-file zones rotate-gate-identity", "dry-run");
        Secrets secrets = new Secrets(kube(), out);
        String step = args.get("rotate-gate-identity");
        if (step != null) {
            if (args.get("env-file") != null) {
                throw OpsFailure.unusable("--rotate-gate-identity changes only the gate identity, use --env-file in a separate run");
            }
            secrets.rotateGateIdentity(step);
            return;
        }
        Manifests manifests = deploy().render(true, zones()); // 试验副本的库账号口令平时就备好，要试新版本时不用再改秘密
        secrets.apply(manifests, Preflight.requiredSecrets(repo(), manifests), envFile());
    }

    private void preflight(List<String> rest) {
        if (rest.contains("--rendered")) {
            args = Args.parse(rest, "repo rendered! profile", "");
            Manifests manifests = Manifests.parse(List.of(read(args.get("rendered"))));
            new Deploy(null, waiter, out, settings()).preflight(manifests, Preflight.sampleSecrets(manifests));
            return;
        }
        args = Args.parse(rest, CLUSTER + CHART + "zones", "");
        Deploy deploy = deploy();
        deploy.preflight(deploy.render(true, zones()), deploy.clusterSecrets());
    }

    private void auditReplay(List<String> rest) {
        args = Args.parse(rest, CLUSTER + "operator! file!", "dry-run");
        String file = args.get("file");
        try (BufferedReader log = new BufferedReader(new InputStreamReader(file.equals("-") ? in : Files.newInputStream(Path.of(file)), StandardCharsets.UTF_8));
             AdminApi admin = AdminApi.open(kube(), operator(), out)) {
            AuditReplay.run(admin, log, args.has("dry-run"), out);
        } catch (IOException e) {
            throw OpsFailure.unusable("cannot read " + file + ": " + e);
        }
    }

    // ---- 参数 → 对象

    private Release release() {
        return new Release(runner, repo(), out);
    }

    private Kube kube() {
        return new Kube(runner, args.get("context"), args.get("namespace"), args.has("dry-run"), out);
    }

    private Deploy deploy() {
        return new Deploy(kube(), waiter, out, settings());
    }

    private Deploy.Settings settings() {
        Preflight.Profile profile = choice("profile", args.get("profile", "prod"), Preflight.Profile.class);
        Duration timeout = Duration.ofMinutes(args.number("timeout-minutes", 30, 1, 240));
        return new Deploy.Settings(repo(), args.list("values"), images(), profile, args.get("operator") == null ? null : operator(), timeout);
    }

    /** chart 与各服务的 application.yaml 都从检出里取，必须和镜像是同一个提交。 */
    private ReleaseImages images() {
        if (args.get("images") == null) {
            return null;
        }
        ReleaseImages images = ReleaseImages.read(Path.of(args.get("images")));
        CommandRunner.Result head = runner.run(List.of("git", "-C", repo().toString(), "rev-parse", "HEAD"), null, Duration.ofSeconds(30));
        if (!head.ok()) {
            throw OpsFailure.unusable(repo() + " is not a git checkout: " + head.stderr().strip());
        }
        if (!head.stdout().strip().equals(images.commit())) {
            throw OpsFailure.failed(images.version() + " was built from " + images.commit() + ", this checkout is " + head.stdout().strip()
                    + "; check out the released commit first");
        }
        return images;
    }

    private Path repo() {
        return Path.of(args.get("repo", ".")).toAbsolutePath().normalize();
    }

    /** 审计日志与 HTTP 头里的操作人；JDK 的 HTTP 客户端只能原样发 ASCII。 */
    private String operator() {
        String operator = args.get("operator");
        if (!operator.matches("[A-Za-z0-9._@-]{1,64}")) {
            throw OpsFailure.unusable("--operator must be 1-64 letters, digits, dots, dashes, underscores or @");
        }
        return operator;
    }

    private long zone() {
        return args.number("zone", 0, 1, MAX_ZONE);
    }

    /** {@code --zones}；没写 = deploy/helm/zones 下有文件的全部区。 */
    private List<Long> zones() {
        if (args.get("zones") != null) {
            return args.list("zones").stream().map(zone -> Args.number("--zones", zone, 1, MAX_ZONE)).toList();
        }
        Path directory = HelmRelease.zoneFiles(repo());
        if (!Files.isDirectory(directory)) {
            throw OpsFailure.unusable(directory + " does not exist; pass the repository checkout with --repo");
        }
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(file -> ZONE_FILE.matcher(file.getFileName().toString())).filter(Matcher::matches)
                    .map(name -> Long.parseLong(name.group(1))).sorted().toList();
        } catch (IOException e) {
            throw OpsFailure.unusable("cannot list " + directory + ": " + e);
        }
    }

    private Map<String, String> envFile() {
        String file = args.get("env-file");
        if (file == null) {
            return Map.of();
        }
        if (!file.equals("-") && Path.of(file).toAbsolutePath().normalize().startsWith(repo())) {
            throw OpsFailure.unusable("the env file is inside the repository checkout; keep it elsewhere so that it can never be committed");
        }
        return Secrets.parseEnvFile(read(file).lines().toList());
    }

    private String read(String file) {
        try {
            return file.equals("-") ? new String(in.readAllBytes(), StandardCharsets.UTF_8) : Files.readString(Path.of(file));
        } catch (IOException e) {
            throw OpsFailure.unusable("cannot read " + file + ": " + e);
        }
    }

    private static Instant instant(String text) {
        try {
            return text == null ? null : Instant.parse(text);
        } catch (DateTimeParseException e) {
            throw OpsFailure.unusable("--open-at must look like 2027-01-01T04:00:00Z");
        }
    }

    private static <E extends Enum<E>> E choice(String name, String text, Class<E> type) {
        for (E value : type.getEnumConstants()) {
            if (value.name().toLowerCase(Locale.ROOT).equals(text)) {
                return value;
            }
        }
        throw OpsFailure.unusable("--" + name + " must be one of "
                + String.join(", ", Stream.of(type.getEnumConstants()).map(value -> value.name().toLowerCase(Locale.ROOT)).toList()));
    }
}
