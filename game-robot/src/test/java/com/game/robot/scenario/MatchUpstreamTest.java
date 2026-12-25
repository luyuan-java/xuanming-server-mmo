package com.game.robot.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.robot.client.MatchAdminClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * 匹配场景里随服务端走的取值，与服务端源码 / 配置 / 规格里的真值对上（做法同 {@link UpstreamConstantsTest}：读兄弟模块的文件文本）。
 * robot 是纯客户端、不依赖 game-match，时限、缺省的组队人数表、管理口路径只能各写一份；服务端改了而 robot 没跟上时，
 * 切片上才会红。单独构建 game-robot（旁边没有那些文件）时跳过；文件在而内容找不到（改名 / 换了写法）则失败，提醒同步本测试。
 */
class MatchUpstreamTest {

    private static final String MATCH_YAML = "game-match/src/main/resources/application.yaml";
    private static final String PLAY_MODE_CATALOG = "game-match/src/main/java/com/game/match/ranked/PlayModeCatalog.java";
    private static final String MATCH_BUDGETS = "game-api/src/main/java/com/game/api/match/MatchBudgets.java";
    private static final String MATCH_SPEC = "docs/porting/match-spec.md";
    private static final String RATING_CONTROLLER = "game-match/src/main/java/com/game/match/admin/DevRatingController.java";
    private static final String ACTIVITY_CONTROLLER = "game-match/src/main/java/com/game/match/admin/DevActivityBattleController.java";

