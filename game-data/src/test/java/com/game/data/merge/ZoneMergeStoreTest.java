package com.game.data.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.zone.MergedZoneResolver;
import com.game.data.testing.DataSqlFixture;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 合服写侧：判定与 mmorpg {@code tools/merge_zone/merge_test.go} 同一组。缺省 H2，{@code -Dgame.it.mysql=…} 时连真库。 */
class ZoneMergeStoreTest {

    private DataSqlFixture db;
    private ZoneMergeStore store;

    @BeforeEach
    void setUp() throws Exception {
        db = DataSqlFixture.create();
        store = new ZoneMergeStore(db.schemaDataSource(), db.jdbc().queryForObject("SELECT CURRENT_USER()", String.class));
    }

    @AfterEach
    void tearDown() throws Exception {
        db.close();
    }

    @Test
    void 合服只写一行映射和一条历史_角色不动_重跑不再写() throws Exception {
        db.insertPlayer(1, 1, 9, 1001, 10, true, 0, 100, 100);

        assertThat(store.merge(1, 2, false)).startsWith("merged: zone 1 -> zone 2");

        assertThat(zones().resolveFinalZone(1)).isEqualTo(2);
        assertThat(db.jdbc().queryForObject("SELECT zone_id FROM player WHERE player_id=1", Integer.class)).isEqualTo(1);
        assertThat(db.jdbc().queryForObject("SELECT COUNT(*) FROM zone_merge_history h JOIN zone_merged_into m ON m.run_id=h.run_id"
                + " WHERE h.action=1 AND h.source_zone=1 AND h.target_zone=2 AND h.recorded_ms>0 AND h.operator_name=CURRENT_USER()",
                Integer.class)).isEqualTo(1);

        assertThat(store.merge(1, 2, false)).startsWith("already merged");
        assertThat(db.count("zone_merge_history")).isEqualTo(1);
    }

    @Test
    void 连着合服解析到最后一个区_撤销中间一跳各回各的_历史留着() throws Exception {
        store.merge(1, 2, false);
        store.merge(2, 3, false);
        assertThat(zones().memberZonesOf(1)).containsExactly(1, 2, 3);
        String runId = db.jdbc().queryForObject("SELECT run_id FROM zone_merged_into WHERE zone_id=1", String.class);

        assertThat(store.unmerge(1, 2, false)).startsWith("unmerged: zone 1 -> zone 2");

        assertThat(zones().resolveFinalZone(1)).isEqualTo(1);
        assertThat(zones().resolveFinalZone(2)).isEqualTo(3);
        assertThat(db.jdbc().queryForList("SELECT action FROM zone_merge_history WHERE run_id=? ORDER BY action", Integer.class, runId))
                .containsExactly(ZoneMergeStore.ACTION_MERGE, ZoneMergeStore.ACTION_UNMERGE);
        assertThat(store.unmerge(1, 2, false)).as("重跑").isEqualTo("nothing to delete: zone 1 is not merged");
        assertThat(store.unmerge(2, 1, false)).isEqualTo("nothing to delete: zone 2 maps to zone 3, not zone 1");
        assertThat(zones().resolveFinalZone(2)).isEqualTo(3);
        assertThat(db.count("zone_merge_history")).isEqualTo(3);
    }

    @Test
    void 源区已合走_目标区已合走_成环_区号不对都拒绝且什么都不写() throws Exception {
        store.merge(1, 2, false);
        refused(1, 3, "already merged into zone 2");
        refused(3, 1, "merge into its final zone 2 instead");
        refused(2, 1, "would form a cycle");
        refused(4, 4, "two different zones");
        refused(0, 4, "two different zones");
        refused(4, 1_000_000, "two different zones");
        assertThat(db.count("zone_merged_into")).isEqualTo(1);
        assertThat(db.count("zone_merge_history")).isEqualTo(1);
    }

    @Test
    void 恰好16跳可以_第17跳拒绝() throws Exception {
        for (int zone = 1; zone <= MergedZoneResolver.MAX_HOPS; zone++) {
            store.merge(zone, zone + 1, false);
        }
        assertThat(zones().resolveFinalZone(1)).isEqualTo(MergedZoneResolver.MAX_HOPS + 1);
        refused(MergedZoneResolver.MAX_HOPS + 1, MergedZoneResolver.MAX_HOPS + 2, "would leave a mapping that does not resolve");
    }

