package com.game.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 假的 git 与 docker，真的文件、归档与校验和。 */
class ReleaseTest {

    private static final String VERSION = "v1.2.3";
    private static final String REGISTRY = "registry.test/team";
    private static final String COMMIT = "0123456789ab" + "c".repeat(28);
    private static final String CONTRACT = "d".repeat(40);

    @TempDir
    Path repo;
    @TempDir
    Path work;

    private final List<String> commands = new ArrayList<>();
    private final Set<String> failing = new HashSet<>();
    /** 本机镜像：ref → 镜像配置。 */
    private final Map<String, String> local = new HashMap<>();
    /** 镜像仓库：ref → 配置摘要。 */
    private final Map<String, String> remote = new HashMap<>();
    private String status = "";
    private String tagged = "";

    @BeforeEach
    void repository() throws IOException {
        write("CHANGELOG.md", "# 更新记录\n\n## [Unreleased]\n\n## [1.2.3] - 2026-12-25\n\n### 新增\n- 第一版\n\n## [1.2.2]\n- 旧的\n");
        write("contract/SOURCE.properties", "mmorpg.commit=" + CONTRACT + "\n");
        write("docs/design/db-migrations.md", "# 库结构\n\n## M1 建表\n\n## M14 加列\n\n正文提到 M99\n");
        for (String module : List.of("game-login", "game-gate", "game-robot", "game-ops")) {
            write(module + "/pom.xml", "<plugin><artifactId>spring-boot-maven-plugin</artifactId></plugin>");
            jar(module, VERSION, COMMIT);
        }
        write("game-common/pom.xml", "<project/>");
    }

