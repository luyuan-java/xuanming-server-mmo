package com.game.scene.season;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.battle.engine.BattleConstants;
import com.game.player.store.state.PlayerSeasonState;
import com.game.player.store.state.PlayerState;
import com.game.proto.DeleteBattleBuildBookmarkRequest;
import com.game.proto.DeleteBattleBuildBookmarkResponse;
import com.game.proto.EquipWuxingFormationRequest;
import com.game.proto.EquipWuxingFormationResponse;
import com.game.proto.GetSeasonStateRequest;
import com.game.proto.GetSeasonStateResponse;
import com.game.proto.MessageContent;
import com.game.proto.PrepareBattleRequest;
import com.game.proto.PrepareBattleResponse;
import com.game.proto.SaveBattleBuildBookmarkRequest;
import com.game.proto.SaveBattleBuildBookmarkResponse;
import com.game.proto.SavedBattleBuildBookmarkView;
import com.game.scene.battle.BattleFixture;
import com.game.scene.player.PlayerSeason;
import com.game.scene.testing.Contracts;
import com.game.scene.world.PlayerData;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.Vec3;
import com.game.table.CommonErrorTip;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** 五行阵法（515）与战报配装收藏夹（520、521）端到端单测；五行幻境见 {@link WuxingRealmSceneTest}。 */
class WuxingExpansionSceneTest {

    private static final String SERVICE = "SceneSeasonClientPlayer";

    private static ScenePlayer enterPlayer(BattleFixture f, int sessionId, long playerId, String name) {
        f.repo.put(new PlayerData(playerId, 1, 3, 1, "look-" + playerId, 30, f.scene1.configId(),
                new Vec3(5, 5, 0), PlayerState.getDefaultInstance(), name));
        ScenePlayer p = f.reenter(sessionId, playerId, 1, f.scene1);
        f.drain();
        f.sink.clear();
        f.locks.clearCalls();
        return p;
    }

    private static MessageContent lastReply(BattleFixture f, ScenePlayer p, String method, long reqId) {
        int msgId = Contracts.REGISTRY.requireId(SERVICE, method);
        return f.pushes(p, msgId).stream().filter(m -> m.getId() == reqId).findFirst().orElseThrow();
    }

    private static PrepareBattleResponse prepareSync(BattleFixture f, PrepareBattleRequest req) {
        CompletableFuture<PrepareBattleResponse> fut = f.battle.prepare(req);
        f.drain();
        return BattleFixture.done(fut);
    }

    @Test
    void 切换五行阵法515_校验边界_存档往返与备战快照注入() throws Exception {
        BattleFixture f = new BattleFixture();
        ScenePlayer player = enterPlayer(f, 11, 1001L, "阵法修士");

        // 非法阵法 ID 拒绝
        long badId = f.request(player, SERVICE, "EquipWuxingFormation",
                EquipWuxingFormationRequest.newBuilder().setFormationId(6).build());
        EquipWuxingFormationResponse badResp = EquipWuxingFormationResponse.parseFrom(
                lastReply(f, player, "EquipWuxingFormation", badId).getSerializedMessage());
        assertThat(badResp.getErrorMessage().getId())
                .isEqualTo(CommonErrorTip.common_error.kInvalidParameter_VALUE);

        // 免费切换至 3 号风扬阵
        long okId = f.request(player, SERVICE, "EquipWuxingFormation",
                EquipWuxingFormationRequest.newBuilder().setFormationId(3).build());
        EquipWuxingFormationResponse okResp = EquipWuxingFormationResponse.parseFrom(
                lastReply(f, player, "EquipWuxingFormation", okId).getSerializedMessage());
        assertThat(okResp.getErrorMessage().getId()).isZero();
        assertThat(okResp.getEquippedFormationId()).isEqualTo(3);
        assertThat(okResp.getState().getEquippedFormationId()).isEqualTo(3);

        // 存档序列化/恢复往返保持阵法 ID
        PlayerSeasonState saved = player.season().toState();
        assertThat(PlayerSeason.restore(saved).equippedFormationId()).isEqualTo(3);

        // 备战快照权威注入 formation_id = 3
        long nowMs = f.clock.epochMillis();
        PrepareBattleResponse prep = prepareSync(f, PrepareBattleRequest.newBuilder()
                .setPlayerId(player.playerId())
                .setBattleId(7001L)
                .setBattleNodeId(1)
                .setDeadlineMs(nowMs + 120_000L)
                .setPrepareDeadlineMs(nowMs + 30_000L)
                .setBattleConfigId(101)
                .setMatchMode(BattleConstants.MATCH_MODE_PVE_SOLO)
                .build());
        assertThat(prep.hasErrorMessage()).isFalse();
        assertThat(prep.getSnapshot().getFormationId()).isEqualTo(3);
    }

