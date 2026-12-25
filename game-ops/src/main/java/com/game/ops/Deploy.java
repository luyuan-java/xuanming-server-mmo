package com.game.ops;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.game.common.release.ReleaseTrack;
import com.game.common.startup.ProductionGate.Finding;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BinaryOperator;

/**
 * 部署流程的编排（docs/porting/ops-release-spec.md §5.9）：发布全局服务、起停试验副本、开区、发布到开着的区、关区、回滚、查看状态。
 * 每个流程都能从头重跑：已经做完的步骤再做一遍结果相同。写集群之前先过 {@link Preflight}。
 */
final class Deploy {

    private static final String ZONES = "/admin/zones";
    private static final int OPEN = 0;
    private static final int MAINTENANCE = 1;
    private static final int CLOSED = 2;
    private static final int PREVIEW = 3;
    /** 玩家全部断开之后，scene 写回存档、放掉重连名额的时间；到点还有人也继续，scene 停机时会再写回一遍。 */
    private static final Duration SETTLE = Duration.ofSeconds(90);
    private static final Duration SERVING = Duration.ofMinutes(10);
    /** 收尾任务自己限时 4 分钟，另留调度和拉镜像的时间。 */
    private static final Duration RETIRE = Duration.ofMinutes(6);

    /**
     * @param repo    仓库检出：chart、区文件与各服务的 application.yaml 都从这里取
     * @param values  全部 release 共用的 values 文件
     * @param images  发布流水线给的镜像清单（{@code digests-vX.Y.Z.json}），null = 用 values 里写的镜像
     * @param timeout 等 helm 的上限；battle 逐台等对局打完，要给足
     */
    record Settings(Path repo, List<String> values, ReleaseImages images, Preflight.Profile profile, String operator, Duration timeout) {
    }

    private final Kube kube;
    private final Waiter waiter;
    private final PrintStream out;
    private final Settings settings;

    Deploy(Kube kube, Waiter waiter, PrintStream out, Settings settings) {
        this.kube = kube;
        this.waiter = waiter;
        this.out = out;
        this.settings = settings;
    }

    // ---- 渲染与检查

    HelmRelease platform() {
        return HelmRelease.platform(settings.repo(), values());
    }

    HelmRelease canary() {
        return HelmRelease.canary(settings.repo(), values());
    }

    HelmRelease zone(long zone) {
        return HelmRelease.zone(settings.repo(), values(), zone);
    }

    private List<String> values() {
        List<String> values = new ArrayList<>(settings.values());
        if (settings.images() != null) {
            values.add(settings.images().file().toString());
        }
        return values;
    }

    /**
     * 全局服务和这些区的渲染结果；一起渲染，跨服务的检查才看得全。
     *
     * @param canary 连试验副本一起
     */
    Manifests render(boolean canary, List<Long> zones) {
        kube.vendor(platform().chart());
        List<String> rendered = new ArrayList<>(List.of(kube.template(platform())));
        if (canary) {
            kube.vendor(canary().chart());
            rendered.add(kube.template(canary()));
        }
        if (!zones.isEmpty()) {
            kube.vendor(zone(zones.get(0)).chart());
        }
        for (long zone : zones) {
            String text = kube.template(zone(zone));
            for (Manifests.Container container : Manifests.parse(List.of(text)).containers()) {
                String label = container.podLabels().path(Workloads.ZONE_LABEL).asText();
                if (container.service() && !label.equals(Long.toString(zone))) {
                    throw OpsFailure.unusable("zones/zone-" + zone + ".yaml describes zone " + label);
                }
            }
            rendered.add(text);
        }
        return Manifests.parse(rendered);
    }

    void preflight(Manifests manifests, BinaryOperator<String> secrets) {
        Map<String, String> images = settings.images() == null ? Map.of() : settings.images().images();
        report(Preflight.inspect(settings.repo(), settings.profile(), manifests, images, secrets));
    }

    /** 打印全部结论，有一条拦得住的就抛。 */
    private void report(List<Finding> findings) {
        findings.forEach(finding -> out.println((finding.blocking() ? "FAIL " : "WARN ") + finding));
        long failed = findings.stream().filter(Finding::blocking).count();
        if (failed > 0) {
            throw OpsFailure.failed("preflight found " + failed + " problem(s); nothing was deployed");
        }
        out.println("preflight passed" + (findings.isEmpty() ? "" : " with " + findings.size() + " warning(s)"));
    }

