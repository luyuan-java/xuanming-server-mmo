package com.game.ops;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 一个区的 gate 或 scene 逐台替换（同 mmorpg {@code k8s_gate_drain.ps1} / {@code k8s_scene_roll.ps1}）：
 * 打标记 → 等玩家走完 → 删 Pod → 等旧进程从目录消失 → 清标记 → 等新进程接上，再换下一台。
 * 两种工作负载都是 OnDelete，K8s 自己不会动它们。
 *
 * <p>随时可以中断重跑：标记绑在进程实例上、带有效期，重跑沿用已打的标记；换好的 Pod 已在新修订上，不会再被选中。
 * 每次动手前都核对「还是不是刚才那个进程」，对不上就撤标记停下，不删。没起来的 Pod（新版本起不来、镜像拉不到）上面没有人，
 * 不排空直接换，否则修好版本之后没有办法把它换下来。
 */
final class Rollout {

    enum Role {
        GATE(Workloads.GATE, "/admin/gates", "/drain", "draining_since", "last_gate"),
        SCENE(Workloads.SCENE, "/admin/scenes", "/evacuate", "evacuating_since", "last_node");

        final String workload;
        final String path;
        private final String mark;
        private final String since;
        private final String lastOne;

        Role(String workload, String path, String mark, String since, String lastOne) {
            this.workload = workload;
            this.path = path;
            this.mark = mark;
            this.since = since;
            this.lastOne = lastOne;
        }

        /** 玩家走完了没有；没有返回 null。{@code deadline} = 到期限了，还有人没走。 */
        private String drained(JsonNode view) {
            return this == GATE ? view.path("drained").asText(null) : view.path("evacuated").asBoolean() ? "evacuated" : null;
        }

        String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * @param markTtl 标记有效期；到期自动失效，中途丢下不管也不会永远少一台
     * @param drain   等玩家走完的上限，须长于 gateway 的排空期限（缺省 25 min）
     * @param ready   等新 Pod 接上的上限
     */
    record Budget(Duration markTtl, Duration drain, Duration ready) {

        static final Budget DEFAULT = new Budget(Duration.ofHours(1), Duration.ofMinutes(30), Duration.ofMinutes(5));
    }

    private static final Duration POLL = Duration.ofSeconds(5);
    private static final Duration REVISION_WAIT = Duration.ofSeconds(30);
    /** 旧进程退出后目录条目还要等租约过期。 */
    private static final Duration LEASE_SLACK = Duration.ofSeconds(120);

    /** 打了标记的那个进程。 */
    private record Target(String pod, String uid, Duration grace, long node, String instance, long since) {
    }

    private record Identity(long node, String instance) {
    }

    private final Kube kube;
    private final AdminApi admin;
    private final Waiter waiter;
    private final PrintStream out;
    private final Role role;
    private final long zone;
    private final Budget budget;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(POLL).build();

    Rollout(Kube kube, AdminApi admin, Waiter waiter, PrintStream out, Role role, long zone, Budget budget) {
        this.kube = kube;
        this.admin = admin;
        this.waiter = waiter;
        this.out = out;
        this.role = role;
        this.zone = zone;
        this.budget = budget;
    }

    /**
     * 换掉还在旧修订上的 Pod，序号大的先换。
     *
     * @param ordinal null = 全部旧的；否则只换这一台，已经在新修订上也换（重启）
     */
    void roll(Integer ordinal, boolean forceLast) {
        JsonNode set = statefulSet();
        String revision = set.path("status").path("updateRevision").asText();
        List<JsonNode> todo = pods().stream()
                .filter(pod -> ordinal == null ? !revision.equals(revisionOf(pod)) : ordinal == ordinalOf(name(pod))).toList();
        if (todo.isEmpty()) {
            if (ordinal != null) {
                throw OpsFailure.unusable("zone " + zone + " has no " + role.label() + " with ordinal " + ordinal);
            }
            out.println("every " + role.label() + " of zone " + zone + " already runs the current revision");
            return;
        }
        out.println("replacing one at a time: " + todo.stream().map(Rollout::name).collect(Collectors.joining(", ")));
        if (kube.dryRun()) {
            return;
        }
        clearStaleMarks();
        if (ordinal != null && revision.equals(revisionOf(todo.get(0)))) {
            newRevision(name(set), revision);
        }
        for (JsonNode pod : todo) {
            replace(name(pod), forceLast);
        }
        clearStaleMarks();
        out.println("done: " + todo.size() + " " + role.label() + "(s) of zone " + zone + " replaced");
    }