    @Test
    void 目录冻结时拒绝_试跑也预报() throws Exception {
        store.merge(1, 2, false);
        db.jdbc().update("UPDATE route_meta SET writable=0 WHERE id=1");
        refused(3, 4, "frozen for maintenance");
        for (boolean dryRun : new boolean[]{true, false}) {
            assertThatThrownBy(() -> store.unmerge(1, 2, dryRun)).isInstanceOf(ZoneMergeStore.Refused.class);
        }
        assertThat(db.count("zone_merged_into")).isEqualTo(1);
    }

    @Test
    void 试跑什么都不写也不核操作员_真写必须是配置的操作员() throws Exception {
        ZoneMergeStore someoneElse = new ZoneMergeStore(db.schemaDataSource(), "someone@else");
        assertThat(someoneElse.merge(1, 2, true)).startsWith("[DRY-RUN] would record");
        assertThatThrownBy(() -> someoneElse.merge(1, 2, false)).isInstanceOf(ZoneMergeStore.Refused.class);
        assertThatThrownBy(() -> new ZoneMergeStore(db.schemaDataSource(), null).merge(1, 2, false)).isInstanceOf(ZoneMergeStore.Refused.class);
        assertThat(db.count("zone_merged_into")).isZero();

        store.merge(1, 2, false);
        assertThat(store.unmerge(1, 2, true)).startsWith("[DRY-RUN] would delete");
        assertThat(db.count("zone_merged_into")).isEqualTo(1);
        assertThat(db.count("zone_merge_history")).isEqualTo(1);
    }

    @Test
    void 历史写不进去时映射也不变() throws Exception {
        db.jdbc().execute("DROP TABLE zone_merge_history");
        assertThatThrownBy(() -> store.merge(1, 2, false)).isInstanceOf(java.sql.SQLException.class);
        assertThat(db.count("zone_merged_into")).isZero();
    }

    @Test
    void 审计列出最终区与历史_来历不明的映射按拒绝退出() throws Exception {
        store.merge(1, 2, false);
        store.merge(2, 3, false);
        store.merge(7, 9, false);
        store.unmerge(7, 9, false);
        var clean = new ByteArrayOutputStream();
        store.audit(print(clean));
        assertThat(clean.toString(StandardCharsets.UTF_8)).contains("route_meta.writable: true", "merged zones: 2", "zone 1 -> zone 2, final zone 3",
                "merge history: 4 event(s)", " unmerge zone 7 -> zone 9", "final zone 3 includes zones [1, 2, 3]").doesNotContain("untracked");

        insertByHand(4, 3);
        var untracked = new ByteArrayOutputStream();
        assertThatThrownBy(() -> store.audit(print(untracked))).isInstanceOf(ZoneMergeStore.Refused.class).hasMessageContaining("1 mapping(s)");
        assertThat(untracked.toString(StandardCharsets.UTF_8)).contains("untracked mapping: zone 4 -> zone 3");
    }

    @Test
    void 写坏的映射审计能看见_不再往上加_撤销能修好() throws Exception {
        insertByHand(4, 7);
        insertByHand(7, 4);
        var out = new ByteArrayOutputStream();
        assertThatThrownBy(() -> store.audit(print(out))).isInstanceOf(ZoneMergeStore.Refused.class).hasMessageContaining("does not resolve");
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("zone 4 -> zone 7, final zone unresolved");
        refused(1, 2, "does not resolve");

        store.unmerge(7, 4, false);
        assertThat(zones().resolveFinalZone(4)).isEqualTo(7);
    }

    private void refused(int source, int target, String because) {
        for (boolean dryRun : new boolean[]{true, false}) {
            assertThatThrownBy(() -> store.merge(source, target, dryRun)).as("%d -> %d dry-run=%s", source, target, dryRun)
                    .isInstanceOf(ZoneMergeStore.Refused.class).hasMessageContaining(because);
        }
    }

    private void insertByHand(int source, int target) {
        db.jdbc().update("INSERT INTO zone_merged_into(zone_id,target_zone,run_id,revision) VALUES(?,?,?,1)", source, target,
                UUID.randomUUID().toString());
    }

    private MergedZoneResolver zones() throws Exception {
        try (Connection connection = db.schemaConnection()) {
            return MergedZoneResolver.read(connection, 3);
        }
    }

    private static PrintStream print(ByteArrayOutputStream out) {
        return new PrintStream(out, true, StandardCharsets.UTF_8);
    }
}
