package com.game.rank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.game.proto.rank.*;
import org.junit.jupiter.api.Test;

/** 名次索引的排序键，以及「前 N 名精确、之后 N+」在翻页与附近名次上的边界。 */
class RankIndexAndLimitTest {

    @Test
    void 排序键覆盖全部int64无溢出_分页窗口与名次上限纯函数准确() {
        assertThat(RankStore.orderKey(true, Long.MIN_VALUE)).isLessThan(RankStore.orderKey(true, 0L));
        assertThat(RankStore.orderKey(true, 0L)).isLessThan(RankStore.orderKey(true, Long.MAX_VALUE));
        // 降序：分数越大 orderKey 越小，Long.MIN_VALUE 不溢出
        assertThat(RankStore.orderKey(false, Long.MAX_VALUE)).isLessThan(RankStore.orderKey(false, 1L));
        assertThat(RankStore.orderKey(false, 1L)).isLessThan(RankStore.orderKey(false, 0L));
        assertThat(RankStore.orderKey(false, 0L)).isLessThan(RankStore.orderKey(false, -1L));
        assertThat(RankStore.orderKey(false, -1L)).isLessThan(RankStore.orderKey(false, Long.MIN_VALUE));

        // 空榜 1 页 0 行
        RankStore.PageWindow empty = RankStore.pageWindowFor(0, 1, 20, 10_000);
        assertThat(empty).isEqualTo(new RankStore.PageWindow(1, 1, 0, 0));
        // total=25, limit=5, pageSize=3 -> 只翻前 5 名共 2 页，第 2 页只取 2 行（第 4、5 名），超页码钳到第 2 页
        RankStore.PageWindow p1 = RankStore.pageWindowFor(25, 1, 3, 5);
        assertThat(p1).isEqualTo(new RankStore.PageWindow(1, 2, 0, 3));
        RankStore.PageWindow p2 = RankStore.pageWindowFor(25, 99, 3, 5);
        assertThat(p2).isEqualTo(new RankStore.PageWindow(2, 2, 3, 2));

        // rankOrBeyond 边界
        RankEntry exact = RankStore.rankOrBeyond(RankEntry.newBuilder().setEntityId(1), 10_000, 10_000);
        assertThat(exact.getRank()).isEqualTo(10_000);
        assertThat(exact.getBeyondRankLimit()).isFalse();
        RankEntry over = RankStore.rankOrBeyond(RankEntry.newBuilder().setEntityId(2), 10_001, 10_000);
        assertThat(over.getRank()).isZero();
        assertThat(over.getBeyondRankLimit()).isTrue();
        RankEntry unknown = RankStore.rankOrBeyond(RankEntry.newBuilder().setEntityId(3), 0, 10_000);
        assertThat(unknown.getRank()).isZero();
        assertThat(unknown.getBeyondRankLimit()).isTrue();
    }

    @Test
    void 翻页与附近名次_超过精确上限的名次回0并标记() throws Exception {
        // 8 个人、精确到第 5 名：101..105 是第 1..5 名，106..108 显示 5+
        try (var db = new RankH2(5)) {
            long board = db.open(false);
            var entries = new RankScoreInput[8];
            for (int i = 0; i < entries.length; i++) entries[i] = RankH2.score(101 + i, 990 - 10 * i, 1001 + i);
            db.submit(board, 0, 1, RankSubmitMode.RANK_SUBMIT_SET, entries);

            // 请求第 99 页、每页 3 行：只翻得到前 5 名，共 2 页，末页是第 4、5 名；第 7 名查自己只知道在上限之后
            var page = db.store.page(107, GetRankPageRequest.newBuilder().setBoard(RankH2.key()).setPage(99).setPageSize(3).build(), RankH2.budget());
            assertThat(page.getTotalCount()).isEqualTo(8);
            assertThat(page.getRankLimit()).isEqualTo(5);
            assertThat(page.getPageCount()).isEqualTo(2);
            assertThat(page.getPage()).isEqualTo(2);
            assertThat(page.getEntriesList()).extracting(RankEntry::getEntityId, RankEntry::getRank, RankEntry::getBeyondRankLimit)
                    .containsExactly(tuple(104L, 4L, false), tuple(105L, 5L, false));
            assertThat(page.getSelf()).extracting(RankEntry::getEntityId, RankEntry::getRank, RankEntry::getBeyondRankLimit)
                    .containsExactly(107L, 0L, true);

            // 第 6 名前后各 2 名：上限之内的邻居名次精确，自己和后面的都在上限之后
            var border = db.store.around(106, GetRankAroundRequest.newBuilder().setBoard(RankH2.key()).setRadius(2).build(), RankH2.budget());
            assertThat(border.getRankLimit()).isEqualTo(5);
            assertThat(border.getEntriesList()).extracting(RankEntry::getEntityId, RankEntry::getRank, RankEntry::getBeyondRankLimit)
                    .containsExactly(tuple(104L, 4L, false), tuple(105L, 5L, false), tuple(106L, 0L, true), tuple(107L, 0L, true),
                            tuple(108L, 0L, true));
            assertThat(border.getSelf().getBeyondRankLimit()).isTrue();

            // 第 8 名前面的人数已经数不准，邻居也不给名次
            var far = db.store.around(108, GetRankAroundRequest.newBuilder().setBoard(RankH2.key()).setRadius(1).build(), RankH2.budget());
            assertThat(far.getEntriesList()).extracting(RankEntry::getEntityId, RankEntry::getRank, RankEntry::getBeyondRankLimit)
                    .containsExactly(tuple(107L, 0L, true), tuple(108L, 0L, true));
        }
    }
}