    /**
     * 缩容：先把序号 ≥ replicas 的几台排空，再执行 shrink（改副本数），最后清标记。没有多出来的就直接执行。
     */
    void shrinkTo(int replicas, Runnable shrink) {
        List<String> surplus = pods().stream().filter(pod -> !stopping(pod)).map(Rollout::name).filter(pod -> ordinalOf(pod) >= replicas).toList();
        if (surplus.isEmpty()) {
            shrink.run();
            return;
        }
        if (replicas == 0) {
            throw OpsFailure.unusable("zone " + zone + " would be left without any " + role.label() + "; use zone-close to take a zone down");
        }
        out.println("scaling " + role.label() + " of zone " + zone + " down to " + replicas + ", draining first: " + String.join(", ", surplus));
        if (kube.dryRun()) {
            shrink.run();
            return;
        }
        clearStaleMarks();
        // 先全部打上再一起等：一台一台等的话，先打的标记会在等后面几台时过期
        List<Target> targets = new ArrayList<>();
        for (String pod : surplus) {
            JsonNode found = existing(pod);
            Identity serving = serving(found);
            if (serving != null) {
                targets.add(mark(found, serving, false));
            }
        }
        targets.forEach(this::awaitDrained);
        shrink.run();
        targets.forEach(target -> {
            awaitGone(target);
            clear(target.node());
        });
    }

    /** 撤掉一个标记，让那台重新接客。 */
    void clearMark(long node) {
        clear(node);
        out.println(role.label() + " " + node + " of zone " + zone + " is not marked any more");
    }

    /** 开区时用：全部副本就绪、并且都在节点目录里。 */
    void awaitServing(Duration limit) {
        Boolean serving = waiter.until(limit, POLL, () -> {
            long want = statefulSet().path("spec").path("replicas").asLong();
            return pods().stream().filter(Rollout::ready).count() >= want && list().size() >= want ? true : null;
        });
        if (serving == null) {
            throw OpsFailure.failed("not every " + role.label() + " of zone " + zone + " is ready and in the node directory after "
                    + limit.toMinutes() + " min");
        }
    }

    /** 关区时用：停掉的进程全部离开目录。 */
    void awaitEmpty() {
        if (waiter.until(LEASE_SLACK, POLL, () -> list().isEmpty() ? true : null) == null) {
            throw OpsFailure.failed("zone " + zone + " still has a " + role.label() + " in the node directory after " + LEASE_SLACK.toSeconds()
                    + " s; find out where it runs, then run the same command again");
        }
    }

    /** 目录里的每一台，给人看。 */
    void print() {
        for (JsonNode view : list()) {
            String state = view.path("stale_mark").asBoolean() ? "  stale mark" : view.path(role.since).asLong(0) == 0 ? ""
                    : role.drained(view) == null ? "  draining" : "  drained";
            out.printf("  %s %d: %d players%s%n", role.label(), view.path("node_id").asLong(), view.path("player_count").asLong(), state);
        }
    }

    /** 还在旧修订上的 Pod。 */
    List<String> outdated() {
        String revision = statefulSet().path("status").path("updateRevision").asText();
        return pods().stream().filter(pod -> !revision.equals(revisionOf(pod))).map(Rollout::name).toList();
    }

    /** 这个区全部实例上的在线人数。 */
    long players() {
        long players = 0;
        for (JsonNode view : list()) {
            players += view.path("player_count").asLong();
        }
        return players;
    }

    private void replace(String pod, boolean forceLast) {
        JsonNode found = existing(pod);
        Identity serving = stopping(found) ? null : serving(found);
        if (stopping(found)) {
            out.println(pod + " is already being replaced"); // 上次删到一半中断
        } else if (serving == null) {
            out.println(pod + " is not up, replacing it without draining");
            delete(pod);
        } else {
            Target target = mark(found, serving, forceLast);
            awaitDrained(target);
            if (!same(target)) {
                throw abandon(target, "restarted right before deletion");
            }
            delete(pod);
            awaitGone(target);
            clear(target.node());
        }
        awaitNew(pod, uid(found));
    }

    private void delete(String pod) {
        kube.write(Duration.ofSeconds(60), null, "delete", "pod", pod, "--wait=false");
    }

    private JsonNode existing(String pod) {
        JsonNode found = kube.get("pod", pod);
        if (found == null) {
            throw OpsFailure.failed("pod " + pod + " does not exist; wait for the StatefulSet to create it, then run again");
        }
        return found;
    }

    /** Pod 里正在接客的进程。Pod 没就绪、也没有进程登记在目录里 = 上面没有人，返回 null。 */
    private Identity serving(JsonNode pod) {
        Identity identity = null;
        try {
            identity = identity(name(pod));
        } catch (OpsFailure e) {
            if (ready(pod)) {
                throw e;
            }
        }
        if (identity != null && entry(identity) != null) {
            return identity;
        }
        if (ready(pod)) {
            throw OpsFailure.failed(name(pod) + " is Ready but not in the node directory of zone " + zone + "; nothing was changed, look into it first");
        }
        return null;
    }

