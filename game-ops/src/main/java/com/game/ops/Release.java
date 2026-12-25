package com.game.ops;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 发布制品（docs/porting/ops-release-spec.md §5.10）：查版本 → 出镜像 → 打包 → 推送。前三步只在 CI 的机器上产出文件，
 * 推送由负责人看过制品之后另外触发。从不创建 git tag。
 */
final class Release {

    static final String MANIFEST = "release-manifest.json";
    static final String NOTES = "RELEASE_NOTES.md";
    static final String IMAGES = "images.tar";
    static final String SUMS = "sha256sums.txt";

    private static final Duration QUICK = Duration.ofMinutes(2);
    private static final Duration LONG = Duration.ofMinutes(30);
    private static final String RUN_AS = "10001:10001";
    /** 包还不存在时有的仓库回 denied 而不是 not found；真没有权限的话，接下来的 push 会失败。 */
    private static final Pattern NOT_THERE = Pattern.compile("not found|manifest unknown|name unknown|denied|403|404");
    private static final Pattern MIGRATION = Pattern.compile("(?m)^## (M[1-9][0-9]*)\\b");

    /** @param imageId 镜像配置的摘要，见 {@link ImageArchive.Image} */
    record Image(String module, String ref, String imageId) {
    }

    /** @param schema 库结构文档里最新的一节（{@code M14}）：部署前要跑到这里 */
    record Manifest(String version, String commit, String contractCommit, String schema, List<Image> images) {
    }

    private final CommandRunner runner;
    private final Path repo;
    private final PrintStream out;

    Release(CommandRunner runner, Path repo, PrintStream out) {
        this.runner = runner;
        this.repo = repo;
        this.out = out;
    }

    /** 这个版本能不能从当前检出发布；放在长构建之前。 */
    void check(String version) {
        ReleaseRules.notes(text("CHANGELOG.md"), version);
        String commit = cleanCommit();
        CommandRunner.Result tag = runner.run(git("rev-parse", "--quiet", "--verify", "refs/tags/" + version + "^{commit}"), null, QUICK);
        if (tag.ok() && !tag.stdout().strip().equals(commit)) {
            throw OpsFailure.failed("tag " + version + " already points at " + tag.stdout().strip() + ", this checkout is " + commit
                    + "; pick a new version");
        }
        out.println("ok: " + version + " can be released from " + commit);
    }

    /**
     * 用打好的 jar 出全部镜像。每个镜像两个 tag：发布用的 {@code vX.Y.Z-<sha12>}，和整栈冒烟用的 {@code <sha12>}（只在本机），
     * 所以冒烟跑的就是要发布的那一批。
     */
    void build(String version, String registry) {
        ReleaseRules.requireVersion(version);
        String commit = cleanCommit();
        String contract = contractCommit();
        String created = exec(QUICK, git("show", "--no-patch", "--format=%cI", "HEAD")).strip();
        List<String> services = services();
        services.forEach(module -> requireJar(module, version, commit));
        for (String module : Stream.concat(services.stream(), Stream.of(Workloads.ROBOT)).toList()) {
            List<String> command = new ArrayList<>(List.of("docker", "build", "--file", repo.resolve("deploy/docker/Dockerfile").toString(),
                    // 来源证明会把单个镜像变成清单列表，推送之后就没法按配置摘要核对
                    "--provenance=false",
                    "--build-arg", "MODULE=" + module, "--build-arg", "GAME_BUILD_VERSION=" + version,
                    "--build-arg", "GAME_BUILD_COMMIT=" + commit, "--build-arg", "GAME_BUILD_CONTRACT=" + contract,
                    "--build-arg", "GAME_BUILD_CREATED=" + created,
                    "--tag", registry + "/" + module + ":" + commit.substring(0, 12)));
            if (!module.equals(Workloads.ROBOT)) {
                command.addAll(List.of("--tag", ref(registry, module, version, commit)));
            }
            command.add(repo.toString());
            exec(LONG, command);
            out.println("built " + module);
        }
    }

