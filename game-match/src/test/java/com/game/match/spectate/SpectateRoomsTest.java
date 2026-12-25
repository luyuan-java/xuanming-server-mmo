package com.game.match.spectate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.common.deadline.Deadline;
import com.game.match.global.GlobalMatchStore;
import com.game.match.global.pb.GlobalFormationRow;
import com.game.match.proto.BattlePlacement;
import com.game.match.spectate.SpectateRooms.Room;
import com.game.match.testing.InMemoryPlacementStore;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.CreateBattleRequest;
import com.game.proto.eSpectateVisibility;
import com.game.proto.match.MatchMode;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 观战房间事实：两种权威来源读出同一种房间，读不到要报错，终局至多晚两秒看到。 */
class SpectateRoomsTest {

    private static final long BATTLE = Long.MIN_VALUE + 91;

    private final AtomicLong now = new AtomicLong(100_000);

    @Test
    void 全球匹配_按冻结的建房请求读_AI不算场上的人_终局至多晚两秒() {
        CreateBattleRequest create = CreateBattleRequest.newBuilder().setMatchMode(MatchMode.MATCH_MODE_SEASON_TOURNAMENT_VALUE)
                .setSpectateVisibility(eSpectateVisibility.SPECTATE_VISIBILITY_PUBLIC).setSpectateChatEnabled(true)
                .addPlayers(BattlePlayerSnapshot.newBuilder().setPlayerId(1))
                .addPlayers(BattlePlayerSnapshot.newBuilder().setPlayerId(2).setAiControlled(true)).build();
        GlobalFormationRow running = GlobalFormationRow.newBuilder().setBattleId(BATTLE).setState(4).setDeadlineMs(900_000)
                .setCreateRequest(create.toByteString()).build();
        GlobalMatchStore store = mock(GlobalMatchStore.class);
        when(store.formation(BATTLE)).thenReturn(running);
        SpectateRooms rooms = new SpectateRooms(SpectateRooms.global(store), now::get);
        assertThat(rooms.load(BATTLE)).isEqualTo(new Room(true, true, true, false, 900_000, Set.of(1L)));
        assertThat(rooms.load(404)).as("没有这一场").isNull();

        when(store.formation(BATTLE)).thenReturn(running.toBuilder().setRetryMs(Long.MAX_VALUE).build());
        now.addAndGet(1_999);
        assertThat(rooms.load(BATTLE).ended()).isFalse();
        now.incrementAndGet();
        assertThat(rooms.load(BATTLE).ended()).isTrue();
    }

    @Test
    void 本机模式_按落点记录读_过了截止时刻当场算打完() {
        InMemoryPlacementStore placements = new InMemoryPlacementStore().put(BattlePlacement.newBuilder().setBattleId(BATTLE)
                .setMode(MatchMode.MATCH_MODE_PVE_SOLO_VALUE).setSpectateVisibility(eSpectateVisibility.SPECTATE_VISIBILITY_PUBLIC_VALUE)
                .setDeadlineMs(now.get() + 1_000).addPlayerIds(1).build());
        SpectateRooms rooms = new SpectateRooms(SpectateRooms.local(placements), now::get);
        assertThat(rooms.load(BATTLE)).isEqualTo(new Room(false, true, false, false, now.get() + 1_000, Set.of(1L)));
        now.addAndGet(1_001);
        assertThat(rooms.load(BATTLE).ended()).as("缓存还没过期也一样").isTrue();
    }

    @Test
    void 权威来源读不到就报错_不当成没有这一场_失败不缓存() {
        InMemoryPlacementStore placements = new InMemoryPlacementStore().put(BattlePlacement.newBuilder().setBattleId(BATTLE).build());
        SpectateRooms rooms = new SpectateRooms(SpectateRooms.local(placements), now::get);
        placements.readFailed = true;
        assertThatThrownBy(() -> rooms.load(BATTLE)).isInstanceOf(Deadline.DependencyException.class);
        placements.readFailed = false;
        assertThat(rooms.load(BATTLE)).isNotNull();
    }
}
