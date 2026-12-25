package com.game.ops;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 把导出的审计兜底日志分批交给 game-data 回灌（{@code POST /admin/audit/replay}）。失败或中断都从头重跑，入过库的行会跳过。
 * 日志怎么导出见 docs/ops/release-and-deploy.md「审计兜底日志回灌」。
 */
final class AuditReplay {

    private static final String PATH = "/admin/audit/replay";
    /** 接口一行一个事务，这么多行几秒做完。不能随手改：文本日志按「这一批的内容 + 行号」认行，换了大小重跑就认不出入过库的行。 */
    static final int BATCH = 200;

    private AuditReplay() {
    }

    /** @param dryRun true = 只让接口解析并报告计数，什么也不写 */
    static void run(AdminApi admin, BufferedReader log, boolean dryRun, PrintStream out) throws IOException {
        Map<String, Long> totals = new TreeMap<>();
        for (List<String> batch = next(log); !batch.isEmpty(); batch = next(log)) {
            long before = totals.getOrDefault("lines", 0L);
            JsonNode stats = AdminApi.ok(admin.upload(PATH + (dryRun ? "?dry_run=true" : ""), String.join("\n", batch) + "\n"),
                    "replaying the lines after line " + before);
            stats.path("problems").forEach(problem -> out.println("after line " + before + ": " + problem.asText()));
            stats.properties().stream().filter(field -> field.getValue().isNumber())
                    .forEach(field -> totals.merge(field.getKey(), field.getValue().asLong(), Long::sum));
            if (stats.path("aborted").asBoolean()) {
                throw OpsFailure.failed("game-data has no valid id lease right now (it needs Redis); run the same command again later, stored lines are skipped");
            }
        }
        if (totals.isEmpty()) {
            throw OpsFailure.unusable("the log has no lines, check the export");
        }
        out.println((dryRun ? "[dry-run] " : "done: ") + totals);
        if (totals.getOrDefault("malformed", 0L) > 0) {
            throw OpsFailure.failed(totals.get("malformed") + " line(s) could not be parsed, they are listed above; all other lines are handled");
        }
    }

    private static List<String> next(BufferedReader log) throws IOException {
        List<String> batch = new ArrayList<>();
        while (batch.size() < BATCH) {
            String line = log.readLine();
            if (line == null) {
                break;
            }
            batch.add(line);
        }
        return batch;
    }
}