    /** 把镜像导出成一个归档，写清单、发布说明与校验和。目录必须是空的：同一个版本不许有两份内容。 */
    void pack(String version, String registry, Path directory) {
        String notes = ReleaseRules.notes(text("CHANGELOG.md"), version);
        String commit = cleanCommit();
        Map<String, String> refs = new TreeMap<>();
        services().forEach(module -> refs.put(module, ref(registry, module, version, commit)));
        try {
            Files.createDirectories(directory);
            if (!names(directory).isEmpty()) {
                throw OpsFailure.unusable(directory + " is not empty; use a new directory");
            }
            List<String> save = new ArrayList<>(List.of("docker", "save", "--output", directory.resolve(IMAGES).toString()));
            save.addAll(refs.values());
            exec(LONG, save);
            Map<String, ImageArchive.Image> archived = ImageArchive.read(directory.resolve(IMAGES));
            List<Image> images = new ArrayList<>();
            refs.forEach((module, ref) -> images.add(new Image(module, ref, archived.containsKey(ref) ? archived.get(ref).imageId() : "")));
            Manifest manifest = new Manifest(version, commit, contractCommit(), schema(), images);
            requireArchive(manifest, archived);
            Files.writeString(directory.resolve(MANIFEST), Kube.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(manifest) + "\n");
            Files.writeString(directory.resolve(NOTES), "# " + version + "\n\n提交 `" + commit + "`，契约提交 `" + manifest.contractCommit()
                    + "`，库结构到 " + manifest.schema() + "。\n\n" + notes);
            StringBuilder sums = new StringBuilder();
            for (String name : List.of(MANIFEST, NOTES, IMAGES)) {
                sums.append(sha256(directory.resolve(name))).append("  ").append(name).append('\n');
            }
            Files.writeString(directory.resolve(SUMS), sums);
        } catch (IOException e) {
            throw OpsFailure.unusable("cannot write the release to " + directory + ": " + e);
        }
        verify(version, directory);
    }

    /** 制品齐全、没被改过，归档里正好是清单上的那些镜像。 */
    Manifest verify(String version, Path directory) {
        try {
            Set<String> expected = new TreeSet<>(List.of(MANIFEST, NOTES, IMAGES, SUMS));
            if (!names(directory).equals(expected)) {
                throw OpsFailure.failed(directory + " must contain exactly " + expected + ", found " + names(directory));
            }
            Map<String, String> sums = Files.readAllLines(directory.resolve(SUMS)).stream()
                    .collect(Collectors.toMap(line -> line.substring(Math.min(66, line.length())), line -> line.substring(0, Math.min(64, line.length()))));
            expected.remove(SUMS);
            for (String name : expected) {
                if (!sha256(directory.resolve(name)).equals(sums.get(name))) {
                    throw OpsFailure.failed(name + " does not match " + SUMS);
                }
            }
            Manifest manifest = Kube.JSON.readValue(directory.resolve(MANIFEST).toFile(), Manifest.class);
            if (!manifest.version().equals(version)) {
                throw OpsFailure.failed("the release in " + directory + " is " + manifest.version() + ", not " + version);
            }
            requireArchive(manifest, ImageArchive.read(directory.resolve(IMAGES)));
            out.println("ok: " + version + ", " + manifest.images().size() + " images from " + manifest.commit());
            return manifest;
        } catch (IOException e) {
            throw OpsFailure.failed("cannot read the release in " + directory + ": " + e);
        }
    }

