package com.game.rank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.game.common.player.PlayerProfiles;
import com.game.proto.rank.*;
import com.game.table.CommonErrorTip;
import java.sql.SQLException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 客户端看榜的入口：只有全服榜，名字补齐才回。 */
class RankClientReadsTest {

    private final RankH2 db = new RankH2();
    private final RankClientReads reads = new RankClientReads(db.store, new PlayerProfiles(maxWait -> db.source.getConnection(), 1));

    @BeforeEach
    void board() throws SQLException {
        long board = db.open(false);
        db.submit(board, 0, 1, RankSubmitMode.RANK_SUBMIT_SET, RankH2.score(101, 30, 1), RankH2.score(102, 20, 2), RankH2.score(103, 10, 3));
        db.player(101, "甲");
        db.player(102, "乙"); // 103 的角色已删
    }

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    private static GetRankPageRequest page(RankBoardKey key) {
        return GetRankPageRequest.newBuilder().setBoard(key).build();
    }

    @Test
    void 条目与自己都补上名字_角色已删的留空() throws Exception {
        var page = reads.page(102, page(RankH2.key()), RankH2.budget());
        assertThat(page.getEntriesList()).extracting(RankEntry::getEntityId, RankEntry::getRank, RankEntry::getName)
                .containsExactly(tuple(101L, 1L, "甲"), tuple(102L, 2L, "乙"), tuple(103L, 3L, ""));
        assertThat(page.getSelf().getName()).isEqualTo("乙");

        var around = reads.around(101, GetRankAroundRequest.newBuilder().setBoard(RankH2.key()).setRadius(1).build(), RankH2.budget());
        assertThat(around.getEntriesList()).extracting(RankEntry::getName).containsExactly("甲", "乙");
        assertThat(around.getSelf().getName()).isEqualTo("甲");
        assertThat(reads.page(999, page(RankH2.key()), RankH2.budget()).hasSelf()).as("不在榜上").isFalse();
    }

    @Test
    void 不是全服榜一律参数非法() {
        for (var scope : RankScope.values()) {
            if (scope == RankScope.RANK_SCOPE_GLOBAL || scope == RankScope.UNRECOGNIZED)
                continue;
            var key = RankH2.key().toBuilder().setScope(scope).setScopeId(1).build();
            assertThatThrownBy(() -> reads.page(101, page(key), RankH2.budget())).as("%s", scope)
                    .satisfies(refused -> assertThat(RankProvider.error(refused)).isEqualTo(RankStore.INVALID));
            assertThatThrownBy(() -> reads.around(101, GetRankAroundRequest.newBuilder().setBoard(key).build(), RankH2.budget()))
                    .satisfies(refused -> assertThat(RankProvider.error(refused)).isEqualTo(RankStore.INVALID));
        }
    }

    @Test
    void 名字读不到整个应答算服务不可用() {
        var broken = new RankClientReads(db.store, new PlayerProfiles(maxWait -> {
            throw new SQLException("player table is unavailable");
        }, 1));
        assertThatThrownBy(() -> broken.page(101, page(RankH2.key()), RankH2.budget()))
                .satisfies(failure -> assertThat(RankProvider.error(failure)).isEqualTo(CommonErrorTip.common_error.kServiceUnavailable_VALUE));
    }
}