    private void write(String path, String text) throws IOException {
        Path file = repo.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private void jar(String module, String version, String commit) throws IOException {
        Path target = Files.createDirectories(repo.resolve(module + "/target"));
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(target.resolve(module + "-0.1.0.jar")))) {
            jar.putNextEntry(new JarEntry("META-INF/build-info.properties"));
            jar.write(("build.release=" + version + "\nbuild.commit=" + commit + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    private Release release() {
        return new Release(new FakeTools(), repo, new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    }

    private class FakeTools implements CommandRunner {

        @Override
        public Result run(List<String> command, String stdin, Duration timeout) {
            String line = String.join(" ", command);
            commands.add(line);
            if (failing.stream().anyMatch(line::contains)) {
                return new Result(1, "", "it broke");
            }
            if (command.get(0).equals("git")) {
                return switch (command.get(3)) {
                    case "status" -> ok(status);
                    case "ls-files" -> ok("H pom.xml\n");
                    case "show" -> ok("2026-12-25T00:00:00+08:00\n");
                    default -> line.contains("refs/tags/") ? tagged.isEmpty() ? new Result(1, "", "") : ok(tagged + "\n") : ok(COMMIT + "\n");
                };
            }
            String last = command.get(command.size() - 1);
            switch (command.get(1)) {
                case "build" -> {
                    for (int i = 0; i < command.size(); i++) {
                        if (command.get(i).equals("--tag")) {
                            local.put(command.get(i + 1), config(arg(command, "MODULE"), arg(command, "GAME_BUILD_VERSION")));
                        }
                    }
                }
                case "save" -> archive(Path.of(command.get(3)), command.subList(4, command.size()));
                case "push" -> remote.put(last, "sha256:" + sha256(local.get(last)));
                case "buildx" -> {
                    if (!remote.containsKey(last)) {
                        return new Result(1, "", "ERROR: " + last + ": not found");
                    }
                    return ok(command.contains("--raw") ? "{\"config\":{\"digest\":\"" + remote.get(last) + "\"}}"
                            : "{\"digest\":\"sha256:" + sha256(last) + "\"}");
                }
                default -> { }
            }
            return ok("");
        }

        @Override
        public Tunnel forward(List<String> command) {
            throw new AssertionError("no cluster in a release");
        }
    }

    private static CommandRunner.Result ok(String stdout) {
        return new CommandRunner.Result(0, stdout, "");
    }

    private static String arg(List<String> command, String name) {
        return command.stream().filter(value -> value.startsWith(name + "=")).findFirst().orElseThrow().substring(name.length() + 1);
    }

    private static String config(String module, String version) {
        return """
                {"config":{"User":"10001:10001","Labels":{"org.opencontainers.image.title":"%s","org.opencontainers.image.version":"%s",\
                "org.opencontainers.image.revision":"%s","com.game.contract.mmorpg-commit":"%s"}}}""".formatted(module, version, COMMIT, CONTRACT);
    }

    /** 同 docker save：每个镜像一份配置，manifest.json 指过去。 */
    private void archive(Path tar, List<String> refs) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        List<String> manifest = new ArrayList<>();
        entry(bytes, "blobs/sha256/", "");
        for (String ref : refs) {
            String name = "blobs/sha256/" + sha256(local.get(ref));
            entry(bytes, name, local.get(ref));
            manifest.add("{\"Config\":\"" + name + "\",\"RepoTags\":[\"" + ref + "\"]}");
        }
        entry(bytes, "manifest.json", "[" + String.join(",", manifest) + "]");
        bytes.writeBytes(new byte[1024]);
        try {
            Files.write(tar, bytes.toByteArray());
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void entry(ByteArrayOutputStream tar, String name, String text) {
        byte[] content = text.getBytes(StandardCharsets.UTF_8);
        byte[] header = new byte[512];
        System.arraycopy(name.getBytes(StandardCharsets.US_ASCII), 0, header, 0, name.length());
        byte[] size = "%011o".formatted(content.length).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(size, 0, header, 124, size.length);
        tar.writeBytes(header);
        tar.writeBytes(content);
        tar.writeBytes(new byte[(512 - content.length % 512) % 512]);
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private Path packed() {
        Path directory = work.resolve("release");
        release().build(VERSION, REGISTRY);
        release().pack(VERSION, REGISTRY, directory);
        return directory;
    }

    @Test
    void 出镜像_打包_推送_得到能直接当values用的镜像清单() throws IOException {
        Path directory = packed();

        assertThat(local.keySet()).containsExactlyInAnyOrder(REGISTRY + "/game-login:v1.2.3-0123456789ab", REGISTRY + "/game-login:0123456789ab",
                REGISTRY + "/game-gate:v1.2.3-0123456789ab", REGISTRY + "/game-gate:0123456789ab", REGISTRY + "/game-robot:0123456789ab");
        Release.Manifest manifest = release().verify(VERSION, directory);
        assertThat(manifest.commit()).isEqualTo(COMMIT);
        assertThat(manifest.contractCommit()).isEqualTo(CONTRACT);
        assertThat(manifest.schema()).isEqualTo("M14");
        assertThat(manifest.images()).extracting(Release.Image::module).as("机器人不发布").containsExactly("game-gate", "game-login");
        assertThat(Files.readString(directory.resolve(Release.NOTES))).contains("第一版").doesNotContain("旧的");

        Path digests = work.resolve("digests.json");
        release().push(VERSION, directory, digests);
        ReleaseImages images = ReleaseImages.read(digests);
        assertThat(images.version()).isEqualTo(VERSION);
        assertThat(images.commit()).isEqualTo(COMMIT);
        assertThat(images.images()).containsOnlyKeys("game-gate", "game-login")
                .containsEntry("game-gate", REGISTRY + "/game-gate@sha256:" + sha256(REGISTRY + "/game-gate:v1.2.3-0123456789ab"));
        JsonNode schema = Kube.JSON.readTree(FakeCluster.repo().resolve("deploy/helm/game-platform/values.schema.json").toFile());
        Kube.JSON.readTree(digests.toFile()).fieldNames().forEachRemaining(key -> assertThat(schema.path("properties").has(key)).as(key).isTrue());
    }

    @Test
    void 推到一半断了可以重跑_同名不同内容就拒绝() {
        Path directory = packed();
        failing.add("docker push " + REGISTRY + "/game-login");
        assertThatThrownBy(() -> release().push(VERSION, directory, work.resolve("digests.json"))).isInstanceOf(OpsFailure.class);
        assertThat(remote).hasSize(1);

        failing.clear();
        commands.clear();
        release().push(VERSION, directory, work.resolve("digests.json"));
        assertThat(commands).filteredOn(line -> line.startsWith("docker push")).as("推过的不再推")
                .containsExactly("docker push " + REGISTRY + "/game-login:v1.2.3-0123456789ab");

        remote.replaceAll((ref, digest) -> "sha256:" + "e".repeat(64));
        commands.clear();
        assertThatThrownBy(() -> release().push(VERSION, directory, work.resolve("digests.json"))).isInstanceOf(OpsFailure.class)
                .hasMessageContaining("nobody may reuse a released tag");
        assertThat(commands).noneMatch(line -> line.startsWith("docker push"));
    }

    @Test
    void 查不到仓库是不是有这个镜像时不推() {
        Path directory = packed();
        failing.add("imagetools");

        assertThatThrownBy(() -> release().push(VERSION, directory, work.resolve("digests.json"))).isInstanceOf(OpsFailure.class)
                .hasMessageContaining("cannot look up");
        assertThat(remote).isEmpty();
    }

    @Test
    void 制品被动过就不认() throws IOException {
        Path directory = packed();
        assertThatThrownBy(() -> release().verify("v1.2.4", directory)).hasMessageContaining("is v1.2.3, not v1.2.4");
        assertThatThrownBy(() -> release().pack(VERSION, REGISTRY, directory)).as("不覆盖已有的").hasMessageContaining("is not empty");

        Files.writeString(directory.resolve(Release.NOTES), "改过");
        assertThatThrownBy(() -> release().verify(VERSION, directory)).hasMessageContaining("RELEASE_NOTES.md does not match");

        Files.writeString(directory.resolve("extra.txt"), "多一个");
        assertThatThrownBy(() -> release().verify(VERSION, directory)).hasMessageContaining("must contain exactly");
    }

    @Test
    void 归档里少一个镜像就停() {
        release().build(VERSION, REGISTRY);
        // docker 一次导出多个镜像时，层完全相同的那个可能不声不响地没进归档
        FakeTools tools = new FakeTools() {
            @Override
            public Result run(List<String> command, String stdin, Duration timeout) {
                return super.run(command.get(1).equals("save") ? command.subList(0, command.size() - 1) : command, stdin, timeout);
            }
        };
        Release release = new Release(tools, repo, new PrintStream(new ByteArrayOutputStream()));

        assertThatThrownBy(() -> release.pack(VERSION, REGISTRY, work.resolve("release"))).isInstanceOf(OpsFailure.class)
                .hasMessageContaining("the archive holds [" + REGISTRY + "/game-gate:");
    }

    @Test
    void 出镜像前核对jar_漏传构建参数或是旧的就停() throws IOException {
        jar("game-gate", "unreleased", COMMIT);
        assertThatThrownBy(() -> release().build(VERSION, REGISTRY)).isInstanceOf(OpsFailure.class).hasMessageContaining("has no jar built for v1.2.3");
        jar("game-gate", VERSION, "e".repeat(40));
        assertThatThrownBy(() -> release().build(VERSION, REGISTRY)).isInstanceOf(OpsFailure.class);
        assertThat(commands).noneMatch(line -> line.startsWith("docker"));
    }

    @Test
    void 发布前核对_版本号_更新记录_工作树_已有的标签() {
        release().check(VERSION);
        tagged = COMMIT;
        release().check(VERSION);

        tagged = "e".repeat(40);
        assertThatThrownBy(() -> release().check(VERSION)).hasMessageContaining("already points at");
        tagged = "";
        status = "?? left-over.txt\n";
        assertThatThrownBy(() -> release().check(VERSION)).hasMessageContaining("not clean");
        status = "";
        assertThatThrownBy(() -> release().check("v9.9.9")).hasMessageContaining("exactly one section");
        for (String wrong : List.of("1.2.3", "v1.2", "v01.2.3", "V1.2.3", "v1.2.3 ", "v1.2.3-", "v1.2.3-rc..1", "v1.2.3-" + "a".repeat(200))) {
            assertThatThrownBy(() -> release().check(wrong)).as(wrong).isInstanceOf(OpsFailure.class).extracting(e -> ((OpsFailure) e).exitCode()).isEqualTo(2);
        }
        ReleaseRules.requireVersion("v0.1.0-rc.1");
    }

    @Test
    void 更新记录_空段和重复段都不行() {
        assertThatThrownBy(() -> ReleaseRules.notes("## [1.2.3]\n\n### 新增\n\n[1.2.3]: https://example.invalid\n", VERSION)).hasMessageContaining("is empty");
        assertThatThrownBy(() -> ReleaseRules.notes("## [1.2.3]\n- a\n## [1.2.3]\n- b\n", VERSION)).hasMessageContaining("found 2");
        assertThat(ReleaseRules.notes("## [1.2.3] - 2026-12-25\n\n- a\n\n## [1.2.2]\n- b\n", VERSION)).isEqualTo("- a\n");
    }
}
