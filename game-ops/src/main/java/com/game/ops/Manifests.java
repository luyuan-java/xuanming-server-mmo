package com.game.ops;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.BinaryOperator;
import java.util.stream.Stream;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

/** 渲染出来的 K8s 清单；只认本仓 chart 用到的写法。 */
final class Manifests {

    /**
     * 一个容器和它所在的工作负载。
     *
     * @param longRunning 常驻工作负载的主容器（不是 init 容器、不是 Job）
     */
    record Container(String kind, String workload, JsonNode podLabels, JsonNode spec, boolean longRunning) {

        String image() {
            return spec.path("image").asText("");
        }

        /** 镜像仓库名的最后一段，也就是 Maven 模块名。 */
        String module() {
            String name = image().substring(image().lastIndexOf('/') + 1);
            int end = name.indexOf('@') >= 0 ? name.indexOf('@') : name.indexOf(':');
            return end < 0 ? name : name.substring(0, end);
        }

        /** 本仓一个服务进程的主容器；借同一个镜像跑运维命令的不算。 */
        boolean service() {
            return longRunning && !module().isEmpty() && module().equals(podLabels.path(Workloads.NAME_LABEL).asText());
        }
    }

    /** 容器里一个取自 Secret 的环境变量。 */
    record SecretRef(String variable, String secret, String key, boolean optional) {
    }

    private final List<JsonNode> documents;

    private Manifests(List<JsonNode> documents) {
        this.documents = documents;
    }

    static Manifests parse(Collection<String> renderedCharts) {
        List<JsonNode> documents = new ArrayList<>();
        for (String text : renderedCharts) {
            try {
                for (Object document : new Yaml(new SafeConstructor(new LoaderOptions())).loadAll(text)) {
                    if (document != null) {
                        documents.add(Kube.JSON.valueToTree(document));
                    }
                }
            } catch (YAMLException e) {
                throw OpsFailure.unusable("the rendered manifests are not valid YAML");
            }
        }
        return new Manifests(documents);
    }

    List<JsonNode> ofKind(String kind) {
        return documents.stream().filter(d -> kind.equals(d.path("kind").asText())).toList();
    }

    List<Container> containers() {
        List<Container> containers = new ArrayList<>();
        for (JsonNode document : documents) {
            String kind = document.path("kind").asText();
            JsonNode template = switch (kind) {
                case "Deployment", "StatefulSet", "DaemonSet", "Job" -> document.path("spec").path("template");
                case "CronJob" -> document.path("spec").path("jobTemplate").path("spec").path("template");
                case "Pod" -> document;
                default -> null;
            };
            if (template == null) {
                continue;
            }
            String name = document.path("metadata").path("name").asText();
            JsonNode labels = template.path("metadata").path("labels");
            template.path("spec").path("initContainers").forEach(c -> containers.add(new Container(kind, name, labels, c, false)));
            boolean longRunning = kind.equals("Deployment") || kind.equals("StatefulSet");
            template.path("spec").path("containers").forEach(c -> containers.add(new Container(kind, name, labels, c, longRunning)));
        }
        return containers;
    }

    static List<SecretRef> secretRefs(Container container) {
        List<SecretRef> refs = new ArrayList<>();
        for (JsonNode entry : container.spec().path("env")) {
            JsonNode ref = entry.path("valueFrom").path("secretKeyRef");
            if (!ref.isMissingNode()) {
                refs.add(new SecretRef(entry.path("name").asText(), ref.path("name").asText(), ref.path("key").asText(), ref.path("optional").asBoolean()));
            }
        }
        return refs;
    }

    /**
     * 容器启动时看到的环境变量。
     *
     * @param secrets （Secret 名，键）→ 取值，没有返回 null
     */
    Map<String, String> environment(Container container, BinaryOperator<String> secrets) {
        Map<String, String> environment = new LinkedHashMap<>();
        for (JsonNode source : container.spec().path("envFrom")) {
            configMap(source.path("configMapRef").path("name").asText()).properties()
                    .forEach(entry -> environment.put(entry.getKey(), entry.getValue().asText()));
        }
        for (JsonNode entry : container.spec().path("env")) {
            String name = entry.path("name").asText();
            JsonNode from = entry.path("valueFrom");
            if (from.has("configMapKeyRef")) {
                JsonNode ref = from.path("configMapKeyRef");
                environment.put(name, configMap(ref.path("name").asText()).path(ref.path("key").asText()).asText(null));
            } else if (from.has("secretKeyRef")) {
                environment.put(name, secrets.apply(from.path("secretKeyRef").path("name").asText(), from.path("secretKeyRef").path("key").asText()));
            } else if (from.isMissingNode()) {
                environment.put(name, entry.path("value").asText(""));
            } else {
                environment.put(name, "from-pod"); // Pod 名、IP 之类，部署前没有
            }
        }
        environment.values().removeIf(Objects::isNull);
        return environment;
    }

    /** 写库工作负载 → 名册上有几个账号槽位。 */
    Map<String, Integer> writerSlots() {
        Map<String, Integer> slots = new TreeMap<>();
        for (JsonNode map : ofKind("ConfigMap")) {
            if ("true".equals(map.path("metadata").path("labels").path(Workloads.SQL_ROSTERS_LABEL).asText())) {
                map.path("data").forEach(text -> {
                    JsonNode roster = AdminApi.parse(text.asText());
                    if (roster.path("workload").asText().isEmpty() || roster.path("principals").isEmpty()) {
                        throw OpsFailure.unusable("the rendered manifests contain a broken SQL account roster");
                    }
                    slots.put(roster.path("workload").asText(), roster.path("principals").size());
                });
            }
        }
        return slots;
    }

    /** 清单里全部 NodePort，写了几个就有几个。 */
    List<Integer> nodePorts() {
        return ofKind("Service").stream().flatMap(service -> {
            Stream.Builder<Integer> ports = Stream.builder();
            service.path("spec").path("ports").forEach(port -> {
                if (port.has("nodePort")) {
                    ports.add(port.path("nodePort").asInt());
                }
            });
            return ports.build();
        }).toList();
    }

    private JsonNode configMap(String name) {
        return ofKind("ConfigMap").stream().filter(m -> name.equals(m.path("metadata").path("name").asText())).findFirst()
                .map(m -> m.path("data")).orElseGet(Kube.JSON::createObjectNode);
    }
}
