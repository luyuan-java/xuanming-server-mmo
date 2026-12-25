package com.game.pbmysql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.game.common.workshard.WorkShard;
import com.game.common.workshard.WorkShard.SqlFilter;
import com.game.pbmysql.testing.H2Tables;
import com.game.pbmysql.testpb.TidbHotspot;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 后台按片扫描：只取本副本负责的片；TiDB 上分了区的表只读那几个分区。 */
class FindAllInShardsTest {

    private static final SqlFilter SHARDS_3_AND_40 = WorkShard.sqlFilter(Set.of("k:3", "k:40")::contains, "k", "player_id");

    private final PbMysql db = new PbMysql();

    @BeforeEach
    void registerTable() {
        db.register(TidbHotspot.getDefaultInstance(), TableOption.withTiDBHashPartitions("player_id", 64));
    }

    private List<Long> scan(Connection conn, SqlFilter shards) throws SQLException {
        return db.findAllInShards(conn, TidbHotspot.class, shards, "player_id>? ORDER BY player_id LIMIT 8", 3L).stream()
                .map(TidbHotspot::getPlayerId).toList();
    }

    @Test
    void 只取负责的片_片条件的实参在前() throws SQLException {
        try (Connection h2 = DriverManager.getConnection(
                "jdbc:h2:mem:shards_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "")) {
            H2Tables.create(h2, db);
            for (long player : new long[] {3, 40, 41, 67}) {
                db.insert(h2, TidbHotspot.newBuilder().setPlayerId(player).build());
            }
            assertThat(scan(h2, SHARDS_3_AND_40)).containsExactly(40L, 67L);
            assertThat(scan(h2, SqlFilter.ALL)).containsExactly(40L, 41L, 67L);
        }
    }

    @Test
    void TiDB上列出负责的分区_一片都不负责就不发SQL() throws SQLException {
        Connection tidb = mock(Connection.class, RETURNS_DEEP_STUBS);
        when(tidb.getMetaData().getDatabaseProductVersion()).thenReturn("8.0.11-TiDB-v8.5.0");
        when(tidb.prepareStatement(anyString()).executeQuery().next()).thenReturn(false);
        scan(tidb, SHARDS_3_AND_40);
        verify(tidb).prepareStatement("SELECT `player_id`, `data` FROM `tidb_hotspot` PARTITION (p3,p40)"
                + " WHERE MOD(player_id,64) IN(?,?) AND player_id>? ORDER BY player_id LIMIT 8");

        Connection idle = mock(Connection.class);
        assertThat(scan(idle, SqlFilter.NONE)).isEmpty();
        verifyNoInteractions(idle);
    }
}
