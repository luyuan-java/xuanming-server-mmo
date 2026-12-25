package com.game.data.tools;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 命令行参数：写错的命令不连库就拒绝，也不把可能是口令的内容打出来。合服本身见 {@code ZoneMergeStoreTest}。 */
class MergeZoneTest {

    @Test
    void 参数不对时不连库直接拒绝() {
        for (List<String> args : List.of(List.<String>of(), List.of("apply"), List.of("merge"), List.of("merge", "--source", "1"),
                List.of("merge", "--source", "1", "--target", "x"), List.of("merge", "--source", "1", "--source", "2", "--target", "3"),
                List.of("merge", "--source", "1", "--target"), List.of("merge", "--source", "1", "--target", "2", "--dry-run", "--dry-run"),
                List.of("audit", "--source", "1"), List.of("audit", "--dry-run"), List.of("merge", "--source", "1", "--target", "2"))) {
            var err = new ByteArrayOutputStream();
            assertThat(run(args, Map.of(), err)).as("%s", args).isEqualTo(MergeZone.REFUSED);
            assertThat(err.toString(StandardCharsets.UTF_8)).startsWith("ERROR: ");
        }
    }

    @Test
    void 口令写进连接串或写错位置都拒绝且不回显() {
        var err = new ByteArrayOutputStream();
        assertThat(run(List.of("audit"), Map.of("GAME_ZONE_MERGE_JDBC", "jdbc:mysql://127.0.0.1:1/game?password=hunter2"), err))
                .isEqualTo(MergeZone.REFUSED);
        assertThat(run(List.of("audit", "hunter2"), Map.of(), err)).isEqualTo(MergeZone.REFUSED);
        assertThat(err.toString(StandardCharsets.UTF_8)).doesNotContain("hunter2");
    }

    private static int run(List<String> args, Map<String, String> env, ByteArrayOutputStream err) {
        return MergeZone.run(args.toArray(String[]::new), env, System.out, new PrintStream(err, true, StandardCharsets.UTF_8));
    }
}
