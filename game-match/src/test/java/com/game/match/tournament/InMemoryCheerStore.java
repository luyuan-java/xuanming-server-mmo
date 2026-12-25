package com.game.match.tournament;

import com.game.match.tournament.TournamentSpectateCheerHub.Room;
import com.game.proto.match.TournamentSpectateCheerItem;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 喝彩存储的进程内替身，规则同 {@link RedissonSpectateCheerStore}；记下写了几批、读了几次，{@link #failing} 时读写都抛。 */
final class InMemoryCheerStore implements TournamentSpectateCheerHub.Store {

    private final Map<Long, Room> rooms = new HashMap<>();
    private final Map<Long, Map<Long, Long>> cooldowns = new HashMap<>();
    private final Map<Long, Long> seqs = new HashMap<>();
    int batches;
    int roomReads;
    int cooldownReads;
    boolean failing;

    @Override
    public synchronized long takeCooldown(long battleId, long playerId, long untilMs) {
        long previous = cooldowns.computeIfAbsent(battleId, id -> new HashMap<>()).getOrDefault(playerId, 0L);
        if (previous > untilMs - TournamentSpectateCheerHub.COOLDOWN_MS) {
            return previous;
        }
        cooldowns.get(battleId).put(playerId, untilMs);
        return 0L;
    }

    @Override
    public synchronized long cooldown(long battleId, long playerId) {
        cooldownReads++;
        return cooldowns.getOrDefault(battleId, Map.of()).getOrDefault(playerId, 0L);
    }

    @Override
    public synchronized Room record(long battleId, long countA, long countB, List<TournamentSpectateCheerItem> items) {
        requireUp();
        batches++;
        Room before = rooms.getOrDefault(battleId, new Room(0L, 0L, List.of()));
        List<TournamentSpectateCheerItem> recent = new ArrayList<>(before.recent());
        for (TournamentSpectateCheerItem item : items) {
            recent.add(item.toBuilder().setSeq(seqs.merge(battleId, 1L, Long::sum)).build());
        }
        List<TournamentSpectateCheerItem> kept = List.copyOf(
                recent.subList(Math.max(0, recent.size() - TournamentSpectateCheerHub.RING_LIMIT), recent.size()));
        Room after = new Room(before.countA() + countA, before.countB() + countB, kept);
        rooms.put(battleId, after);
        return after;
    }

    @Override
    public synchronized Room room(long battleId) {
        requireUp();
        roomReads++;
        return rooms.getOrDefault(battleId, new Room(0L, 0L, List.of()));
    }

    private void requireUp() {
        if (failing) {
            throw new IllegalStateException("redis is down");
        }
    }
}
