package com.game.ops;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 版本号与 CHANGELOG 段落的规则，全仓只在这里定义（同 mmorpg {@code tools/scripts/lib/release_common.ps1}）。 */
final class ReleaseRules {

    private static final Pattern VERSION = Pattern.compile(
            "v(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)(-[0-9A-Za-z-]+(\\.[0-9A-Za-z-]+)*)?");
    /** 镜像 tag 上限 128，给后面拼的 {@code -<sha12>} 留 13 个字符。 */
    private static final int MAX_LENGTH = 115;

    private ReleaseRules() {
    }

    static void requireVersion(String version) {
        if (version.length() > MAX_LENGTH || !VERSION.matcher(version).matches()) {
            throw OpsFailure.unusable("version must look like v1.2.3 or v1.2.3-rc.1, got " + version);
        }
    }

    /** CHANGELOG 里这个版本的那一段（{@code ## [1.2.3]}，后面可以跟 {@code  - 日期}）：恰好一段，而且有正文。 */
    static String notes(String changelog, String version) {
        requireVersion(version);
        String heading = "## [" + version.substring(1) + "]";
        List<String> body = new ArrayList<>();
        int sections = 0;
        boolean selected = false;
        for (String line : changelog.lines().toList()) {
            if (line.startsWith("## ")) {
                selected = line.equals(heading) || line.startsWith(heading + " - ");
                sections += selected ? 1 : 0;
            } else if (selected) {
                body.add(line);
            }
        }
        if (sections != 1) {
            throw OpsFailure.failed("CHANGELOG.md must have exactly one section \"" + heading + "\", found " + sections);
        }
        // 只有小标题或链接定义不算有内容
        if (body.stream().allMatch(line -> line.isBlank() || line.startsWith("#") || line.matches("\\s*\\[[^]]+]:.*"))) {
            throw OpsFailure.failed("the CHANGELOG.md section \"" + heading + "\" is empty");
        }
        return String.join("\n", body).strip() + "\n";
    }
}
