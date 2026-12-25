package com.game.match;

import com.game.match.feature.MatchFeatureTables;
import com.game.match.global.GlobalMatchStore;
import com.game.match.rating.MatchRatingTables;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.SchemaMigration;
import java.util.List;
import javax.sql.DataSource;

/**
 * 匹配服务拥有的全部表：发布步骤 {@code --migrate} 与启动核对用同一份登记。不看 {@code game.match.global.enabled} 之类的开关：
 * 迁移只跑一次，之后谁打开开关都不必再补表。
 *
 * <p><b>热表在 TiDB 上怎么铺开</b>（同 mmorpg {@code go/match/internal/authority/table_placement.go}；声明写在各登记处的选项里，MySQL 上不生效）。
 * 一张新表只有一个 Region，不处理的话开服流量全压在它所在的那台 TiKV 上：
 * <ul>
 *   <li><b>分 64 区</b>：每场战斗都写、又有「状态 + 时间」打头的索引的表——排队票、整队单位和它们各自的机房投影，入队与点名意图，成局行，
 *       两张完成来源，评分入账标记。这种索引的写入总落在时间的末尾，切得再细末尾也只有一段；分了区，每条索引就有 64 个末尾。分区列就是后台按片分工的
 *       那一列，扫描只读自己那几个分区（{@link PbMysql#findAllInShards}）；整队单位的主键是字符串，按 KEY 分。前台语句都带分区列，
 *       确实要读遍分区的逐条登记在 {@code MatchPartitionedStatementsTest}。</li>
 *   <li><b>预切 16 段、不许合并</b>：主键和每条索引都以打散号打头、数据常驻的表——延迟档案、两张战报、论剑待了结的局。赛事的分片计数与闸、论剑的成局闸也在这里：表小、键少，
 *       写与锁全落在一个 Region 上，按大小永远分裂不开，所以按片号切。</li>
 * </ul>
 */
public final class MatchTables {

    private MatchTables() {
    }

    public static List<PbMysql> registries() {
        return List.of(GlobalMatchStore.registry(), MatchRatingTables.registry(), MatchFeatureTables.registry());
    }

    /** 启动核对：只读、限时、不建表（见 {@link SchemaMigration}）。 */
    public static void verify(DataSource dataSource) {
        SchemaMigration.verify("game-match", dataSource, registries());
    }
}
