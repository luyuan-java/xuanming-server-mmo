package com.game.match.tournament;

import static com.game.match.tournament.TournamentSpectateCheerHub.INITIAL_RETURN;
import static com.game.match.tournament.TournamentSpectateCheerHub.RING_LIMIT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.deadline.Deadline;
import com.game.match.tournament.TournamentSpectateCheerHub.Room;
import com.game.match.tournament.TournamentSpectateCheerHub.SendOutcome;
import com.game.proto.match.TournamentSpectateCheerItem;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

/** 观战喝彩的冷却、攒批与近期队列；场景与 Go 版 {@code spectate_cheer_test.go} 相同。Redis 上的脚本由 {@link RedissonSpectateCheerStoreIntegrationTest} 跑。 */
class TournamentSpectateCheerHubTest {

    private static final long BATTLE = 777_001;

    private final AtomicLong now = new AtomicLong(10_000);
    private final InMemoryCheerStore store = new InMemoryCheerStore();

    private TournamentSpectateCheerHub replica() {
        return new TournamentSpectateCheerHub(store, players -> Map.of(1_001L, " 青云子 "), now::get);
    }

    private static SendOutcome send(TournamentSpectateCheerHub hub, long playerId, int phraseId, int side, long nowMs) {
        return hub.send(BATTLE, playerId, phraseId, side, nowMs, Deadline.after(5_000));
    }

    @Test
    void 人气冷却与近期队列各副本共用_换副本躲不开冷却() {
        TournamentSpectateCheerHub a = replica();
        TournamentSpectateCheerHub b = replica();
        SendOutcome first = send(a, 1_001, 3, 0, 10_000);
        assertThat(first.cooldownUntilMs()).isEqualTo(15_000);
        assertThat(List.of(first.room().countA(), first.room().countB())).containsExactly(1L, 0L);
        assertThat(first.room().recent()).containsExactly(TournamentSpectateCheerItem.newBuilder().setSeq(1).setPhraseId(3).setSide(0)
                .setSenderName("青云子").setCreatedMs(10_000).build());

        SendOutcome cooling = send(b, 1_001, 6, 0, 12_000);
        assertThat(cooling.room()).isNull();
        assertThat(cooling.cooldownUntilMs()).isEqualTo(15_000);

        Room both = send(b, 1_002, 6, 1, 13_000).room();
        assertThat(List.of(both.countA(), both.countB())).as("冷却里的那条不计人气").containsExactly(1L, 1L);
        assertThat(both.recent()).extracting(TournamentSpectateCheerItem::getSenderName).as("没名字的下发空串，占位由客户端显示").containsExactly("青云子", "");
        assertThat(both.after(1)).extracting(TournamentSpectateCheerItem::getSeq).containsExactly(2L);
        assertThat(both.after(2)).isEmpty();
        assertThat(a.feed(BATTLE)).isEqualTo(both);
        assertThat(a.feed(BATTLE + 1)).as("各场互不影响").isEqualTo(new Room(0, 0, List.of()));
        assertThat(a.cooldown(BATTLE, 1_002)).isEqualTo(18_000);
        assertThat(a.cooldown(BATTLE, 1_003)).isZero();
        assertThat(send(b, 1_001, 6, 0, 15_000).room()).as("满五秒可以再喝彩").isNotNull();
    }

    @Test
    void 同时喝彩的攒成一批写_一条不少_近期只留三十二条_首次拉取给十二条() throws Exception {
        TournamentSpectateCheerHub hub = replica();
        int senders = RING_LIMIT + 8;
        List<Future<SendOutcome>> sent = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < senders; i++) {
                long playerId = i + 1;
                int side = i % 2;
                sent.add(pool.submit(() -> send(hub, playerId, 1, side, 10_000)));
            }
        }
        for (Future<SendOutcome> one : sent) {
            assertThat(one.get().room()).isNotNull();
        }
        assertThat(store.batches).isLessThan(senders);
        Room room = hub.feed(BATTLE);
        assertThat(List.of(room.countA(), room.countB())).containsExactly(senders / 2L, senders / 2L);
        long oldest = room.recent().getFirst().getSeq();
        assertThat(room.recent()).extracting(TournamentSpectateCheerItem::getSeq)
                .isEqualTo(LongStream.range(oldest, oldest + RING_LIMIT).boxed().toList());
        assertThat(room.after(0)).isEqualTo(room.recent().subList(RING_LIMIT - INITIAL_RETURN, RING_LIMIT));
        assertThat(room.after(oldest)).hasSize(RING_LIMIT - 1);
    }

    @Test
    void 存储不可用时报错_占了冷却才写失败的那一批也一样_失败不缓存() {
        TournamentSpectateCheerHub hub = replica();
        store.failing = true;
        assertThatThrownBy(() -> send(hub, 1_001, 3, 0, 10_000)).isInstanceOf(Deadline.DependencyException.class);
        assertThatThrownBy(() -> hub.feed(BATTLE)).isInstanceOf(Deadline.DependencyException.class);
        store.failing = false;
        assertThat(hub.feed(BATTLE)).isEqualTo(new Room(0, 0, List.of()));
    }
}
