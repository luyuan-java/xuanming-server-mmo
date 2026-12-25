package com.game.match.puzzle;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.match.dispatch.MatchMethodHandler;
import com.game.match.dispatch.MatchMethods;
import com.game.match.ranked.RankedTables;
import com.game.proto.TacticalPuzzleEnemySpec;
import com.game.proto.TacticalPuzzleSpec;
import com.game.proto.match.SaveTacticalPuzzleDraftRequest;
import com.game.proto.match.TacticalPuzzleSummaryView;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;

/** 残局作者名对齐 Go {@code challengePublicName}：查到存真名，查不到/异常存空串且不阻塞保存。 */
class TacticalPuzzleAuthorNameTest {

    private static final long PLAYER = 7001L;
    private static final long NEW_ID = 880_001L;

    @Test
    void savesResolvedPublicNameAsAuthor() throws Exception {
        TacticalPuzzleStore store = saveDraftWith((player, deadline) -> player == PLAYER ? "青云剑客" : "");
        verify(store).saveDraft(eq(PLAYER), eq("青云剑客"), anyLong(), anyString(), anyString(), anyInt(),
                any(TacticalPuzzleSpec.class), eq(NEW_ID));
    }

    @Test
    void missingNameStoresEmptyAuthor() throws Exception {
        TacticalPuzzleStore store = saveDraftWith((player, deadline) -> null);
        verify(store).saveDraft(eq(PLAYER), eq(""), anyLong(), anyString(), anyString(), anyInt(),
                any(TacticalPuzzleSpec.class), eq(NEW_ID));
    }

    @Test
    void lookupFailureStillSavesDraftWithEmptyAuthor() throws Exception {
        TacticalPuzzleStore store = saveDraftWith((player, deadline) -> {
            throw new IllegalStateException("profile db down");
        });
        verify(store).saveDraft(eq(PLAYER), eq(""), anyLong(), anyString(), anyString(), anyInt(),
                any(TacticalPuzzleSpec.class), eq(NEW_ID));
    }

    private static TacticalPuzzleStore saveDraftWith(BiFunction<Long, Deadline, String> names) throws Exception {
        TacticalPuzzleStore store = mock(TacticalPuzzleStore.class);
        when(store.saveDraft(anyLong(), anyString(), anyLong(), anyString(), anyString(), anyInt(),
                any(TacticalPuzzleSpec.class), anyLong()))
                .thenReturn(TacticalPuzzleSummaryView.getDefaultInstance());
        MatchMethodHandler save = new TacticalPuzzleService(store, () -> NEW_ID, null, null, mock(RankedTables.class))
                .withPublicNames(names)
                .clientHandlers().stream()
                .filter(h -> h.method().equals(MatchMethods.SAVE_TACTICAL_PUZZLE_DRAFT))
                .findFirst().orElseThrow();
        SaveTacticalPuzzleDraftRequest req = SaveTacticalPuzzleDraftRequest.newBuilder()
                .setTitle("两回合破盾反杀")
                .setTagMask(1)
                .setSpec(TacticalPuzzleSpec.newBuilder()
                        .setRoundLimit(3)
                        .setCharacterPresetId(102)
                        .setFormationId(2)
                        .setPlayerInitialHpPct(65)
                        .setPlayerInitialMpPct(80)
                        .addEnemies(TacticalPuzzleEnemySpec.newBuilder()
                                .setMonsterTableId(311)
                                .setInitialHpPct(90)
                                .build()))
                .build();
        save.handle(SessionContext.newBuilder().setPlayerId(PLAYER).build(), req.toByteString(), Deadline.after(1000));
        return store;
    }
}