    /** 集群里现有的秘密，按 Secret 名读一次。 */
    BinaryOperator<String> clusterSecrets() {
        Map<String, Map<String, String>> cache = new HashMap<>();
        return (secret, key) -> cache.computeIfAbsent(secret, kube::secret).get(key);
    }

    // ---- 流程

    void platformUp() {
        preflight(render(false, List.of()), clusterSecrets());
        upgrade(platform());
        done("global services are running the new version");
    }

    /**
     * 起（或更新）试验副本：环境文件 {@code canary} 段列出的服务，用这个检出的版本另跑一份，只接灰度区玩家的请求。稳定版那一份不动。
     * 库结构在这一步就升到新版本：只增不减，稳定版照常读写。
     */
    void canaryUp() {
        Manifests target = render(true, List.of());
        if (target.containers().stream().noneMatch(c -> ReleaseTrack.CANARY.value().equals(c.podLabels().path(Workloads.TRACK_LABEL).asText()))) {
            throw OpsFailure.unusable("the values files list no service under canary");
        }
        preflight(target, clusterSecrets());
        requirePlatform();
        upgrade(canary());
        done("the canary services are running; only players of the zones marked canary reach them");
    }

    /** 撤掉试验副本。灰度区的玩家当场退回稳定版，gate 不用重启；试验战斗服上的对局打完才停。 */
    void canaryDown() {
        if (!kube.installed(Workloads.CANARY_RELEASE)) {
            out.println("no canary services are deployed");
            return;
        }
        String again = "run canary-down again to continue";
        scaleToZero(Workloads.TRACK_LABEL + "=" + ReleaseTrack.CANARY.value(), "the canary pods", again);
        retireWriters(Workloads.SLOT_RETIRER + "-canary", "the canary services", again);
        uninstall(Workloads.CANARY_RELEASE);
        done("the canary services are gone; zones still marked canary are served by the stable ones");
    }

    /**
     * 开一个新区，或把关掉的区重新开起来。中途失败时区停在维护状态，玩家进不来，修好后重跑。
     *
     * @param name   区名；新区必填
     * @param openAt 预告的开放时刻：区列表显示「即将开放」，到点再跑一次才放人；null = 准备好就开
     */
    void zoneOpen(long zone, String name, Long capacity, Instant openAt) {
        HelmRelease release = zone(zone);
        preflight(render(false, List.of(zone)), clusterSecrets());
        requirePlatform();
        try (AdminApi admin = AdminApi.open(kube, settings.operator(), out)) {
            AdminApi.Reply current = admin.get(ZONES + "/" + zone);
            if (current.status() == 404) {
                if (name == null) {
                    throw OpsFailure.unusable("zone " + zone + " is new, pass --name");
                }
                Map<String, Object> row = new HashMap<>(Map.of("zone_id", zone, "name", name, "manual_status", MAINTENANCE));
                if (capacity != null) {
                    row.put("capacity", capacity);
                }
                AdminApi.ok(admin.post(ZONES, row), "registering zone " + zone);
            } else {
                int status = AdminApi.ok(current, "reading zone " + zone).path("manual_status").asInt();
                if (status == OPEN && kube.installed(release.name())) {
                    out.println("zone " + zone + " is already open; use zone-apply to publish to a live zone");
                    return;
                }
                AdminApi.ok(admin.post(ZONES + "/" + zone + "/maintenance", null), "putting zone " + zone + " into maintenance");
            }
            upgrade(release);
            if (!kube.dryRun()) {
                for (Rollout.Role role : Rollout.Role.values()) {
                    rollout(admin, role, zone).awaitServing(SERVING);
                }
            }
            if (openAt == null) {
                AdminApi.ok(admin.post(ZONES + "/" + zone + "/open", null), "opening zone " + zone);
                done("zone " + zone + " is open");
            } else {
                setStatus(admin, zone, PREVIEW, openAt.getEpochSecond());
                done("zone " + zone + " is ready and announced for " + openAt
                        + "; it does not open by itself, run zone-open again without --open-at at that time");
            }
        }
    }