    @Test
    void 战报配装收藏夹520和521_上限12条_文本48字节截断_非法符印过滤与删除校验() throws Exception {
        BattleFixture f = new BattleFixture();
        ScenePlayer player = enterPlayer(f, 31, 3001L, "配装收藏家");

        // 保存 12 条（第 1 条带超长标题、15 技能与含非法符印的列表）
        String longTitle = "青云剑诀无极阵法流派超长自定义标题测试文本一二三四五六七八九十";
        SavedBattleBuildBookmarkView.Builder firstBm = SavedBattleBuildBookmarkView.newBuilder()
                .setTitle(longTitle)
                .setFormationId(5)
                .setSeasonSealId(101)
                .setPinReplay(true)
                .addAllWuxingSigilIds(java.util.List.of(101, 999, 501, 601, 999, 999, 999, 999, 999, 999, 201));
        for (int i = 1; i <= 15; i++) {
            firstBm.addSkillTableIds(100 + i);
        }
        long save1 = f.request(player, SERVICE, "SaveBattleBuildBookmark",
                SaveBattleBuildBookmarkRequest.newBuilder().setBookmark(firstBm).build());
        SaveBattleBuildBookmarkResponse r1 = SaveBattleBuildBookmarkResponse.parseFrom(
                lastReply(f, player, "SaveBattleBuildBookmark", save1).getSerializedMessage());
        assertThat(r1.getErrorMessage().getId()).isZero();
        assertThat(r1.getSaved().getBookmarkId()).isEqualTo(1L);
        assertThat(r1.getSaved().getTitle().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(48);
        assertThat(r1.getSaved().getSkillTableIdsList()).hasSize(12);
        assertThat(r1.getSaved().getWuxingSigilIdsList()).as("新旧两版奇策都收，只看前 10 个").containsExactly(101, 501, 601);
        assertThat(r1.getSaved().getPinReplay()).as("没有来源战斗就没有回放可置顶").isFalse();

        // 标题和方案名同一份校验：底线词、尖括号、冒充系统文字都拒，不落库
        for (String badTitle : java.util.List.of("官方推荐", "<b>加粗</b>", "@@i18n:202001")) {
            long badReq = f.request(player, SERVICE, "SaveBattleBuildBookmark",
                    SaveBattleBuildBookmarkRequest.newBuilder()
                            .setBookmark(SavedBattleBuildBookmarkView.newBuilder().setTitle(badTitle).setFormationId(1))
                            .build());
            SaveBattleBuildBookmarkResponse bad = SaveBattleBuildBookmarkResponse.parseFrom(
                    lastReply(f, player, "SaveBattleBuildBookmark", badReq).getSerializedMessage());
            assertThat(bad.getErrorMessage().getId()).as(badTitle)
                    .isEqualTo(CommonErrorTip.common_error.kInvalidParameter_VALUE);
            assertThat(bad.getAllBookmarksList()).as(badTitle).hasSize(1);
        }

        // 写满 12 条后第 13 条拒绝
        for (int i = 2; i <= 12; i++) {
            long rid = f.request(player, SERVICE, "SaveBattleBuildBookmark",
                    SaveBattleBuildBookmarkRequest.newBuilder()
                            .setBookmark(SavedBattleBuildBookmarkView.newBuilder().setTitle("方案" + i).setFormationId(1))
                            .build());
            SaveBattleBuildBookmarkResponse resp = SaveBattleBuildBookmarkResponse.parseFrom(
                    lastReply(f, player, "SaveBattleBuildBookmark", rid).getSerializedMessage());
            assertThat(resp.getErrorMessage().getId()).isZero();
        }
        long overReq = f.request(player, SERVICE, "SaveBattleBuildBookmark",
                SaveBattleBuildBookmarkRequest.newBuilder()
                        .setBookmark(SavedBattleBuildBookmarkView.newBuilder().setTitle("第13条").setFormationId(1))
                        .build());
        SaveBattleBuildBookmarkResponse overResp = SaveBattleBuildBookmarkResponse.parseFrom(
                lastReply(f, player, "SaveBattleBuildBookmark", overReq).getSerializedMessage());
        assertThat(overResp.getErrorMessage().getId())
                .isEqualTo(CommonErrorTip.common_error.kInvalidParameter_VALUE);
        assertThat(overResp.getAllBookmarksList()).hasSize(12);

        // GetSeasonState 无论是否在赛季窗口内都带出 saved_builds
        long stateReq = f.request(player, SERVICE, "GetSeasonState", GetSeasonStateRequest.getDefaultInstance());
        GetSeasonStateResponse stateResp = GetSeasonStateResponse.parseFrom(
                lastReply(f, player, "GetSeasonState", stateReq).getSerializedMessage());
        assertThat(stateResp.getState().getSavedBuildsList()).hasSize(12);

        // 删除第 1 条成功，再删不存在的 ID 拒绝
        long delOk = f.request(player, SERVICE, "DeleteBattleBuildBookmark",
                DeleteBattleBuildBookmarkRequest.newBuilder().setBookmarkId(1L).build());
        DeleteBattleBuildBookmarkResponse delOkResp = DeleteBattleBuildBookmarkResponse.parseFrom(
                lastReply(f, player, "DeleteBattleBuildBookmark", delOk).getSerializedMessage());
        assertThat(delOkResp.getErrorMessage().getId()).isZero();
        assertThat(delOkResp.getAllBookmarksList()).hasSize(11);

        long delMiss = f.request(player, SERVICE, "DeleteBattleBuildBookmark",
                DeleteBattleBuildBookmarkRequest.newBuilder().setBookmarkId(9999L).build());
        DeleteBattleBuildBookmarkResponse delMissResp = DeleteBattleBuildBookmarkResponse.parseFrom(
                lastReply(f, player, "DeleteBattleBuildBookmark", delMiss).getSerializedMessage());
        assertThat(delMissResp.getErrorMessage().getId())
                .isEqualTo(CommonErrorTip.common_error.kInvalidParameter_VALUE);
    }
}
