package com.game.match.rating;

import com.game.common.workshard.WorkShard;
import com.game.match.rating.pb.MatchRatingAppliedRow;
import com.game.match.rating.pb.MatchRatingRow;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.TableOption;
import com.google.protobuf.Message;
import java.sql.SQLException;
import java.util.List;
import javax.sql.DataSource;

/**
 * 评分两张表的登记（match-spec §5.2）。表定义是 Java 自有的 {@code game/match/match_tables.proto}；并进 {@link com.game.match.MatchTables}，
 * 由发布步骤 {@code --migrate} 建，常驻进程启动时只核对。
 *
 * <p>{@link RatingStore} 里手写 SQL 的表名 / 列名字面量必须与这里（= proto 的 {@code table_name} 与字段名）一致，{@code MatchRatingTablesTest} 钉住。
 */
public final class MatchRatingTables {

    /** match_rating：玩家评分，每人一行；没有行 = 新号 1500.00。 */
    public static final String RATING = "match_rating";
    /** match_rating_applied：入账标记，每局计分对局一行（主键冲突 = 重复投递）。 */
    public static final String APPLIED = "match_rating_applied";

    /** 表名，与 {@link #PROTOTYPES} 一一对应。 */
    public static final List<String> NAMES = List.of(RATING, APPLIED);

    /** 表消息原型。 */
    public static final List<Message> PROTOTYPES = List.of(MatchRatingRow.getDefaultInstance(), MatchRatingAppliedRow.getDefaultInstance());

    /**
     * 启动时让表就绪这一步。生产恒为 {@link com.game.match.MatchTables#verify}（只读核对）；只有不连 MySQL 的上下文测试换成别的
     * （H2 没有 MySQL 的 information_schema，测试里用同一份 DDL 直接建）。
     */
    @FunctionalInterface
    public interface SchemaSync {

        /** 失败抛异常（进程拒启）。 */
        void sync(DataSource dataSource) throws SQLException;
    }

    private MatchRatingTables() {
    }

    /** 登记了两张表的 pbmysql 实例（不碰库）。 */
    public static PbMysql registry() {
        PbMysql db = new PbMysql();
        db.register(MatchRatingRow.getDefaultInstance());
        db.register(MatchRatingAppliedRow.getDefaultInstance(), TableOption.withTiDBHashPartitions("battle_id", WorkShard.SHARDS));
        return db;
    }
}