    private Target mark(JsonNode pod, Identity identity, boolean forceLast) {
        String name = name(pod);
        AdminApi.Reply reply = admin.post(role.path + role.mark, Map.of("zone_id", zone, "node_id", identity.node(),
                "ttl_sec", budget.markTtl().toSeconds(), "force", forceLast));
        if (reply.status() == 409 && reply.reason().equals(role.lastOne)) {
            throw OpsFailure.failed(name + " is the last " + role.label() + " of zone " + zone + " that takes players; add another one first, "
                    + "or pass --force-last and accept that everyone on it is disconnected");
        }
        JsonNode marked = AdminApi.ok(reply, "marking " + name);
        Target target = new Target(name, uid(pod), Duration.ofSeconds(pod.path("spec").path("terminationGracePeriodSeconds").asLong(30)),
                identity.node(), identity.instance(), marked.path(role.since).asLong(0));
        // 取身份与打标记之间进程可能已经换掉：标记打在了别的实例上
        if (target.since() == 0 || !identity.instance().equals(marked.path("instance_id").asText()) || !same(target)) {
            throw abandon(target, "restarted while it was being marked");
        }
        out.println(name + " (node " + target.node() + ") " + (marked.path("marked").asBoolean() ? "takes no new players" : "was already marked, continuing"));
        if (marked.has("peer_headroom")) {
            headroom(name, entry(identity), marked.path("peer_headroom").asLong());
        }
        return target;
    }

    private void headroom(String pod, JsonNode view, long room) {
        long online = view == null ? 0 : view.path("player_count").asLong();
        if (room >= 0 && room < online) {
            out.println("WARN " + pod + " has " + online + " players, the other gates have room for " + room + "; the rest stay until the deadline "
                    + "and are then disconnected");
        }
    }

    private void awaitDrained(Target target) {
        long[] printed = {-1};
        String result = waiter.until(budget.drain(), POLL, () -> {
            JsonNode view = entry(new Identity(target.node(), target.instance()));
            if (view == null) {
                throw abandon(target, "restarted or crashed while draining");
            }
            if (view.path(role.since).asLong(0) != target.since()) {
                throw OpsFailure.failed("the mark on " + target.pod() + " expired or was changed by someone else, it may take players again; "
                        + "nothing was deleted, run the same command again");
            }
            long players = view.path("player_count").asLong();
            if (players != printed[0]) {
                out.println(target.pod() + ": " + players + " players left");
                printed[0] = players;
            }
            return role.drained(view);
        });
        if (result == null) {
            throw OpsFailure.failed(target.pod() + " still has players after " + budget.drain().toMinutes() + " min; nothing was deleted. "
                    + "Run the same command to keep waiting, or let it take players again with: deploy clear-mark --role " + role.label()
                    + " --zone " + zone + " --node " + target.node());
        }
        if (result.equals("deadline")) {
            out.println("WARN " + target.pod() + " reached the drain deadline with players still on it; they will be disconnected and have to reconnect");
        }
    }

    private void awaitGone(Target target) {
        Duration limit = target.grace().plus(LEASE_SLACK);
        Boolean gone = waiter.until(limit, POLL, () -> entry(new Identity(target.node(), target.instance())) == null ? true : null);
        if (gone == null) {
            throw OpsFailure.failed("the old process of " + target.pod() + " is still in the node directory after " + limit.toSeconds()
                    + " s; its mark is kept. Look at the pod, then run the same command again");
        }
    }

    private void awaitNew(String name, String oldUid) {
        Boolean serving = waiter.until(budget.ready(), POLL, () -> {
            JsonNode pod = kube.get("pod", name);
            if (pod == null || uid(pod).equals(oldUid) || !ready(pod)) {
                return null;
            }
            try {
                JsonNode view = entry(identity(name));
                return view != null && view.path(role.since).asLong(0) == 0 ? true : null;
            } catch (OpsFailure e) {
                return null; // 端口还没开
            }
        });
        if (serving == null) {
            throw OpsFailure.failed("the new " + name + " did not come up within " + budget.ready().toSeconds()
                    + " s; the remaining ones were left alone. Look at it with kubectl describe pod " + name + ", then run the same command again");
        }
        out.println(name + ": replaced");
    }

