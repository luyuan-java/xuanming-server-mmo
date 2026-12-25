package com.game.match.puzzle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.match.dispatch.MatchMethodHandler;
import com.game.match.dispatch.MatchMethods;
import com.game.match.ranked.RankedTables;
import com.game.match.support.MatchTips;
import com.game.proto.RankedMatchContext;
import com.game.proto.TacticalPuzzleBattleContext;
import com.game.proto.TacticalPuzzleSpec;
import com.game.proto.match.StartTacticalPuzzleBattleRequest;
import com.game.proto.match.StartTacticalPuzzleBattleResponse;
import com.game.table.ConfigTables;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** 残局开战入口：会话原样交给开战方，请求号认 UUID，拒绝原因回客户端。 */
class TacticalPuzzleStartBattleTest {

    private static final RankedTables PRESETS = RankedTables.from(ConfigTables.load(Path.of("../config-data/tables")));
    private static final SessionContext ACTOR =
            SessionContext.newBuilder().setPlayerId(7001L).setAccount("account").setOwnerRevision(3).build();
    private static final TacticalPuzzleBattleContext PUZZLE = TacticalPuzzleBattleContext.newBuilder()
            .setPuzzleId(88_001L).setSpecRevision(4).setSpec(TacticalPuzzleSpec.newBuilder().setCharacterPresetId(102).setPetPresetId(201)).build();

    @Test
    void 开战带着原会话与预设规则_成功不带错误体() throws Exception {
        List<UUID> requests = new ArrayList<>();
        List<RankedMatchContext> presets = new ArrayList<>();
        TacticalPuzzleService.BattleLauncher launcher = (actor, request, puzzle, ctx) -> {
            assertEquals(ACTOR, actor);
            assertEquals(PUZZLE, puzzle);
            requests.add(request);
            presets.add(ctx);
            return 5_001L;
        };
        UUID id = UUID.randomUUID();
        StartTacticalPuzzleBattleResponse reply = start(launcher, id.toString());
        assertEquals(5_001L, reply.getBattleId());
        assertEquals(4, reply.getSpecRevision());
        assertFalse(reply.hasErrorMessage());
        assertEquals(id, requests.getFirst());
        assertEquals(PRESETS.configFingerprint(), presets.getFirst().getConfigFingerprint());
        assertEquals(PRESETS.ruleVersion(), presets.getFirst().getRuleVersion());
        assertEquals(102, presets.getFirst().getMembers(0).getPresets().getCharacterPresetId());

        // 没带请求号或不是 UUID：每次都是新请求，不会撞到别人的意图
        start(launcher, "");
        start(launcher, "not-a-uuid");
        assertNotEquals(requests.get(1), requests.get(2));
    }

    @Test
    void 占用照实回提示_没开起来回内部错误() throws Exception {
        assertEquals(MatchTips.ALREADY_QUEUED, start((actor, request, puzzle, ctx) -> {
            throw new TacticalPuzzleStore.StoreException(MatchTips.ALREADY_QUEUED, "queued");
        }, "").getErrorMessage().getId());
        StartTacticalPuzzleBattleResponse failed = start((actor, request, puzzle, ctx) -> {
            throw new IllegalStateException("the launch intent is already closed");
        }, "");
        assertEquals(MatchTips.INTERNAL, failed.getErrorMessage().getId());
        assertTrue(failed.getBattleId() == 0L);
    }

    private static StartTacticalPuzzleBattleResponse start(TacticalPuzzleService.BattleLauncher launcher, String requestId) throws Exception {
        TacticalPuzzleStore store = mock(TacticalPuzzleStore.class);
        when(store.prepareLaunch(ACTOR.getPlayerId(), 88_001L, false)).thenReturn(PUZZLE);
        MatchMethodHandler handler = new TacticalPuzzleService(store, () -> 1L, null, launcher, PRESETS).clientHandlers().stream()
                .filter(h -> h.method().equals(MatchMethods.START_TACTICAL_PUZZLE_BATTLE)).findFirst().orElseThrow();
        var reply = (MatchMethodHandler.Reply.Body) handler.handle(ACTOR, StartTacticalPuzzleBattleRequest.newBuilder()
                .setPuzzleId(88_001L).setRequestId(requestId).build().toByteString(), Deadline.after(1_000));
        return StartTacticalPuzzleBattleResponse.parseFrom(reply.bytes());
    }
}
