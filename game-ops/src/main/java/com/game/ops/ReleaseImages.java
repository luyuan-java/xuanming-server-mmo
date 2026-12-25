package com.game.ops;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 推送之后记下的镜像清单 {@code digests-vX.Y.Z.json}。文件本身就是一份 helm values（版本与提交放在 {@code global} 下），
 * 部署时排在最后盖住别处写的镜像。
 *
 * @param images 模块 → {@code 仓库@sha256:…}
 */
record ReleaseImages(Path file, String version, String commit, Map<String, String> images) {

    private static final Pattern PINNED = Pattern.compile("[a-z0-9][a-z0-9./:_-]*@sha256:[0-9a-f]{64}");

    static ReleaseImages read(Path file) {
        JsonNode json;
        try {
            json = Kube.JSON.readTree(Files.readString(file));
        } catch (JsonProcessingException e) {
            throw OpsFailure.unusable(file + " is not valid JSON");
        } catch (IOException e) {
            throw OpsFailure.unusable("cannot read " + file + ": " + e);
        }
        Map<String, String> images = new TreeMap<>();
        json.path("images").properties().forEach(entry -> images.put(entry.getKey(), entry.getValue().asText()));
        if (images.isEmpty() || !images.values().stream().allMatch(image -> PINNED.matcher(image).matches())) {
            throw OpsFailure.unusable(file + " is not a list of released images (images.<module> = <repository>@sha256:<digest>)");
        }
        JsonNode release = json.path("global");
        return new ReleaseImages(file, release.path("releaseVersion").asText(), release.path("releaseCommit").asText(), images);
    }

    void write() {
        ObjectNode json = Kube.JSON.createObjectNode();
        json.putObject("global").put("releaseVersion", version).put("releaseCommit", commit);
        ObjectNode list = json.putObject("images");
        new TreeMap<>(images).forEach(list::put);
        try {
            Files.writeString(file, json.toPrettyString() + "\n");
        } catch (IOException e) {
            throw OpsFailure.unusable("cannot write " + file + ": " + e);
        }
    }
}