    /** 模板没变的重启：先让修订变一次。OnDelete 下这一步不重启任何 Pod，但排空迁移挑目标时要靠它分出哪台已经换过。 */
    private void newRevision(String statefulSet, String current) {
        kube.write(REVISION_WAIT, null, "rollout", "restart", "statefulset/" + statefulSet);
        Boolean changed = waiter.until(REVISION_WAIT, Duration.ofSeconds(1),
                () -> current.equals(statefulSet().path("status").path("updateRevision").asText()) ? null : true);
        if (changed == null) {
            out.println("WARN the revision did not change; drained players may be moved to a " + role.label() + " that is replaced next");
        }
    }

    /** 上次中断留下的、打在已经不在的进程上的标记：不影响分配，但会挡住以后打标记。 */
    private void clearStaleMarks() {
        for (JsonNode view : list()) {
            if (view.path("stale_mark").asBoolean()) {
                clear(view.path("node_id").asLong());
            }
        }
    }

    private void clear(long node) {
        AdminApi.ok(admin.delete(role.path + role.mark + "/" + zone + "/" + node), "clearing the mark of " + role.label() + " " + node);
    }

    private OpsFailure abandon(Target target, String why) {
        clear(target.node());
        return OpsFailure.failed(target.pod() + " " + why + "; its mark is removed and nothing was deleted, run the same command again");
    }

    private JsonNode list() {
        return AdminApi.ok(admin.get(role.path + "/" + zone), "reading the " + role.label() + " directory of zone " + zone);
    }

    /** 目录里这个实例的条目；没有返回 null。 */
    private JsonNode entry(Identity identity) {
        for (JsonNode view : list()) {
            if (view.path("node_id").asLong() == identity.node() && view.path("instance_id").asText().equals(identity.instance())) {
                return view;
            }
        }
        return null;
    }

    private boolean same(Target target) {
        JsonNode pod = kube.get("pod", target.pod());
        if (pod == null || !uid(pod).equals(target.uid())) {
            return false;
        }
        try {
            return new Identity(target.node(), target.instance()).equals(identity(target.pod()));
        } catch (OpsFailure e) { // 只是没问到：标记留着，重跑接着等，不白等一轮排空
            throw OpsFailure.failed(e.getMessage() + "; nothing was deleted and its mark is kept, run the same command again to continue");
        }
    }

    /** Pod 里正在跑的进程；连不上或还没起完就抛。 */
    private Identity identity(String pod) {
        try (CommandRunner.Tunnel tunnel = kube.forward("pod/" + pod)) {
            HttpResponse<String> response = AdminApi.send(http,
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + tunnel.localPort() + "/gm/identity")).timeout(POLL).build());
            JsonNode body = AdminApi.parse(response.body());
            if (response.statusCode() != 200 || body.path("zone_id").asLong() != zone) {
                throw OpsFailure.failed(pod + " does not report itself as a running node of zone " + zone + ": HTTP " + response.statusCode());
            }
            return new Identity(body.path("node_id").asLong(), body.path("instance_id").asText());
        } catch (IOException e) {
            throw OpsFailure.failed(pod + " does not answer on its management port: " + e);
        }
    }

    private JsonNode statefulSet() {
        JsonNode set = waiter.until(REVISION_WAIT, Duration.ofSeconds(1), () -> {
            List<JsonNode> sets = kube.list("statefulset", selector());
            if (sets.size() != 1) {
                throw OpsFailure.failed("expected one " + role.workload + " StatefulSet for zone " + zone + " in " + kube.namespace()
                        + ", found " + sets.size());
            }
            // 刚改过模板时控制器可能还没算出新修订
            JsonNode found = sets.get(0);
            return found.path("status").path("observedGeneration").asLong() >= found.path("metadata").path("generation").asLong() ? found : null;
        });
        if (set == null) {
            throw OpsFailure.failed("the StatefulSet controller has not picked up the latest change of " + role.workload + " yet; run again");
        }
        return set;
    }

    /** 序号大的在前。 */
    private List<JsonNode> pods() {
        return kube.list("pod", selector()).stream().sorted(Comparator.comparingInt((JsonNode pod) -> ordinalOf(name(pod))).reversed()).toList();
    }

    private String selector() {
        return Workloads.NAME_LABEL + "=" + role.workload + "," + Workloads.ZONE_LABEL + "=" + zone;
    }

    private static String name(JsonNode object) {
        return object.path("metadata").path("name").asText();
    }

    private static String uid(JsonNode object) {
        return object.path("metadata").path("uid").asText();
    }

    private static String revisionOf(JsonNode pod) {
        return pod.path("metadata").path("labels").path("controller-revision-hash").asText();
    }

    private static int ordinalOf(String pod) {
        return Integer.parseInt(pod.substring(pod.lastIndexOf('-') + 1));
    }

    private static boolean stopping(JsonNode pod) {
        return pod.path("metadata").has("deletionTimestamp");
    }

    private static boolean ready(JsonNode pod) {
        return Kube.condition(pod, "Ready");
    }
}
