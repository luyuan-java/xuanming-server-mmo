package com.game.match.spectate;

import com.game.common.deadline.Deadline;
import com.game.match.global.GlobalMatchStore;
import com.game.match.global.pb.GlobalFormationRow;
import com.game.match.placement.PlacementStore;
import com.game.match.proto.BattlePlacement;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.CreateBattleRequest;
import com.game.proto.match.MatchMode;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * 一场对局的观战事实：是不是赛事局、公不公开、开没开交流、谁在场上、打完没有。观战交流与赛事喝彩共同按它执法。
 *
 * <p>开局时冻结，之后只有「打完没有」会变，所以每个副本按场缓存两秒：对局结束后最多再放行两秒的发言。
 */
public final class SpectateRooms {

    /** 房间事实的缓存时长。 */
    private static final long ROOM_TTL_MS = 2_000;
    /** 一场的近期交流与近期喝彩的缓存时长，也是观众看到别人的话最多再晚多久。 */
    public static final long FEED_TTL_MS = 1_000;
    /** 本副本缓存的场次超过这个数时清掉过期的。 */
    public static final int CACHED_BATTLES = 4_096;
    /** 一次回源至多等多久；等着同一次回源的别的观众不因为第一个请求的预算短而一起失败。 */
    private static final long FETCH_BUDGET_MS = 3_000;

    /** @param participants 场上的真人；AI 队员不算 */
    public record Room(boolean tournament, boolean publicVisible, boolean chatEnabled, boolean ended, long deadlineMs, Set<Long> participants) {
    }

    /** 权威来源。没有这一场返回空；读不到抛异常，不许当成没有。 */
    @FunctionalInterface
    public interface Source {
        Optional<Room> read(long battleId, Deadline deadline) throws Exception;
    }

    private final Source source;
    private final LongSupplier clockMs;
    private final ShortCache<Long, Optional<Room>> cache;

    public SpectateRooms(Source source, LongSupplier clockMs) {
        this.source = source;
        this.clockMs = clockMs;
        this.cache = new ShortCache<>(ROOM_TTL_MS, CACHED_BATTLES, clockMs);
    }

    /**
     * @return null 表示没有这一场
     * @throws Deadline.DependencyException 权威来源读不到
     */
    public Room load(long battleId) {
        Room room;
        try {
            room = cache.get(battleId, () -> source.read(battleId, Deadline.after(FETCH_BUDGET_MS))).orElse(null);
        } catch (ExecutionException e) {
            throw new Deadline.DependencyException("load battle room failed battle=" + Long.toUnsignedString(battleId), e.getCause());
        }
        // 缓存里的「打完没有」最多旧两秒，截止时刻按这次调用再判一次
        return room == null || room.ended() || room.deadlineMs() == 0L || clockMs.getAsLong() <= room.deadlineMs() ? room
                : new Room(room.tournament(), room.publicVisible(), room.chatEnabled(), true, room.deadlineMs(), room.participants());
    }

    /** 全球匹配：读成局原件里冻结的建房请求。 */
    public static Source global(GlobalMatchStore store) {
        return (battleId, deadline) -> {
            GlobalFormationRow formation = store.formation(battleId);
            if (formation == null || formation.getCreateRequest().isEmpty()) {
                return Optional.empty();
            }
            CreateBattleRequest create = CreateBattleRequest.parseFrom(formation.getCreateRequest());
            Set<Long> participants = create.getPlayersList().stream()
                    .filter(p -> !p.getAiControlled() && p.getPlayerId() != 0L)
                    .map(BattlePlayerSnapshot::getPlayerId).collect(Collectors.toUnmodifiableSet());
            return Optional.of(new Room(isTournament(create.getMatchMode()), SpectateVisibilityPolicy.isPublic(create.getSpectateVisibility()),
                    create.getSpectateChatEnabled(), GlobalMatchStore.outcomeDecided(formation), formation.getDeadlineMs(), participants));
        };
    }

    /**
     * 没开全球匹配时：读落点记录。
     * shortcut: 落点不记终局，打完到本场截止之间仍当作在打；本机开发够用，对外的环境都开全球匹配
     */
    public static Source local(PlacementStore placements) {
        return (battleId, deadline) -> switch (placements.read(battleId, deadline)) {
            case PlacementStore.Read.Found found -> {
                BattlePlacement placement = found.placement();
                yield Optional.of(new Room(isTournament(placement.getMode()), SpectateVisibilityPolicy.isPublic(placement),
                        placement.getSpectateChatEnabled(), false, placement.getDeadlineMs(), Set.copyOf(placement.getPlayerIdsList())));
            }
            case PlacementStore.Read.Absent ignored -> Optional.empty();
            case PlacementStore.Read.Failed failed -> throw new Deadline.DependencyException("read battle placement failed: " + failed.why());
        };
    }

    private static boolean isTournament(int mode) {
        return mode == MatchMode.MATCH_MODE_SEASON_TOURNAMENT_VALUE;
    }
}