    /** 发布到一个开着的区：先排空要缩掉的，再升级；gate 与 scene 不会自己滚，提示接着换哪几台。 */
    void zoneApply(long zone) {
        Manifests target = render(false, List.of(zone));
        preflight(target, clusterSecrets());
        requireZone(zone);
        applyLive(zone, target, () -> upgrade(zone(zone)), List.of(Rollout.Role.GATE, Rollout.Role.SCENE));
    }

    /**
     * 关区。只停进程：玩家数据、区服目录条目都留着。
     *
     * @param message 登录页上看到的维护说明，null = 不改
     * @param closed  true = 目录置为已关闭；false = 留在维护状态，随时可以 zone-open
     */
    void zoneClose(long zone, String message, boolean closed) {
        try (AdminApi admin = AdminApi.open(kube, settings.operator(), out)) {
            AdminApi.ok(admin.post(ZONES + "/" + zone + "/maintenance", message == null ? null : Map.of("maintenance_msg", message)),
                    "putting zone " + zone + " into maintenance");
            String release = Workloads.ZONE_RELEASE + zone;
            if (kube.installed(release)) {
                stop(admin, zone);
                uninstall(release);
            }
            if (!kube.dryRun()) {
                rollout(admin, Rollout.Role.SCENE, zone).awaitEmpty();
            }
            // 不摘掉的话 scene-manager 会一直报「有区没有 scene」；重新开区时 scene 启动会自己登记回来
            AdminApi.ok(admin.delete(Rollout.Role.SCENE.path + "/zones/" + zone), "removing zone " + zone + " from the scene scheduler");
            if (closed) {
                setStatus(admin, zone, CLOSED, null);
            }
        }
        done("zone " + zone + " is " + (closed ? "closed" : "in maintenance, run zone-open to bring it back"));
    }

    /** 先停 gate 后停 scene：玩家断开时 scene 逐个写回存档；反过来 scene 停机时还得先把人疏散走。 */
    private void stop(AdminApi admin, long zone) {
        String again = "run zone-close again to continue";
        scaleToZero(selector(Workloads.GATE, zone), "the gate pods of zone " + zone, again);
        if (!kube.dryRun()) {
            Rollout scenes = rollout(admin, Rollout.Role.SCENE, zone);
            if (waiter.until(SETTLE, Duration.ofSeconds(5), () -> scenes.players() == 0 ? true : null) == null) {
                out.println("WARN " + scenes.players() + " players are still held by the scenes; they are saved when the scenes stop");
            }
        }
        scaleToZero(selector(Workloads.SCENE, zone), "the scene pods of zone " + zone, again);
        retireWriters(Workloads.SLOT_RETIRER + "-z" + zone, "zone " + zone, again);
    }

    /** @param again 停不下来时告诉操作人重跑哪条命令 */
    private void scaleToZero(String selector, String pods, String again) {
        for (JsonNode set : kube.list("statefulset", selector)) {
            kube.write(Duration.ofSeconds(60), null, "scale", "statefulset/" + set.path("metadata").path("name").asText(), "--replicas=0");
        }
        if (!kube.dryRun() && waiter.until(settings.timeout(), Duration.ofSeconds(5),
                () -> kube.list("pod", selector).isEmpty() ? true : null) == null) {
            throw OpsFailure.failed(pods + " are still stopping; " + again);
        }
    }

