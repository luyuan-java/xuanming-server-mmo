package com.game.robot.scenario;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.game.contract.MessageIdRegistry;
import com.game.proto.EnterSceneS2C;
import com.game.proto.MessageContent;
import com.game.proto.TipInfoMessage;
import com.game.proto.login.EnterGameResponse;
import com.game.robot.RobotOptions;
import com.game.robot.client.Received;
import com.google.protobuf.Message;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** rollback 场景里不连服务端就能钉住的部分：子命令、账号名、用法说明，以及请求编码与判定用的纯函数。 */
class RollbackScenarioTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void 子命令与账号名() throws Exception {
        RobotOptions options = RobotOptions.parse(List.of("rollback", "--run-tag", "x1"),
                Map.of(RobotOptions.PASSWORD_ENV, "p"), 0);
        assertThat(options.scenario()).isEqualTo(RobotOptions.Scenario.ROLLBACK);
        assertThat(RollbackScenario.accountName(options.accountPrefix(), options.runTag())).isEqualTo("robot_java_rbx1");
        assertThat(RobotOptions.usage()).contains("|rollback|", "  rollback  ");
    }

    // ------------------------------------------------------------------ 请求编码

    @Test
    void 回档请求体_按号与按时刻二选一_玩家号是无符号十进制字符串_预演才带dryRun() throws Exception {
        long pid = 0xF000_0000_0000_0001L; // ≥ 2^63：必须按无符号写
        JsonNode byId = JSON.readTree(RollbackScenario.rollbackBody(JSON, pid, "5001", null, "kick", false).toString());
        assertThat(byId.toString()).isEqualTo("{\"scope\":\"players\",\"players\":[\"17293822569102704641\"],"
                + "\"snapshotId\":\"5001\",\"ifOnline\":\"kick\",\"reason\":\"robot 回档演练（kick）\"}");

        JsonNode byTime = JSON.readTree(RollbackScenario.rollbackBody(JSON, 1001, null, 1_791_264_000_123L, "reject", false)
                .toString());
        assertThat(byTime.has("snapshotId")).isFalse();
        assertThat(byTime.get("targetTimeMs").isIntegralNumber()).isTrue();
        assertThat(byTime.get("targetTimeMs").asLong()).isEqualTo(1_791_264_000_123L);
        assertThat(byTime.get("players").get(0).asText()).isEqualTo("1001");
        assertThat(byTime.has("dryRun")).as("执行请求不带 dryRun").isFalse();

        JsonNode dryRun = JSON.readTree(RollbackScenario.rollbackBody(JSON, 1001, null, 5L, "reject", true).toString());
        assertThat(dryRun.get("dryRun").asBoolean()).isTrue();
        assertThat(dryRun.get("reason").asText()).isNotBlank();
        // 同一个请求两次编码逐字相同（同一个 Idempotency-Key 重提要算同参）
        assertThat(RollbackScenario.rollbackBody(JSON, 1001, "5001", null, "reject", false).toString())
                .isEqualTo(RollbackScenario.rollbackBody(JSON, 1001, "5001", null, "reject", false).toString());

        assertThatThrownBy(() -> RollbackScenario.rollbackBody(JSON, 1001, "5001", 5L, "reject", false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RollbackScenario.rollbackBody(JSON, 1001, null, null, "reject", false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 真跑带两个人的批准记录_原请求不变() {
        ObjectNode request = RollbackScenario.rollbackBody(JSON, 1001, "5001", null, "reject", false);
        JsonNode approval = RollbackScenario.approved(request, "42").get("approval");
        assertThat(approval.get("approvalId").asText()).isEqualTo("42");
        assertThat(approval.get("proposer").asText()).as("发起人 = X-Game-Operator").isEqualTo("game-robot");
        assertThat(approval.get("approver").asText()).isNotBlank().isNotEqualTo("game-robot");
        assertThat(approval.get("approvedAtMs").asLong()).isPositive();
        assertThat(request.has("approval")).isFalse();
    }

    @Test
    void 整区回档请求体_只按时刻_不带玩家与ifOnline_预演才带dryRun() throws Exception {
        // 区号按无符号 32 位写
        JsonNode execute = JSON.readTree(RollbackScenario.zoneRollbackBody(JSON, -1, 1_791_264_000_123L, false).toString());
        assertThat(execute.toString()).isEqualTo("{\"scope\":\"zones\",\"zones\":[4294967295],\"targetTimeMs\":1791264000123,"
                + "\"acceptDivergence\":true,\"acceptRecallReversal\":true,\"reason\":\"robot 整区回档演练\"}");
        assertThat(JSON.readTree(RollbackScenario.zoneRollbackBody(JSON, 1, 5L, true).toString()).get("dryRun").asBoolean()).isTrue();
    }

    @Test
    void 回收请求体_缺省是试跑_执行时带上试跑看到的摘要() throws Exception {
        ObjectNode preview = RollbackScenario.recallBody(JSON, -1L, 1_000, 2_000);
        assertThat(preview.toString()).isEqualTo("{\"players\":[\"18446744073709551615\"],\"kind\":\"currency\",\"currencyType\":1,"
                + "\"sinceMs\":1000,\"untilMs\":2000,\"reasons\":[9],\"reason\":\"robot 回收演练\"}");
        ObjectNode execute = RollbackScenario.recallExecution(preview, JSON.readTree("{\"planDigest\":\"ab12\"}"));
        assertThat(execute.get("dryRun").asBoolean(true)).isFalse();
        assertThat(execute.get("planDigest").asText()).isEqualTo("ab12");
        assertThat(preview.has("dryRun")).as("试跑的请求体原样留着，下一次还要用").isFalse();
    }

    // ------------------------------------------------------------------ 运维持有期间进游戏：先受理，收尾之后才收到 79

    private static final int ENTER_GAME = 26;
    private static final int ENTER_SCENE = 79;

    private static void received(List<Received> log, long atMillis, int messageId, long requestId, Message body) {
        log.add(new Received(log.size(), TimeUnit.MILLISECONDS.toNanos(atMillis), MessageContent.newBuilder()
                .setMessageId(messageId).setId(requestId).setSerializedMessage(body.toByteString()).build()));
    }

    private static long delay(List<Received> log) {
        return RollbackScenario.millisFromAcceptedToScene(log, ENTER_GAME, ENTER_SCENE);
    }

    @Test
    void 受理应答到79的间隔_从第一条受理算起_被拒的应答与更早的79不算() {
        EnterGameResponse accepted = EnterGameResponse.newBuilder().setPlayerId(7).build();
        EnterGameResponse rejected = EnterGameResponse.newBuilder()
                .setErrorMessage(TipInfoMessage.newBuilder().setId(2005)).build();
        List<Received> log = new ArrayList<>();
        assertThat(delay(log)).as("一条应答都没有").isEqualTo(-1);
        received(log, 0, ENTER_SCENE, 0, EnterSceneS2C.getDefaultInstance());
        received(log, 100, ENTER_GAME, 2, rejected);
        received(log, 1_100, ENTER_GAME, 3, accepted);
        assertThat(delay(log)).as("受理了、还没进场").isEqualTo(-1);

        received(log, 4_300, ENTER_SCENE, 0, EnterSceneS2C.getDefaultInstance());
        received(log, 9_000, ENTER_SCENE, 0, EnterSceneS2C.getDefaultInstance());
        assertThat(delay(log)).as("后面换图的 79 不算").isEqualTo(3_200);
    }

    @Test
    void 场景用到的消息号在契约注册表里() {
        MessageIdRegistry registry = MessageIdRegistry.loadFromClasspath();
        assertThat(registry.requireId("ClientPlayerLogin", "EnterGame")).isEqualTo(ENTER_GAME);
        assertThat(registry.requireId("SceneSceneClientPlayer", "NotifyEnterScene")).isEqualTo(ENTER_SCENE);
        assertThat(registry.requireId("ClientPlayerLogin", "LeaveGame")).isPositive();
        assertThat(registry.requireId("SceneCurrencyClientPlayer", "GmAddCurrency")).isPositive();
        for (String method : List.of("CreateGuild", "GetPlayerGuild", "GetGuildDonateOptions", "DonateToGuild", "DisbandGuild")) {
            assertThat(registry.requireId("GuildService", method)).as(method).isPositive();
        }
    }

    // ------------------------------------------------------------------ 差异接口：有没有资产差异

    /** game-data SnapshotDiffService 应答的形状（只留场景要看的几段）。 */
    private static JsonNode diff(String balances, String byConfig, String onlyInSnapshot, String onlyInCurrent,
                                 String stackChanged, String petsChanged) throws Exception {
        return JSON.readTree("{\"current\":{\"ownerReleased\":true},"
                + "\"currency\":{\"balances\":" + balances + ",\"blockedTypes\":{\"snapshot\":[],\"current\":[],\"changed\":false}},"
                + "\"items\":{\"byConfig\":" + byConfig + ",\"onlyInSnapshot\":" + onlyInSnapshot + ",\"onlyInCurrent\":"
                + onlyInCurrent + ",\"stackChanged\":" + stackChanged + ",\"evidenceTruncated\":false},"
                + "\"pets\":{\"onlyInSnapshot\":[],\"onlyInCurrent\":[],\"changed\":" + petsChanged + "}}");
    }

    private static final String SAME_BALANCES = "[{\"currencyType\":0,\"snapshot\":\"0\",\"current\":\"0\",\"delta\":\"0\"},"
            + "{\"currencyType\":1,\"snapshot\":\"1300\",\"current\":\"1300\",\"delta\":\"0\"}]";

    @Test
    void 差异应答_余额物品宝宝都一样_没有资产差异() throws Exception {
        assertThat(RollbackScenario.assetDifferences(diff(SAME_BALANCES, "[]", "[]", "[]", "[]", "[]"))).isEmpty();
        // 一个币种都没有（新号）也是无差异
        assertThat(RollbackScenario.assetDifferences(diff("[]", "[]", "[]", "[]", "[]", "[]"))).isEmpty();
    }

    @Test
    void 差异应答_余额或物品或宝宝有变_逐条列出() throws Exception {
        String changedBalances = "[{\"currencyType\":0,\"snapshot\":\"0\",\"current\":\"0\",\"delta\":\"0\"},"
                + "{\"currencyType\":1,\"snapshot\":\"1000\",\"current\":\"1300\",\"delta\":\"300\","
                + "\"transferAfterSnapshot\":false,\"transferTxIds\":[],\"restorable\":true}]";
        assertThat(RollbackScenario.assetDifferences(diff(changedBalances, "[]", "[]", "[]", "[]", "[]")))
                .containsExactly("货币 1：快照 1000 → 现在 1300");
        // 负的差值、超过 int64 的差值（服务端给的是十进制字符串）都算有差异
        assertThat(RollbackScenario.assetDifferences(diff("[{\"currencyType\":1,\"snapshot\":\"5\",\"current\":\"0\","
                + "\"delta\":\"-5\"}]", "[]", "[]", "[]", "[]", "[]"))).hasSize(1);

        List<String> items = RollbackScenario.assetDifferences(diff(SAME_BALANCES,
                "[{\"configId\":100,\"snapshot\":5,\"current\":7,\"delta\":2}]", "[]",
                "[{\"itemUuid\":\"2\",\"configId\":200,\"stack\":1}]", "[{\"itemUuid\":\"1\",\"delta\":2}]", "[]"));
        assertThat(items).hasSize(3);
        assertThat(items.get(0)).startsWith("物品 byConfig：");
        assertThat(items.get(1)).startsWith("物品 onlyInCurrent：");
        assertThat(items.get(2)).startsWith("物品 stackChanged：");

        assertThat(RollbackScenario.assetDifferences(diff(SAME_BALANCES, "[]", "[]", "[]", "[]", "[{\"petId\":\"9001\"}]")))
                .singleElement().asString().startsWith("宝宝 changed：");
    }

    @Test
    void 差异应答缺了要看的段_不当成无差异() throws Exception {
        assertThat(RollbackScenario.assetDifferences(JSON.readTree("{}"))).singleElement().asString().contains("缺");
        assertThat(RollbackScenario.assetDifferences(JSON.readTree("{\"code\":\"snapshot_not_found\",\"message\":\"x\"}")))
                .isNotEmpty();
        // 物品段里少了一个列表（服务端改了字段名）
        JsonNode missingList = JSON.readTree("{\"currency\":{\"balances\":[]},\"items\":{\"byConfig\":[],\"onlyInSnapshot\":[],"
                + "\"onlyInCurrent\":[]},\"pets\":{\"onlyInSnapshot\":[],\"onlyInCurrent\":[],\"changed\":[]}}");
        assertThat(RollbackScenario.assetDifferences(missingList)).containsExactly("差异应答缺 items.stackChanged");
    }

    // ------------------------------------------------------------------ 等 LOGOUT 快照落库

    @Test
    void 快照列表里挑这次离场拍的那份_内容时刻不早于离场时刻的最新一份_没有为空() throws Exception {
        JsonNode list = JSON.readTree("[{\"snapshotId\":\"900\",\"timeMs\":5000,\"causeName\":\"LOGOUT\"},"
                + "{\"snapshotId\":\"800\",\"timeMs\":3000,\"causeName\":\"LOGOUT\"},"
                + "{\"snapshotId\":\"700\",\"timeMs\":1000,\"causeName\":\"LOGOUT\"}]");
        // 上一次离场的快照（3000）早于这次离场时刻 4000：不能拿它当这次的
        assertThat(RollbackScenario.newestAtOrAfter(list, 4000)).map(s -> s.get("snapshotId").asText()).contains("900");
        assertThat(RollbackScenario.newestAtOrAfter(list, 5000)).map(s -> s.get("snapshotId").asText()).contains("900");
        assertThat(RollbackScenario.newestAtOrAfter(list, 5001)).isEmpty();
        assertThat(RollbackScenario.newestAtOrAfter(JSON.readTree("[]"), 0)).isEmpty();
        // 不依赖列表的顺序；同毫秒取号大的（号按无符号比）
        JsonNode sameMs = JSON.readTree("[{\"snapshotId\":\"5\",\"timeMs\":7000},{\"snapshotId\":\"18446744073709551615\","
                + "\"timeMs\":7000},{\"snapshotId\":\"9\",\"timeMs\":6000}]");
        assertThat(RollbackScenario.newestAtOrAfter(sameMs, 0)).map(s -> s.get("snapshotId").asText())
                .contains("18446744073709551615");
    }
}
