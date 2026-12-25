package com.game.ops;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 一个 helm release。
 *
 * @param values values 文件，后面的盖前面的
 */
record HelmRelease(String name, String chart, List<String> values) {

    static HelmRelease platform(Path repo, List<String> values) {
        return new HelmRelease(Workloads.PLATFORM_RELEASE, charts(repo).resolve(Workloads.PLATFORM_RELEASE).toString(), List.copyOf(values));
    }

    static HelmRelease canary(Path repo, List<String> values) {
        return new HelmRelease(Workloads.CANARY_RELEASE, charts(repo).resolve(Workloads.CANARY_RELEASE).toString(), List.copyOf(values));
    }

    static HelmRelease zone(Path repo, List<String> values, long zone) {
        List<String> files = new ArrayList<>(values);
        files.add(zoneFiles(repo).resolve("zone-" + zone + ".yaml").toString());
        return new HelmRelease(Workloads.ZONE_RELEASE + zone, charts(repo).resolve(Workloads.ZONE_CHART).toString(), List.copyOf(files));
    }

    /** 每个区一个 {@code zone-<id>.yaml}。 */
    static Path zoneFiles(Path repo) {
        return charts(repo).resolve("zones");
    }

    private static Path charts(Path repo) {
        return repo.resolve("deploy/helm");
    }
}