    /** 仓库里的文件（surefire 的工作目录是 game-robot，从仓库根目录跑时是根目录）；找不到就跳过这条用例。 */
    private static String file(String path) throws IOException {
        Path file = Path.of("..", path);
        if (!Files.isRegularFile(file)) {
            file = Path.of(path);
        }
        Assumptions.assumeTrue(Files.isRegularFile(file), "找不到 " + path + "（单独构建 game-robot，或这个文件所在的工作包还没合入）");
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    @Test
    void 观战码的常量名_与game_match的MatchTips用的是同一组导表枚举() throws Exception {
        String tips = file("game-match/src/main/java/com/game/match/support/MatchTips.java");
        // robot 与 game-match 各自从导表生成的枚举取值；这里只钉「取的是同一个枚举常量」，数值由 SpectateStepsTest 钉
        for (String constant : List.of("kMatchSpectateWhileQueued_VALUE", "kMatchSpectateWhileInBattle_VALUE", "kMatchAlreadyWatching_VALUE",
                "kMatchNoWatchableBattle_VALUE", "kMatchBattleNotWatchable_VALUE", "kMatchSpectateOffline_VALUE", "kMatchSpectateFull_VALUE")) {
            assertThat(tips).as("MatchTips 用到 %s", constant).contains("MatchErrorTip.match_error." + constant);
        }
    }

    @Test
    void 列表的条数收口与过期分界_ready票据的TTL_与game_match一致() throws Exception {
        String budgets = file(MATCH_BUDGETS);
        assertThat(SpectateSteps.LIST_DEFAULT).isEqualTo((int) UpstreamConstantsTest.number(budgets, "WATCHABLE_LIST_DEFAULT"));
        assertThat(SpectateSteps.LIST_MAX).isEqualTo((int) UpstreamConstantsTest.number(budgets, "WATCHABLE_LIST_MAX"));
        // 过期分界 = 落点记录的 TTL（单局时长上限 + 180 s）：这两个常量在 MatchBudgets 里是用别的常量算出来的，按写法钉
        assertThat(budgets).contains("PLACEMENT_TTL_SECONDS = MAX_BATTLE_SECONDS + 120 + 60;", "SPECTATE_STALE_MS = PLACEMENT_TTL_SECONDS * 1_000L;");
        assertThat(SpectateSteps.STALE_MS).isEqualTo((UpstreamConstantsTest.number(budgets, "MAX_BATTLE_SECONDS") + 180) * 1000);

        Matcher ready = Pattern.compile("(?m)^\\s*ready-ticket-ttl:\\s*(\\d+)s\\b").matcher(file(MATCH_YAML));
        assertThat(ready.find()).as("application.yaml 里有 ready-ticket-ttl: Ns").isTrue();
        // S12 等上一局的 ready 票据过期：窗口 = 这个 TTL + 2 s
        assertThat(BattleSmokeChecks.READY_TICKET_TTL_MS).isEqualTo(Long.parseLong(ready.group(1)) * 1000);
        assertThat(SpectateSteps.Timing.STANDARD.readyResidue().toMillis()).isGreaterThan(BattleSmokeChecks.READY_TICKET_TTL_MS);
    }

    @Test
    void 回合超时的时长_与战斗引擎的常量一致() throws Exception {
        // 屏障期的战斗 X 不开自动，按回合超时一回合一回合地走：预算（Timing.liveBudget）与「X 提前结束」的提示都按它算
        String constants = file("game-battle-engine/src/main/java/com/game/battle/engine/BattleConstants.java");
        assertThat(SpectateSteps.ROUND_TIMEOUT_MS).isEqualTo(UpstreamConstantsTest.number(constants, "ACTION_TIMEOUT_MS"));
        assertThat(BattleOrder.ROUND_END_MS).isEqualTo(UpstreamConstantsTest.number(constants, "ROUND_END_MS"));
    }

    @Test
    void 观战指标的名字与标签值_与game_match的MatchMetrics一致() throws Exception {
        String metrics = file("game-match/src/main/java/com/game/match/metrics/MatchMetrics.java");
        // 场景的 S13 / Z10 按 Prometheus 名（点换下划线、计数器加 _total）与小写的枚举名取值
        assertThat(metrics).contains("WATCH_BATTLE = \"game.match.watch.battle\"", "SPECTATE_EVICTIONS = \"game.match.spectate.evictions\"",
                "GATHER_ZONE_MIX = \"game.match.gather.zone.mix\"");
        assertThat(metrics).as("163 出口的枚举里有 ok / queued / in_battle / not_found").containsPattern(
                "enum WatchOutcome \\{[^}]*\\bOK\\b[^}]*\\bQUEUED\\b[^}]*\\bIN_BATTLE\\b[^}]*\\bNOT_FOUND\\b[^}]*}");
        assertThat(metrics).containsPattern("enum EvictReason \\{[^}]*\\bENTER_GATHER\\b[^}]*}").containsPattern("enum EvictResult \\{[^}]*\\bREMOVED\\b[^}]*}")
                .containsPattern("enum ZoneMix \\{[^}]*\\bCROSS\\b[^}]*}");
    }

    @Test
    void 回合上限_切磋有效期_开放的玩法_与game_match一致() throws Exception {
        String yaml = file(MATCH_YAML);

        // 第 8 步的评分判据「打满按平局」按它算：1 号模板 1800 秒，每 6 秒一回合正好是缺省上限
        assertThat((long) BattleSmokeChecks.RATING_DRAW_ROUND_CAP).isEqualTo(UpstreamConstantsTest.number(file(PLAY_MODE_CATALOG), "DEFAULT_ROUND_LIMIT"));

        Matcher ttl = Pattern.compile("(?m)^\\s*challenge-ttl:\\s*(\\d+)s\\b").matcher(yaml);
        assertThat(ttl.find()).as("application.yaml 里有 challenge-ttl: Ns").isTrue();
        assertThat(BattleSmokeChecks.CHALLENGE_TTL_MS).isEqualTo(Long.parseLong(ttl.group(1)) * 1000);

        // 场景里用到的入口都得在玩法表里开放；battle-smoke / team 拿没开放的副本核对 16003 / 4027
        Path tables = Path.of("..", "config-data", "tables");
        Map<List<Integer>, Integer> open = new LinkedHashMap<>();
        for (var row : com.game.table.ConfigTables.load(Files.isDirectory(tables) ? tables : Path.of("config-data", "tables")).playMode().all()) {
            if (row.getEnabled()) {
                open.put(List.of(row.getMatchMode(), row.getBattleConfigId()), row.getTeamSizeMax());
            }
        }
        assertThat(open).containsKeys(List.of(3, BattleSmokeScenario.QUEUE_CONFIG), List.of(1, BattleSmokeScenario.QUEUE_CONFIG),
                        List.of(4, BattleSmokeScenario.PVE_CONFIG), List.of(6, BattleSmokeScenario.PVP_CONFIG),
                        List.of(5, TeamMatchSteps.BATTLE_CONFIG_ID), List.of(5, MatchActivityScenario.BATTLE_CONFIG))
                .doesNotContainKeys(List.of(5, TeamMatchSteps.BATTLE_CONFIG_NOT_OPEN), List.of(5, BattleSmokeScenario.TEAM_CONFIG_NOT_OPEN));
        assertThat(open.get(List.of(5, TeamMatchSteps.BATTLE_CONFIG_ID))).as("两个人的队伍放得下").isGreaterThanOrEqualTo(2);
    }

    @Test
    void 一局的最长时长_与MatchBudgets一致() throws Exception {
        long seconds = UpstreamConstantsTest.number(file(MATCH_BUDGETS), "BATTLE_MAX_DURATION_SECONDS");
        // 第 4 步核对 177 的 expire_at_ms ≈ 发起时刻 + 这么久
        assertThat(BattleSmokeChecks.BATTLE_DURATION_MS).isEqualTo(seconds * 1000);
        assertThat(MatchSupport.BATTLE_END_TIMEOUT.toSeconds()).as("等终局的预算不必超过一局的最长时长").isLessThanOrEqualTo(seconds);
    }

    @Test
    void 管理口的两条路径_与game_match的控制器一致() throws Exception {
        // 这两个控制器分属评分与点名开局两个工作包；它们合入之前这条用例跳过
        assertThat(MatchAdminClient.ACTIVITY_BATTLE_PATH).isEqualTo("/admin/match/dev/activity-battle");
        assertThat(MatchAdminClient.RATING_PATH).isEqualTo("/admin/match/dev/rating/");
        assertThat(file(ACTIVITY_CONTROLLER)).contains("\"" + MatchAdminClient.ACTIVITY_BATTLE_PATH + "\"");
        assertThat(file(RATING_CONTROLLER)).contains("\"" + MatchAdminClient.RATING_PATH.substring(0, MatchAdminClient.RATING_PATH.length() - 1));
    }
}
