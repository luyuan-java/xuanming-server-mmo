package com.game.rank;

import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerProfiles;
import com.game.proto.rank.*;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** 客户端看榜的入口：只开放全服榜（别的范围不能靠客户端自己填的 {@code scope_id} 越权），榜行只存实体号，名字在这里补。 */
final class RankClientReads {
    /** 补名字最多占用请求预算的这么多；取不到整个应答回服务不可用，不给没名字的榜。 */
    private static final long NAME_BUDGET_MS = 200;
    private final RankStore store;
    private final PlayerProfiles profiles;

    RankClientReads(RankStore store, PlayerProfiles profiles) {
        this.store = store;
        this.profiles = profiles;
    }

    GetRankPageResponse page(long player, GetRankPageRequest in, Deadline d) throws SQLException {
        requireGlobal(in.getBoard());
        var out = store.page(player, in, d).toBuilder();
        var known = profiles(out.getEntriesList(), out.getSelf(), d);
        out.getEntriesBuilderList().forEach(entry -> entry.setName(name(known, entry.getEntityId())));
        if (out.hasSelf())
            out.getSelfBuilder().setName(name(known, out.getSelf().getEntityId()));
        return out.build();
    }

    GetRankAroundResponse around(long player, GetRankAroundRequest in, Deadline d) throws SQLException {
        requireGlobal(in.getBoard());
        var out = store.around(player, in, d).toBuilder();
        var known = profiles(out.getEntriesList(), out.getSelf(), d);
        out.getEntriesBuilderList().forEach(entry -> entry.setName(name(known, entry.getEntityId())));
        if (out.hasSelf())
            out.getSelfBuilder().setName(name(known, out.getSelf().getEntityId()));
        return out.build();
    }

    private static void requireGlobal(RankBoardKey board) {
        if (board.getScope() != RankScope.RANK_SCOPE_GLOBAL)
            throw new RankStore.Reject(RankStore.INVALID);
    }

    private Map<Long, PlayerProfiles.Profile> profiles(List<RankEntry> entries, RankEntry self, Deadline d) {
        var ids = Stream.concat(entries.stream(), Stream.of(self)).map(RankEntry::getEntityId).filter(id -> id != 0).distinct().toList();
        return profiles.loadStrict(ids, Deadline.after(NAME_BUDGET_MS).earlierOf(d));
    }

    /** 角色已删的条目没有名字。 */
    private static String name(Map<Long, PlayerProfiles.Profile> known, long entity) {
        var profile = known.get(entity);
        return profile == null ? "" : profile.name();
    }
}
