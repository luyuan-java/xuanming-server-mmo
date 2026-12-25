package com.game.battle.room;

import static com.game.battle.room.RoomHarness.A;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.battle.ai.PveLlmDirector;
import com.game.battle.engine.DungeonMonsterAi;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** PvE 慢脑导演在房间里的接线（C++ {@code BattleRoomManager::MaybeRequestSlowBrainAdvice}）：请求节奏、建议落进引擎、计数进节点指标。 */
class SlowBrainRoomTest {

    private static final long BATTLE = 9301;

    private final RoomHarness h = new RoomHarness();
    private final List<CompletableFuture<PveLlmDirector.HttpResult>> sent = new ArrayList<>();

    private double inflight() {
        return h.registry.get("game.battle.pve.llm.inflight").gauge().value();
    }

    @Test
    void 开局请求一次_建议落进引擎并计数_之后按间隔回合再请求() {
        var config = new PveLlmDirector.Config(true, "http://127.0.0.1:1/v1/chat/completions", "", "test-model",
                1500, 3, 4, 5, 5000);
        h.service().setPveLlmDirector(new PveLlmDirector(h.scheduler, config, new PveLlmDirector.SlowBrainTransport() {
            @Override
            public CompletableFuture<PveLlmDirector.HttpResult> sendAsync(PveLlmDirector.HttpRequestSpec request) {
                sent.add(new CompletableFuture<>());
                return sent.get(sent.size() - 1);
            }

            @Override
            public void cancelAll() {
            }
        }, h::now));

        h.create(h.pve(BATTLE, A).setBattleConfigId(RoomHarness.DUNGEON_TANK));
        assertThat(sent).hasSize(1);
        assertThat(inflight()).isEqualTo(1);

        sent.get(0).complete(new PveLlmDirector.HttpResult(true, false, 200, "{\"stance\":\"fortify\"}", ""));
        h.scheduler.runPending();
        BattleRoom room = h.service().room(BATTLE);
        assertThat(room.engine.activeMonsterAiDirective().orElseThrow().stance()).isEqualTo(DungeonMonsterAi.Stance.FORTIFY);
        assertThat(h.registry.get("game.battle.pve.llm.requests").tag("result", "applied").functionCounter().count())
                .isEqualTo(1);
        assertThat(inflight()).isZero();

        h.service().resolveRound(room);
        h.service().resolveRound(room);
        assertThat(sent).as("第 2、3 回合没到间隔").hasSize(1);
        h.service().resolveRound(room);
        assertThat(sent).as("第 4 回合 = 第 1 回合 + 间隔 3").hasSize(2);
    }
}
