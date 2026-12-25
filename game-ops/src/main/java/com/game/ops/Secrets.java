package com.game.ops;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.game.common.startup.ServiceSecret;
import com.game.common.token.GateSessionIdentityAuth;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * 秘密的补齐、校验与写入：应用秘密、控制账号口令，以及每个写库工作负载的槽位口令。取值只有三个来源：操作人给的 env 文件（或 stdin）、集群里现有的 Secret、现场生成；
 * 只在内存里过一遍，经 stdin 写回集群，输出里只有键名。
 *
 * <p>可以不配的入口（各服务的管理接口等）没人给值就不生成：生成了等于把它打开。写成空值（{@code KEY=}）= 撤掉，关上的入口不留凭据。
 *
 * <p>重跑不会换掉已有的值：env 文件里没写的键沿用集群里的那份。换某个共享密钥 = 在 env 文件里给新值，
 * 它没有新旧并存期，签发方与验证方滚完之前互相不认，要在停服窗口里做；gate 会话身份有并存期，走 {@link #rotateGateIdentity}。
 */
final class Secrets {

    /** 轮换期间等着接班的 gate 私钥；不注入任何容器。 */
    static final String NEXT_PRIVATE_KEY = "GAME_GATE_IDENTITY_NEXT_PRIVATE_KEY";
    private static final String PRIVATE_KEY = ServiceSecret.GAME_GATE_IDENTITY_PRIVATE_KEY.name();
    private static final String PUBLIC_KEYS = ServiceSecret.GAME_GATE_IDENTITY_PUBLIC_KEYS.name();
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Kube kube;
    private final PrintStream out;

    Secrets(Kube kube, PrintStream out) {
        this.kube = kube;
        this.out = out;
    }

    /**
     * env 文件：{@code KEY=value}，{@code #} 开头是注释；值用双引号括起来时可以跨行（PEM 证书），引号里原样取。
     */
    static Map<String, String> parseEnvFile(List<String> lines) {
        Map<String, String> values = new LinkedHashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank() || line.stripLeading().startsWith("#")) {
                continue;
            }
            int number = i + 1;
            int eq = line.indexOf('=');
            String key = eq < 0 ? "" : line.substring(0, eq).strip();
            if (!key.matches("[A-Z][A-Z0-9_]*")) {
                throw OpsFailure.unusable("env file line " + number + " is not KEY=value"); // 不回显内容：可能是写歪的秘密
            }
            String value = line.substring(eq + 1).strip();
            if (value.startsWith("\"")) {
                StringBuilder text = new StringBuilder(value.substring(1));
                while (text.indexOf("\"") < 0) {
                    if (++i == lines.size()) {
                        throw OpsFailure.unusable("env file line " + number + " opens a quote that is never closed");
                    }
                    text.append('\n').append(lines.get(i));
                }
                if (text.indexOf("\"") != text.toString().stripTrailing().length() - 1) {
                    throw OpsFailure.unusable("env file line " + number + " has text after the closing quote");
                }
                value = text.substring(0, text.indexOf("\""));
            }
            if (values.put(key, value) != null) {
                throw OpsFailure.unusable("env file sets " + key + " twice");
            }
        }
        return values;
    }

    /**
     * 渲染结果里引用到的每个 Secret 键、每个写库工作负载的槽位口令都补齐并校验，全部合格才写。
     *
     * @param required 按各服务的配置必须有的键（{@link Preflight#requiredSecrets}）：带条件的键在 chart 里一律写成 optional
     */
    void apply(Manifests manifests, Set<String> required, Map<String, String> supplied) {
        Map<String, Map<String, Boolean>> needed = new TreeMap<>();
        for (Manifests.Container container : manifests.containers()) {
            for (Manifests.SecretRef ref : Manifests.secretRefs(container)) {
                needed.computeIfAbsent(ref.secret(), s -> new TreeMap<>())
                        .merge(ref.key(), ref.optional() && !required.contains(ref.key()), Boolean::logicalAnd);
            }
        }
        Set<String> unused = new TreeSet<>(supplied.keySet());
        List<String> problems = new ArrayList<>();
        List<Runnable> writes = new ArrayList<>();
        needed.forEach((secret, keys) -> {
            Map<String, String> existing = kube.secret(secret);
            Map<String, String> merged = fill(secret, keys, existing, supplied, problems);
            if (!merged.equals(existing)) {
                writes.add(() -> write(secret, existing, merged));
            } else {
                out.println(secret + ": unchanged");
            }
            unused.removeAll(keys.keySet());
            unused.removeAll(missing(existing, merged));
        });
        if (!unused.isEmpty()) {
            out.println("WARN not used by any workload, not stored: " + String.join(", ", unused));
        }
        manifests.writerSlots().forEach((workload, slots) -> {
            String secret = workload + Workloads.SLOT_SECRET_SUFFIX;
            List<String> passwords = slotPasswords(kube.secret(secret).get(Workloads.SLOT_PASSWORDS));
            if (passwords.size() > slots) {
                problems.add(secret + " holds " + passwords.size() + " passwords but the chart has " + slots + " slots; writerSlots may only grow");
            } else if (passwords.size() < slots) {
                while (passwords.size() < slots) {
                    passwords.add(random());
                }
                writes.add(() -> write(secret, Map.of(), Map.of(Workloads.SLOT_PASSWORDS, Kube.JSON.valueToTree(passwords).toString())));
            }
        });
        if (!problems.isEmpty()) {
            throw OpsFailure.failed("secrets not written:\n  " + String.join("\n  ", problems));
        }
        writes.forEach(Runnable::run);
    }

    /** 原来有、现在没有的键。 */
    private static Set<String> missing(Map<String, String> before, Map<String, String> after) {
        Set<String> missing = new TreeSet<>(before.keySet());
        missing.removeAll(after.keySet());
        return missing;
    }

    /** 槽位口令，按序号排；{@code json} 为 null 时是空表。 */
    static List<String> slotPasswords(String json) {
        List<String> passwords = new ArrayList<>();
        if (json != null) {
            AdminApi.parse(json).forEach(password -> passwords.add(password.asText()));
        }
        return passwords;
    }

    /** @param keys 键 → 是不是可以没有 */
    private Map<String, String> fill(String secret, Map<String, Boolean> keys, Map<String, String> existing, Map<String, String> supplied,
                                     List<String> problems) {
        Map<String, String> merged = new TreeMap<>(existing);
        Set<String> generated = new TreeSet<>();
        Set<String> unset = new TreeSet<>();
        supplied.forEach((key, value) -> {
            if (value.isBlank() && keys.getOrDefault(key, true)) {
                merged.remove(key);
            } else if (keys.containsKey(key)) {
                merged.put(key, value);
            }
        });
        report(secret, "removing, blank in the env file", missing(existing, merged));
        if (keys.containsKey(PRIVATE_KEY) && !merged.containsKey(PRIVATE_KEY) && !merged.containsKey(PUBLIC_KEYS)) {
            KeyPair pair = GateSessionIdentityAuth.generateKeyPair();
            merged.put(PRIVATE_KEY, GateSessionIdentityAuth.encodePrivateKeyBase64(pair.getPrivate()));
            merged.put(PUBLIC_KEYS, GateSessionIdentityAuth.encodePublicKeyBase64(pair.getPublic()));
            generated.addAll(List.of(PRIVATE_KEY, PUBLIC_KEYS));
        }
        Map<ServiceSecret, String> shared = new EnumMap<>(ServiceSecret.class);
        keys.forEach((key, optional) -> {
            ServiceSecret known = known(key);
            if (!merged.containsKey(key) && !optional && known != null && known.kind() == ServiceSecret.Kind.SHARED) {
                merged.put(key, random());
                generated.add(key);
            }
            String value = merged.get(key);
            if (value == null) {
                if (optional) {
                    unset.add(key);
                } else {
                    problems.add(secret + " " + key + " is not set; put it in the env file");
                }
                return;
            }
            String weakness = known != null ? known.weakness(value) : value.isBlank() ? "missing" : null;
            if (weakness != null) {
                problems.add(secret + " " + key + ": " + weakness);
            }
            if (weakness == null && known != null && known.kind() == ServiceSecret.Kind.SHARED) {
                shared.forEach((other, otherValue) -> {
                    if (otherValue.equals(value)) {
                        problems.add(secret + " " + key + " has the same value as " + other + "; every trust domain needs its own secret");
                    }
                });
                shared.put(known, value);
            }
        });
        report(secret, "generated", generated);
        report(secret, "not set (optional)", unset);
        Set<String> stale = new TreeSet<>(existing.keySet());
        stale.removeAll(keys.keySet());
        stale.retainAll(merged.keySet());
        stale.remove(NEXT_PRIVATE_KEY);
        report(secret, "kept but no longer used, remove with KEY= in the env file", stale);
        return merged;
    }

    /**
     * 换 gate 会话身份密钥，三步，每步之间要把受影响的进程滚完（同 mmorpg docs/design/gate-online-identity.md §4）。
     * 每一步都可以重跑。
     */
    void rotateGateIdentity(String step) {
        Map<String, String> existing = kube.secret(Workloads.SECRETS);
        String privateKey = existing.get(PRIVATE_KEY);
        String publicKeys = existing.get(PUBLIC_KEYS);
        String next = existing.get(NEXT_PRIVATE_KEY);
        if (privateKey == null || publicKeys == null) {
            throw OpsFailure.failed(Workloads.SECRETS + " has no gate identity yet; run game-ops deploy secrets first");
        }
        Map<String, String> values = new TreeMap<>(existing);
        String todo;
        switch (step) {
            case "add" -> {
                if (next == null) {
                    KeyPair pair = GateSessionIdentityAuth.generateKeyPair();
                    values.put(NEXT_PRIVATE_KEY, GateSessionIdentityAuth.encodePrivateKeyBase64(pair.getPrivate()));
                    values.put(PUBLIC_KEYS, publicKeys + "," + GateSessionIdentityAuth.encodePublicKeyBase64(pair.getPublic()));
                }
                todo = "roll every service so that it accepts both keys (platform-up, then zone-apply and gate-roll for every zone), then use switch";
            }
            case "switch" -> {
                if (next == null) {
                    throw OpsFailure.failed("no new key is waiting; start with add, or go on with finish if switch already ran");
                }
                values.put(PRIVATE_KEY, next);
                values.remove(NEXT_PRIVATE_KEY);
                todo = "roll the gates so that they sign with the new key (zone-apply and gate-roll for every zone), then use finish";
            }
            case "finish" -> {
                if (next != null) {
                    throw OpsFailure.failed("the gates still sign with the old key; use switch and roll the gates first");
                }
                values.put(PUBLIC_KEYS, Arrays.stream(publicKeys.split("[,;\\s]+")).filter(key -> signedBy(privateKey, key)).findFirst()
                        .orElseThrow(() -> OpsFailure.failed("no public key in the secret matches the private key")));
                todo = "the old key stays accepted until each service is rolled; the next platform-up does that";
            }
            default -> throw OpsFailure.unusable("--rotate-gate-identity must be add, switch or finish");
        }
        if (values.equals(existing)) {
            out.println(Workloads.SECRETS + ": unchanged, this step is already done");
        } else {
            write(Workloads.SECRETS, existing, values);
        }
        out.println("next: " + todo);
    }

    private static boolean signedBy(String privateKey, String publicKey) {
        try {
            GateSessionIdentityAuth.forSigner(privateKey, publicKey);
            return true;
        } catch (IllegalStateException e) {
            return false;
        }
    }

    private void write(String name, Map<String, String> existing, Map<String, String> values) {
        ObjectNode secret = Kube.JSON.createObjectNode().put("apiVersion", "v1").put("kind", "Secret").put("type", "Opaque");
        secret.putObject("metadata").put("name", name);
        ObjectNode data = secret.putObject("data");
        values.forEach((key, value) -> data.put(key, Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8))));
        // --force-conflicts：别的工具建过的同名 Secret 从此归本工具管
        kube.write(TIMEOUT, secret.toString(), "apply", "--server-side", "--force-conflicts", "--field-manager=game-ops", "-f", "-");
        Set<String> removed = missing(existing, values);
        if (!removed.isEmpty()) {
            // apply 只撤得掉它自己写过的键，手工放进去的要点名删。补丁不带引号：Windows 上传参会把引号吃掉
            String patch = removed.stream().map(key -> key + ": null").collect(Collectors.joining(", ", "data: {", "}"));
            kube.write(TIMEOUT, null, "patch", "secret", name, "--type=merge", "-p", patch);
        }
        out.println(name + (kube.dryRun() ? ": would be written, " : ": written, ") + values.size() + " keys");
    }

    /** 现在这份应用秘密的版本；写进 Pod 模板注解，换了值下一次发布就会滚动。没有返回 "0"。 */
    static String revision(Kube kube) {
        JsonNode secret = kube.get("secret", Workloads.SECRETS);
        return secret == null ? "0" : secret.path("metadata").path("resourceVersion").asText("0");
    }

    private void report(String secret, String what, Set<String> keys) {
        if (!keys.isEmpty()) {
            out.println(secret + ": " + what + ": " + String.join(", ", keys));
        }
    }

    private static ServiceSecret known(String key) {
        return Arrays.stream(ServiceSecret.values()).filter(s -> s.name().equals(key)).findFirst().orElse(null);
    }

    private static String random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