    /**
     * 当场跑一轮写库槽位收尾。平时由定时任务每 5 分钟做一次，但卸载会把它一起删掉：最后登记的那一代写者就一直算在役，直到重新装上。
     */
    private void retireWriters(String cronJob, String owner, String again) {
        if (kube.get("cronjob", cronJob) == null) {
            out.println("WARN " + cronJob + " does not exist, writer slots of " + owner + " are not retired"); // 首次安装没装完时就是这样
            return;
        }
        String job = cronJob + "-" + Instant.now().getEpochSecond();
        kube.write(Duration.ofSeconds(60), null, "create", "job", job, "--from=cronjob/" + cronJob);
        if (kube.dryRun()) {
            return;
        }
        JsonNode finished = waiter.until(RETIRE, Duration.ofSeconds(5), () -> {
            JsonNode state = kube.get("job", job);
            return Kube.condition(state, "Complete") || Kube.condition(state, "Failed") ? state : null;
        });
        // 任务只在出错时失败；还有没结束的槽位只写在日志里（game-data 的 DatabaseDeployCommand，一个工作负载一行）
        List<String> reports = !Kube.condition(finished, "Complete") ? List.of()
                : kube.logs("job/" + job).lines().filter(line -> line.startsWith("retire-removed-slots ")).toList();
        if (reports.isEmpty() || !reports.stream().allMatch(line -> line.contains(" pending=0 "))) {
            throw OpsFailure.failed("job " + job + " did not retire every writer slot of " + owner + "; see kubectl logs job/" + job
                    + ". The pods are stopped but not removed, " + again);
        }
    }

    private void uninstall(String release) {
        // foreground：缺省的级联方式下 --wait 只等到 StatefulSet 对象没了，Pod 还在退
        kube.helm(settings.timeout().plusMinutes(1), "uninstall", release, "--cascade", "foreground", "--wait", "--timeout", seconds(settings.timeout()));
    }

    /**
     * 回到某个 release 的旧版本。只换程序：库结构只增不减，旧程序认得新表；玩家数据不动。
     * 旧版本要的秘密已经撤掉、或者写库账号已经加过，它的 Pod 起不来，动手之前先查出来。
     *
     * @param zone null = 全局服务
     */
    void rollback(Long zone, long revision) {
        String release = zone == null ? Workloads.PLATFORM_RELEASE : Workloads.ZONE_RELEASE + zone;
        if (zone != null) {
            requireZone(zone);
        }
        Manifests target = Manifests.parse(List.of(kube.manifest(release, revision)));
        report(Preflight.inspectRollback(settings.repo(), target, clusterSecrets()));
        Runnable helm = () -> kube.helm(settings.timeout().plusMinutes(1), "rollback", release, Long.toString(revision), "--wait",
                "--timeout", seconds(settings.timeout()));
        if (zone == null) {
            helm.run();
            done("global services are back on revision " + revision);
            return;
        }
        applyLive(zone, target, helm, List.of(Rollout.Role.SCENE, Rollout.Role.GATE));
    }

    /**
     * @param order 接着逐台换的先后。收消息的一方要先认得新消息：scene 会给 gate 下指令，旧 gate 遇到不认识的就断开玩家，
     *              所以升级先 gate 后 scene，退回去反过来
     */
    private void applyLive(long zone, Manifests target, Runnable helm, List<Rollout.Role> order) {
        try (AdminApi admin = AdminApi.open(kube, settings.operator(), out)) {
            Rollout gates = rollout(admin, Rollout.Role.GATE, zone);
            Rollout scenes = rollout(admin, Rollout.Role.SCENE, zone);
            gates.shrinkTo(replicas(target, Workloads.GATE), () -> scenes.shrinkTo(replicas(target, Workloads.SCENE), helm));
            if (kube.dryRun()) {
                return;
            }
            done("zone " + zone + " has the new configuration");
            for (Rollout.Role role : order) {
                List<String> outdated = rollout(admin, role, zone).outdated();
                if (!outdated.isEmpty()) {
                    out.println("next: deploy " + role.label() + "-roll --zone " + zone + "  (not replaced yet: " + String.join(", ", outdated) + ")");
                }
            }
        }
    }

    // ---- 查看