    /**
     * 推到镜像仓库并记下摘要。可以重跑：已经推上去的同一个镜像跳过；同名但内容不同就拒绝，仓库本身不保证 tag 不可变。
     *
     * @param output 写 {@link ReleaseImages} 的文件
     */
    void push(String version, Path directory, Path output) {
        Manifest manifest = verify(version, directory);
        exec(LONG, List.of("docker", "load", "--input", directory.resolve(IMAGES).toString()));
        Map<String, String> pinned = new TreeMap<>();
        for (Image image : manifest.images()) {
            String remote = remoteImageId(image.ref());
            if (remote == null) {
                exec(LONG, List.of("docker", "push", image.ref()));
                remote = remoteImageId(image.ref());
            }
            if (!image.imageId().equals(remote)) {
                throw OpsFailure.failed(image.ref() + " in the registry is a different image; nobody may reuse a released tag, release a new version");
            }
            String digest = json(exec(QUICK, List.of("docker", "buildx", "imagetools", "inspect", "--format", "{{json .Manifest}}", image.ref())))
                    .path("digest").asText();
            if (!digest.startsWith("sha256:")) {
                throw OpsFailure.failed("the registry gives no digest for " + image.ref() + "; run the same command again");
            }
            pinned.put(image.module(), image.ref().substring(0, image.ref().lastIndexOf(':')) + "@" + digest);
            out.println("pushed " + image.ref() + " " + digest);
        }
        new ReleaseImages(output, version, manifest.commit(), pinned).write();
        out.println("wrote " + output);
    }

    /** 仓库里这个 ref 的镜像配置摘要；还没有返回 null。 */
    private String remoteImageId(String ref) {
        CommandRunner.Result result = runner.run(List.of("docker", "buildx", "imagetools", "inspect", "--raw", ref), null, QUICK);
        if (result.ok()) {
            return json(result.stdout()).path("config").path("digest").asText();
        }
        if (NOT_THERE.matcher(result.stderr().toLowerCase(Locale.ROOT)).find()) {
            return null;
        }
        throw OpsFailure.failed("cannot look up " + ref + ": " + result.stderr().strip());
    }

    /** 归档里正好是清单上的镜像，标签写的版本、提交与契约一致，不以 root 运行。 */
    private static void requireArchive(Manifest manifest, Map<String, ImageArchive.Image> archived) {
        Set<String> refs = manifest.images().stream().map(Image::ref).collect(Collectors.toCollection(TreeSet::new));
        if (!refs.equals(archived.keySet())) {
            throw OpsFailure.failed("the archive holds " + new TreeSet<>(archived.keySet()) + ", the release has " + refs);
        }
        for (Image image : manifest.images()) {
            ImageArchive.Image found = archived.get(image.ref());
            JsonNode labels = found.config().path("Labels");
            if (!found.imageId().equals(image.imageId())
                    || !labels.path("org.opencontainers.image.version").asText().equals(manifest.version())
                    || !labels.path("org.opencontainers.image.revision").asText().equals(manifest.commit())
                    || !labels.path("com.game.contract.mmorpg-commit").asText().equals(manifest.contractCommit())
                    || !found.config().path("User").asText().equals(RUN_AS)) {
                throw OpsFailure.failed(image.ref() + " was not built for this release (labels, user or image id differ)");
            }
        }
    }

    /** 镜像标签写的版本与提交要和 jar 里的一致：漏传 {@code -Dgame.build.*}，或 target 里是以前打的 jar，都在这里拦下。 */
    private void requireJar(String module, String version, String commit) {
        Path target = repo.resolve(module).resolve("target");
        Properties build = new Properties();
        try (Stream<Path> files = Files.list(target)) {
            List<Path> jars = files.filter(file -> file.getFileName().toString().matches(module + "-.*\\.jar")).toList();
            if (jars.size() == 1) {
                try (JarFile jar = new JarFile(jars.get(0).toFile())) {
                    if (jar.getEntry("META-INF/build-info.properties") != null) {
                        build.load(jar.getInputStream(jar.getEntry("META-INF/build-info.properties")));
                    }
                }
            }
        } catch (IOException e) {
            throw OpsFailure.unusable("cannot read the jar of " + module + ": " + e + "; run mvnw package first");
        }
        if (!version.equals(build.getProperty("build.release")) || !commit.equals(build.getProperty("build.commit"))) {
            throw OpsFailure.failed(target + " has no jar built for " + version + " from " + commit
                    + "; run mvnw package with -Dgame.build.release, -Dgame.build.commit and -Dgame.build.contract");
        }
    }

