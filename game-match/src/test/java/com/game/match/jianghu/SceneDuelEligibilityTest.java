package com.game.match.jianghu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.api.SceneBattleService;
import com.game.api.proto.SceneBattleCall;
import com.game.api.proto.SceneBattleReply;
import com.game.api.proto.SceneBattleStatus;
import com.game.discovery.location.SceneAssetLocator;
import com.game.match.gather.ScenePreparer;
import com.game.match.jianghu.JianghuDuelService.EligibilityCheck;
import com.game.match.testing.FakeNodeCalls;
import com.game.match.testing.FakePlayerStatus;
import com.game.match.testing.FakeSceneNodes;
import com.game.proto.CheckJianghuDuelEligibilityRequest;
import com.game.proto.CheckJianghuDuelEligibilityResponse;
import com.game.proto.JianghuDuelPrepareFee;
import com.game.proto.JianghuPlayerEligibilityEntry;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** 下战书前的场景核对：同一个场景合成一次问，只有付费人所在的那次带资费；不在线、免战与答不出来分得开。 */
class SceneDuelEligibilityTest {

    private static final JianghuDuelPrepareFee SILVER = JianghuDuelPrepareFee.newBuilder().setWritTier(1).setItemConfigId(3415).setSilverCost(500).build();

    private final FakePlayerStatus players = new FakePlayerStatus();
    private final FakeSceneNodes nodes = new FakeSceneNodes();
    private final FakeNodeCalls<SceneBattleService> calls = new FakeNodeCalls<>();
    private final ScenePreparer scenes = new ScenePreparer(new SceneAssetLocator(players::holderAsync, nodes, null), calls);
    private final List<CheckJianghuDuelEligibilityRequest> asked = new ArrayList<>();

    /** 只会答资格预检的场景：{@code refusing} 开了闭关免战，付费人付得起。 */
    private void scene(int zoneId, int nodeId, int port, long refusing) {
        nodes.add(zoneId, nodeId, "scene-" + port, port);
        calls.register(nodes.targetOf(zoneId, nodeId), (SceneBattleService) Proxy.newProxyInstance(SceneBattleService.class.getClassLoader(),
                new Class<?>[] {SceneBattleService.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("checkJianghuDuelEligibility")) {
                        throw new UnsupportedOperationException(method.getName());
                    }
                    var request = CheckJianghuDuelEligibilityRequest.parseFrom(((SceneBattleCall) args[0]).getBody());
                    asked.add(request);
                    var reply = CheckJianghuDuelEligibilityResponse.newBuilder().setPayerHasSufficientFee(request.getPayerPlayerId() != 0L);
                    request.getPlayerIdsList().forEach(id -> reply.addPlayers(JianghuPlayerEligibilityEntry.newBuilder()
                            .setPlayerId(id).setOnlineOnNode(true).setDuelRefuseStrangers(id == refusing)));
                    return CompletableFuture.completedFuture(SceneBattleReply.newBuilder().setStatus(SceneBattleStatus.SCENE_BATTLE_HANDLED)
                            .setBody(reply.build().toByteString()).build());
                }));
    }

    @Test
    void 同场景合成一次问且只有付费人那次带资费() {
        scene(1, 7, 21100, 2002L);
        scene(2, 7, 21101, 0L);
        players.online(1001L, 1, 7).online(1002L, 2, 7).online(2001L, 1, 7).online(2002L, 1, 7);

        assertThat(SceneDuelEligibility.check(scenes, List.of(1001L, 1002L), List.of(2001L, 2002L), 1001L, SILVER))
                .isEqualTo(new EligibilityCheck(false, true, true, false, false));
        assertThat(asked).extracting(CheckJianghuDuelEligibilityRequest::getPlayerIdsList)
                .containsExactly(List.of(1001L, 2001L, 2002L), List.of(1002L));
        assertThat(asked).extracting(CheckJianghuDuelEligibilityRequest::getSilverCost).containsExactly(500L, 0L);
        assertThat(asked).extracting(CheckJianghuDuelEligibilityRequest::getItemConfigId).containsOnly(0);
    }

    @Test
    void 有人不在线就不用问场景_读不到位置或场景答不出来都抛() {
        scene(1, 7, 21100, 0L);
        players.online(1001L, 1, 7).disconnected(2001L);
        assertThat(SceneDuelEligibility.check(scenes, List.of(1001L), List.of(2001L), 1001L, SILVER)).isEqualTo(EligibilityCheck.OFFLINE);
        assertThat(asked).isEmpty();

        players.online(2001L, 1, 7).failLocation(2001L);
        assertThatThrownBy(() -> SceneDuelEligibility.check(scenes, List.of(1001L), List.of(2001L), 1001L, SILVER)).isInstanceOf(IllegalStateException.class);
        players.heal(2001L);
        calls.unreachable(nodes.targetOf(1, 7));
        assertThatThrownBy(() -> SceneDuelEligibility.check(scenes, List.of(1001L), List.of(2001L), 1001L, SILVER)).isInstanceOf(IllegalStateException.class);
    }
}