    /** 只读：每个工作负载的就绪数、没换完的 Pod、还在用旧秘密的，以及每个区的开放状态与在线数。 */
    void status() {
        String secrets = Secrets.revision(kube);
        for (String kind : List.of("statefulset", "deployment")) {
            for (JsonNode workload : kube.list(kind, null)) {
                if (!workload.path("metadata").path("name").asText().startsWith(Workloads.PREFIX)) {
                    continue;
                }
                JsonNode state = workload.path("status");
                List<String> notes = new ArrayList<>();
                long want = workload.path("spec").path("replicas").asLong();
                long ready = state.path("readyReplicas").asLong();
                if (ready < want) {
                    notes.add("NOT READY");
                }
                if (state.path("updatedReplicas").asLong() < want) {
                    notes.add((want - state.path("updatedReplicas").asLong()) + " pod(s) on an old version");
                }
                String used = workload.path("spec").path("template").path("metadata").path("annotations").path("game/secrets-revision").asText(secrets);
                if (!used.equals(secrets)) {
                    notes.add("secrets changed since the last deploy");
                }
                out.printf("%-28s %d/%d ready %s%n", workload.path("metadata").path("name").asText(), ready, want, String.join(", ", notes));
            }
        }
        try (AdminApi admin = AdminApi.open(kube, settings.operator(), out)) {
            for (JsonNode zone : AdminApi.ok(admin.get(ZONES), "reading the zone directory")) {
                long id = zone.path("zone_id").asLong();
                Rollout gates = rollout(admin, Rollout.Role.GATE, id);
                Rollout scenes = rollout(admin, Rollout.Role.SCENE, id);
                out.printf("zone %d %s %s%n", id, zone.path("name").asText(),
                        List.of("open", "maintenance", "closed", "preview").get(zone.path("manual_status").asInt()));
                gates.print();
                scenes.print();
            }
        }
    }

    Rollout rollout(AdminApi admin, Rollout.Role role, long zone) {
        return new Rollout(kube, admin, waiter, out, role, zone, Rollout.Budget.DEFAULT);
    }

    // ---- 小件

    private void done(String message) {
        out.println(kube.dryRun() ? "[dry-run] nothing was changed" : "done: " + message);
    }

    private void upgrade(HelmRelease release) {
        List<String> args = new ArrayList<>(List.of("upgrade", "--install", release.name(), release.chart()));
        release.values().forEach(file -> args.addAll(List.of("--values", file)));
        args.addAll(List.of("--set-string", Workloads.SECRETS_REVISION + "=" + Secrets.revision(kube), "--wait", "--timeout", seconds(settings.timeout())));
        kube.helm(settings.timeout().plusMinutes(1), args.toArray(String[]::new));
    }

    private void requirePlatform() {
        if (!kube.installed(Workloads.PLATFORM_RELEASE)) {
            throw OpsFailure.failed("the global services are not deployed yet; run deploy platform-up first");
        }
    }

    private void requireZone(long zone) {
        if (!kube.installed(Workloads.ZONE_RELEASE + zone)) {
            throw OpsFailure.failed("zone " + zone + " is not deployed; use zone-open");
        }
    }

    /** 整行替换：先读，改状态，带着读到的版本写回，别人同时改过就失败。 */
    private void setStatus(AdminApi admin, long zone, int status, Long openTime) {
        if (kube.dryRun()) {
            out.println("[dry-run] PUT " + ZONES + "/" + zone + " manual_status=" + status); // 新区这时还没建，读不到现有的行
            return;
        }
        AdminApi.Reply current = admin.get(ZONES + "/" + zone);
        ObjectNode row = Kube.JSON.createObjectNode();
        for (String field : List.of("name", "capacity", "maintenance_msg", "recommended", "sort_order")) {
            row.set(field, AdminApi.ok(current, "reading zone " + zone).path(field));
        }
        row.put("manual_status", status);
        if (openTime != null) {
            row.put("open_time", openTime);
        }
        AdminApi.ok(admin.put(ZONES + "/" + zone, row, current.etag()), "updating zone " + zone);
    }

    private static int replicas(Manifests manifests, String workload) {
        return manifests.ofKind("StatefulSet").stream()
                .filter(set -> workload.equals(set.path("spec").path("template").path("metadata").path("labels").path(Workloads.NAME_LABEL).asText()))
                .map(set -> set.path("spec").path("replicas").asInt(1)).findFirst()
                .orElseThrow(() -> OpsFailure.unusable("the chart renders no " + workload + " StatefulSet"));
    }

    private static String selector(String workload, long zone) {
        return Workloads.NAME_LABEL + "=" + workload + "," + Workloads.ZONE_LABEL + "=" + zone;
    }

    private static String seconds(Duration duration) {
        return duration.toSeconds() + "s";
    }
}