    /** 干净检出的提交：有没提交的改动就说不清镜像里是什么。 */
    private String cleanCommit() {
        String changes = exec(QUICK, git("status", "--porcelain=v1", "--untracked-files=all"));
        // assume-unchanged / skip-worktree 的文件，status 看不见它们的改动
        boolean hidden = exec(QUICK, git("ls-files", "-v")).lines().anyMatch(line -> !line.startsWith("H "));
        if (!changes.isBlank() || hidden) {
            throw OpsFailure.failed("the working tree is not clean; a release must come from a fresh checkout" + (hidden ? " (hidden index flags)" : ""));
        }
        return exec(QUICK, git("rev-parse", "HEAD")).strip();
    }

    /** 要发布的服务 = 打可执行 jar 的模块，去掉不常驻的工具。 */
    List<String> services() {
        try (Stream<Path> modules = Files.list(repo)) {
            List<String> services = new ArrayList<>();
            for (Path module : modules.filter(path -> Files.isRegularFile(path.resolve("pom.xml"))).sorted().toList()) {
                String name = module.getFileName().toString();
                if (!Workloads.TOOLS.contains(name) && Files.readString(module.resolve("pom.xml")).contains("<artifactId>spring-boot-maven-plugin</artifactId>")) {
                    services.add(name);
                }
            }
            if (services.isEmpty()) {
                throw OpsFailure.unusable("no service module under " + repo + "; pass the repository checkout with --repo");
            }
            return services;
        } catch (IOException e) {
            throw OpsFailure.unusable("cannot list the modules under " + repo + ": " + e);
        }
    }

    private String contractCommit() {
        String commit = text("contract/SOURCE.properties").lines().filter(line -> line.startsWith("mmorpg.commit="))
                .map(line -> line.substring(line.indexOf('=') + 1).strip()).findFirst().orElse("");
        if (!commit.matches("[0-9a-f]{40}")) {
            throw OpsFailure.failed("contract/SOURCE.properties has no mmorpg.commit");
        }
        return commit;
    }

    private String schema() {
        String last = null;
        Matcher heading = MIGRATION.matcher(text("docs/design/db-migrations.md"));
        while (heading.find()) {
            last = heading.group(1);
        }
        if (last == null) {
            throw OpsFailure.failed("docs/design/db-migrations.md has no \"## M<n>\" section");
        }
        return last;
    }

    private static String ref(String registry, String module, String version, String commit) {
        return registry + "/" + module + ":" + version + "-" + commit.substring(0, 12);
    }

    private String text(String path) {
        try {
            return Files.readString(repo.resolve(path));
        } catch (IOException e) {
            throw OpsFailure.unusable("cannot read " + repo.resolve(path) + ": " + e);
        }
    }

    private static Set<String> names(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(file -> file.getFileName().toString()).collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private static String sha256(Path file) throws IOException {
        try (DigestInputStream in = new DigestInputStream(Files.newInputStream(file), MessageDigest.getInstance("SHA-256"))) {
            in.transferTo(OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(in.getMessageDigest().digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode json(String text) {
        try {
            return Kube.JSON.readTree(text);
        } catch (JsonProcessingException e) {
            throw OpsFailure.failed("docker buildx imagetools did not return JSON");
        }
    }

    private List<String> git(String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString()));
        command.addAll(List.of(args));
        return command;
    }

    private String exec(Duration timeout, List<String> command) {
        CommandRunner.Result result = runner.run(command, null, timeout);
        if (!result.ok()) {
            throw OpsFailure.failed(String.join(" ", command) + " exited with " + result.exitCode() + ": " + result.stderr().strip());
        }
        return result.stdout();
    }
}
